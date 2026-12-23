package local.shadow.boot;

import static local.shadow.Report.Status.COMPARED;
import static local.shadow.Report.Verdict.MATCH;
import static local.shadow.Report.Verdict.WITHIN_TOLERANCE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.AdaptiveSampling;
import local.shadow.Mode;
import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowStep;
import local.shadow.ValueComparator;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.config.AopConfigUtils;
import org.springframework.aop.framework.autoproxy.DefaultAdvisorAutoProxyCreator;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.NameMatchMethodPointcutAdvisor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@ExtendWith(OutputCaptureExtension.class)
class ShadowAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, ShadowMetricsAutoConfiguration.class));

    @Test
    void warnsOnlyWhenAnApplicationReplacesTheShadowBean(CapturedOutput output) {
        runner.run(context -> assertThat(context).hasSingleBean(Shadow.class));
        assertThat(output).doesNotContain("replaces the auto-configured Shadow");

        runner.withBean("ownShadow", Shadow.class, () -> new Shadow(new local.shadow.ShadowSettings(false, 1,
                java.time.Duration.ofMillis(250), 1, 4, 4, local.shadow.Policy.OFF, java.util.Map.of()), ValueComparator.DEEP_EQUALS, (ReportCollector) report -> { }))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(Shadow.class));
        assertThat(output).containsOnlyOnce("Bean 'ownShadow' replaces the auto-configured Shadow");
    }

    @Test
    void diagnosticsShowWhetherAnnotatedMethodsCompare(CapturedOutput output) {
        var diagnosed = runner.withPropertyValues("shadow.diagnostics.enabled=true");
        diagnosed.run(context -> assertThat(output).contains("enabled=false annotationComparisons=true"));
        diagnosed.withPropertyValues("shadow.enabled=false")
                .run(context -> assertThat(output).contains("enabled=false annotationComparisons=false"));
        diagnosed.withPropertyValues("shadow.enabled=true")
                .run(context -> assertThat(output).contains("enabled=true annotationComparisons=true"));
    }

    @Test
    void isDisabledByDefaultAndWorksWithoutMicrometerOnClasspath() {
        runner.withClassLoader(new FilteredClassLoader("io.micrometer")).run(context -> {
            assertThat(context).hasSingleBean(Shadow.class).hasSingleBean(ReportCollector.class)
                    .doesNotHaveBean(HtmlReportObserver.class);
            assertThat(context.getBean(ShadowProperties.class).enabled()).isFalse();
            Shadow shadow = context.getBean(Shadow.class);
            AtomicBoolean candidateRan = new AtomicBoolean();
            String result = shadow.compare("default", () -> "primary", () -> {
                candidateRan.set(true);
                return "candidate";
            });
            assertThat(result).isEqualTo("primary");
            assertThat(candidateRan).isFalse();
            for (Report.Status status : Report.Status.values()) {
                assertThat(shadow.outcomeCount(status)).isZero();
            }
        });
    }

    @Test
    void opensOnlyTheFailingLocalOperationAndAllowsARecoveryProbe() {
        var reports = new LinkedBlockingQueue<Report>();
        runner.withPropertyValues("shadow.enabled=true", "shadow.circuit-breaker.enabled=true",
                "shadow.circuit-breaker.local-operations[0]=order",
                "shadow.circuit-breaker.failure-threshold=1", "shadow.circuit-breaker.open-duration=1s")
                .withBean(ReportCollector.class, () -> reports::add)
                .run(context -> {
                    Shadow shadow = context.getBean(Shadow.class);
                    assertThat(shadow.compare("order", () -> 1, () -> { throw new IOException("candidate"); })).isOne();
                    assertThat(reports.poll(5, TimeUnit.SECONDS).status()).isEqualTo(Report.Status.CANDIDATE_FAILED);
                    assertThat(shadow.compare("order", () -> 2, () -> 3)).isEqualTo(2);
                    assertThat(reports.poll(5, TimeUnit.SECONDS).status()).isEqualTo(Report.Status.LOCAL_CIRCUIT_OPEN);
                    assertThat(shadow.compare("other", () -> 4, () -> 4)).isEqualTo(4);
                    assertThat(reports.poll(5, TimeUnit.SECONDS).status()).isEqualTo(COMPARED);
                    org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> {
                        shadow.compare("order", () -> 5, () -> 5);
                        return reports.poll(1, TimeUnit.SECONDS).status() == COMPARED;
                    });
                    assertThat(shadow.compare("order", () -> 6, () -> 6)).isEqualTo(6);
                    assertThat(reports.poll(5, TimeUnit.SECONDS).status()).isEqualTo(COMPARED);
                });
    }

    @Test
    void limitsPerStepAndPerOperationMetricTags() {
        runner.withBean(SimpleMeterRegistry.class)
                .withPropertyValues("shadow.metrics.max-step-tags=1", "shadow.metrics.max-operation-tags=1")
                .run(context -> {
                    var metrics = context.getBean(ShadowAutoConfiguration.ShadowMetrics.class);
                    var registry = context.getBean(SimpleMeterRegistry.class);
                    var first = new Report.Check(new Report.Key("first", "private-repeat"), Report.Structure.MATCHED,
                            1, 1, Report.Verdict.MATCH, Report.Verdict.DISABLED, null);
                    var second = new Report.Check(new Report.Key("second", "private-repeat"), Report.Structure.MATCHED,
                            1, 1, Report.Verdict.MATCH, Report.Verdict.DISABLED, null);
                    metrics.collect(new Report("private-operation", COMPARED, null, true, null, List.of(first, second)));
                    metrics.bindRemoteAttempts("one", new java.util.concurrent.atomic.LongAdder());
                    metrics.bindRemoteAttempts("two", new java.util.concurrent.atomic.LongAdder());
                    assertThat(registry.find("shadow.checks").counters()).extracting(meter -> meter.getId().getTag("scope"))
                            .containsOnly("step.first", "other");
                    assertThat(registry.find("shadow.remote.http.attempts").functionCounters())
                            .extracting(meter -> meter.getId().getTag("operation")).containsExactly("one");
                });
    }

    @Test
    void localCallbacksUseTheDefaultPolicyAndPreserveTheOriginalException() {
        var reports = new LinkedBlockingQueue<Report>();
        runner.withPropertyValues("shadow.enabled=true")
                .withBean(ReportCollector.class, () -> reports::add)
                .run(context -> {
                    Shadow shadow = context.getBean(Shadow.class);
                    int amount = 100;
                    assertThat(shadow.compare("order", () -> amount - 10, () -> amount - 11)).isEqualTo(90);
                    Report report = reports.poll(5, TimeUnit.SECONDS);
                    assertThat(report).isNotNull();
                    assertThat(report.status()).isEqualTo(COMPARED);
                    assertThat(report.finalCheck().value()).isEqualTo(Report.Verdict.MISMATCH);
                    assertThat(report.steps()).isEmpty();

                    var original = new IOException("original");
                    assertThat(assertThrows(IOException.class, () -> shadow.compare("order", () -> {
                        throw original;
                    }, () -> 89))).isSameAs(original);
                    assertThat(shadow.candidateSubmissionCount()).isOne();
                });
    }

    @Test
    void bindsAdaptiveOptionsAndUsesSamplingMetersAtZeroCeiling() {
        runner.withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues("shadow.enabled=true", "shadow.sample-rate=0",
                        "shadow.adaptive-sampling.enabled=true", "shadow.adaptive-sampling.queue-reserve=2")
                .run(context -> {
                    Shadow shadow = context.getBean(Shadow.class);
                    var options = context.getBean(AdaptiveSamplingProperties.class).toSettings();
                    assertThat(options.enabled()).isTrue();
                    assertThat(options.queueReserve()).isEqualTo(2);
                    assertThat(context.getBean(AdaptiveSamplingProperties.class).toFeedback())
                            .isEqualTo(new AdaptiveSampling.Feedback(0.01, 1, 0.01));
                    int result = shadow.compare("order", 1, (input, trace) -> input, (input, trace) -> 2);
                    assertThat(result).isEqualTo(1);
                    var meters = context.getBean(SimpleMeterRegistry.class);
                    assertThat(meters.get("shadow.sampling.rate").gauge().value()).isZero();
                    assertThat(meters.get("shadow.sampling.decisions").tag("decision", "FIXED_SKIP")
                            .functionCounter().count()).isEqualTo(1);
                    assertThat(meters.get("shadow.sampling.decisions").tag("decision", "ADAPTIVE_SKIP")
                            .functionCounter().count()).isZero();
                });
    }

    @Test
    void bindsReportCapacityAndMetersForCollectorDelivery() {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        runner.withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(ReportCollector.class, () -> report -> {
                    entered.countDown();
                    if (!resume.await(3, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Collector was not released");
                    }
                })
                .withPropertyValues("shadow.enabled=true", "shadow.report-capacity=1", "shadow.report-drain-timeout=2s")
                .run(context -> {
                    var shadow = context.getBean(Shadow.class);
                    var meters = context.getBean(SimpleMeterRegistry.class);
                    try {
                        int first = shadow.compare("order", 1, (input, trace) -> input, (input, trace) -> 2);
                        assertThat(first).isEqualTo(1);
                        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                        int second = shadow.compare("other", 2, (input, trace) -> input, (input, trace) -> 3);
                        assertThat(second).isEqualTo(2);
                        assertThat(meters.get("shadow.collection.outstanding").gauge().value()).isEqualTo(1);
                        assertThat(meters.get("shadow.collection.queue.depth").gauge().value()).isZero();
                        assertThat(meters.get("shadow.sampling.decisions").tag("decision", "REPORT_CAPACITY_SKIP")
                                .functionCounter().count()).isEqualTo(1);
                    } finally {
                        resume.countDown();
                    }
                    shadow.close();
                    assertThat(meters.get("shadow.collection.delivered").functionCounter().count()).isEqualTo(1);
                    assertThat(meters.get("shadow.collection.drain.timeouts").functionCounter().count()).isZero();
                    assertThat(meters.get("shadow.collection.outstanding").gauge().value()).isZero();
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"queue-reserve=0", "queue-reserve=-1"})
    void rejectsInvalidAdaptiveOptions(String option) {
        runner.withPropertyValues("shadow.adaptive-sampling." + option).run(context ->
                assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining("Invalid shadow.adaptive-sampling"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "false", "off" })
    void disabledShadowKeepsConcreteBeanLookupAndInjectionAndRunsOnlyAsIs(String enabled) {
        ApplicationContextRunner inactive = runner.withBean("pricingSteps", PricingSteps.class)
                .withUserConfiguration(PricingConfiguration.class)
                .withPropertyValues("shadow.steps.price.mode=BOTH");
        if (enabled != null) {
            inactive = inactive.withPropertyValues("shadow.enabled=" + enabled);
        }
        inactive.run(context -> {
            PricingSteps steps = context.getBean("pricingSteps", PricingSteps.class);
            assertThat(context.getBean(PricingSteps.class)).isSameAs(steps);
            assertThat(context.getBean(PricingConsumer.class).steps()).isSameAs(steps);
            assertThat(AopUtils.isAopProxy(steps)).isFalse();
            assertThat(context).doesNotHaveBean(ShadowStepAdvisor.class);
            if (enabled != null) {
                assertThat(context).doesNotHaveBean(AopConfigUtils.AUTO_PROXY_CREATOR_BEAN_NAME);
            }
            Shadow shadow = context.getBean(Shadow.class);
            AtomicInteger baselineCalls = new AtomicInteger();
            int price = shadow.compare("order", 0, (input, trace) -> trace.step("price", "order", () -> {
                baselineCalls.incrementAndGet();
                return steps.price();
            }), (input, trace) -> {
                throw new AssertionError("disabled candidate");
            });
            assertThat(price).isEqualTo(42);
            assertThat(baselineCalls.get()).isEqualTo(1);
            for (Report.Status status : Report.Status.values()) {
                assertThat(shadow.outcomeCount(status)).isZero();
            }
        });
    }

    @Test
    void disabledShadowLeavesAnotherAdvisorAndItsProxyWorking() {
        runner.withPropertyValues("shadow.enabled=false")
                .withBean("pricingSteps", PricingSteps.class)
                .withBean(Notification.class)
                .withBean(DefaultAdvisorAutoProxyCreator.class)
                .withBean(NameMatchMethodPointcutAdvisor.class, () -> {
                    var advisor = new NameMatchMethodPointcutAdvisor(
                            (MethodInterceptor) invocation -> invocation.proceed() + " advised");
                    advisor.setMappedName("message");
                    return advisor;
                })
                .run(context -> {
                    assertThat(context).doesNotHaveBean(ShadowStepAdvisor.class);
                    assertThat(AopUtils.isAopProxy(context.getBean(PricingSteps.class))).isFalse();
                    Notification notification = context.getBean(Notification.class);
                    assertThat(AopUtils.isAopProxy(notification)).isTrue();
                    assertThat(notification.message()).isEqualTo("original advised");
                });
    }

    @Test
    void deliveryMetersShareOneEngineReadPerScrape() {
        var now = new java.util.concurrent.atomic.AtomicLong();
        var snapshot = new ShadowMetricsAutoConfiguration.DeliverySnapshot(now::get);
        runner.run(context -> {
            var shadow = context.getBean(Shadow.class);
            var first = snapshot.read(shadow, 0);
            for (int meter = 1; meter < 5; meter++) {
                assertThat(snapshot.read(shadow, meter)).isSameAs(first);
            }
            var next = snapshot.read(shadow, 0);
            assertThat(next).isNotSameAs(first);
            now.addAndGet(java.time.Duration.ofMillis(101).toNanos());
            assertThat(snapshot.read(shadow, 1)).isNotSameAs(next);
        });
    }

    @Test
    void bindsExplicitPoliciesUsesCustomBeansAndRecordsMicrometerMetrics() {
        LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
        runner.withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(ReportCollector.class, () -> reports::add)
                .withBean(ValueComparator.class, () -> (op, key, left, right) ->
                        ((String) left).equalsIgnoreCase((String) right))
                .withPropertyValues("shadow.enabled=true", "shadow.sample-rate=1", "shadow.timeout=2s",
                        "shadow.workers=1", "shadow.queue-capacity=3", "shadow.max-measured-steps=12",
                        "shadow.final-check.mode=VALUE", "shadow.steps.shipping.mode=TIME",
                        "shadow.steps.shipping.absolute-tolerance=1h",
                        "shadow.steps.shipping.relative-tolerance=0.4")
                .run(context -> {
                    assertThat(context).hasSingleBean(Shadow.class).hasSingleBean(ReportCollector.class)
                            .hasSingleBean(ValueComparator.class);
                    ShadowProperties properties = context.getBean(ShadowProperties.class);
                    assertThat(properties.enabled()).isTrue();
                    assertThat(properties.timeout()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(properties.workers()).isEqualTo(1);
                    assertThat(properties.queueCapacity()).isEqualTo(3);
                    assertThat(properties.maxMeasuredSteps()).isEqualTo(12);
                    assertThat(properties.steps().get("shipping").mode()).isEqualTo(Mode.TIME);
                    assertThat(properties.steps().get("shipping").relativeTolerance()).isEqualTo(0.4);
                    Shadow shadow = context.getBean(Shadow.class);
                    String result = shadow.compare("shipping", 2, (input, trace) -> {
                        trace.step("shipping", "private-repeat-key", () -> input);
                        return "ABC";
                    }, (input, trace) -> {
                        trace.step("shipping", "private-repeat-key", () -> input + 1);
                        return "abc";
                    });
                    assertThat(result).isEqualTo("ABC");
                    Report report = reports.poll(5, TimeUnit.SECONDS);
                    assertThat(report).isNotNull();
                    assertThat(report.status()).isEqualTo(COMPARED);
                    assertThat(report.finalCheck().value()).isEqualTo(MATCH);
                    assertThat(report.steps().get(0).time()).isEqualTo(WITHIN_TOLERANCE);
                    SimpleMeterRegistry registry = context.getBean(SimpleMeterRegistry.class);
                    assertThat(registry.get("shadow.outcomes").tag("status", "COMPARED").functionCounter().count())
                            .isEqualTo(1);
                    assertThat(registry.get("shadow.queue").timer().count()).isEqualTo(1);
                    assertThat(registry.get("shadow.execution").tags("scope", "step.shipping", "side", "to-be")
                            .timer().count()).isEqualTo(1);
                    assertThat(registry.getMeters().stream().map(meter -> meter.getId().toString()))
                            .noneMatch(id -> id.contains("private-repeat-key"));
                });
    }

    @Test
    void defaultLoggingContainsOnlyFixedStatusAndCounts(CapturedOutput output) {
        runner.withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new).run(context -> {
            Report.Check check = new Report.Check(new Report.Key("private-id", "private-key"),
                    Report.Structure.MATCHED, 1, 1, Report.Verdict.MISMATCH, Report.Verdict.DISABLED, null);
            context.getBean(ReportCollector.class).collect(
                    new Report("private-operation", COMPARED, 3L, true, null, List.of(check)));
            context.getBean(ReportCollector.class).collect(
                    new Report("private-operation", Report.Status.CANDIDATE_FAILED, 0L, true, null, List.of()));
            assertThat(output).contains("shadow status=COMPARED", "mismatches=1", "shadow status=CANDIDATE_FAILED")
                    .doesNotContain("private-operation", "private-id", "private-key");
        });
    }

    interface Pricing {
        int price();
    }

    static class PricingSteps implements Pricing {
        @Override
        @ShadowStep(name = "price")
        public int price() {
            return 42;
        }
    }

    record PricingConsumer(PricingSteps steps) {
    }

    @Configuration(proxyBeanMethods = false)
    static class PricingConfiguration {
        @Bean
        @Lazy
        PricingConsumer pricingConsumer(PricingSteps steps) {
            return new PricingConsumer(steps);
        }
    }

    static class Notification {
        public String message() {
            return "original";
        }
    }
}
