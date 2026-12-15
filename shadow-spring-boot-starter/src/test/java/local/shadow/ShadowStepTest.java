package local.shadow;

import static local.shadow.Report.Status.CANDIDATE_FAILED;
import static local.shadow.Report.Status.COLLECTION_FAILED;
import static local.shadow.Report.Status.COMPARED;
import static local.shadow.Report.Structure.DUPLICATE;
import static local.shadow.Report.Structure.EXTRA;
import static local.shadow.Report.Structure.MATCHED;
import static local.shadow.Report.Structure.MISSING;
import static local.shadow.Report.Verdict.DISABLED;
import static local.shadow.Report.Verdict.EXCLUDED;
import static local.shadow.Report.Verdict.MATCH;
import static local.shadow.Report.Verdict.MISMATCH;
import static local.shadow.Report.Verdict.REGRESSION;
import static local.shadow.Report.Verdict.WITHIN_TOLERANCE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.Report.Check;
import local.shadow.Report.Timing;
import local.shadow.boot.ShadowAutoConfiguration;
import local.shadow.boot.ShadowMetricsAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ShadowStepTest {
    private final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, ShadowMetricsAutoConfiguration.class))
            .withBean(Steps.class)
            .withPropertyValues("shadow.workers=1", "shadow.timeout=3s");

    @Test
    void recordsAnnotationModesWithoutStepConfigurationAndPreservesReturnIdentity() {
        collecting().run(context -> {
            var shadow = context.getBean(Shadow.class);
            var steps = context.getBean(Steps.class);
            assertThat(AopUtils.isCglibProxy(steps)).isTrue();
            Object original = new Object();
            AtomicInteger calls = new AtomicInteger();
            Supplier<Object> baseline = () -> {
                calls.incrementAndGet();
                return original;
            };
            Supplier<Object> candidate = () -> {
                calls.incrementAndGet();
                return new Object();
            };
            assertThat(steps.both(baseline)).isSameAs(original);
            Object returned = shadow.compare("modes", 0, (input, trace) -> {
                assertThat(steps.value(baseline)).isSameAs(original);
                assertThat(steps.time(baseline)).isSameAs(original);
                return steps.both(baseline);
            }, (input, trace) -> {
                steps.both(candidate);
                steps.time(candidate);
                steps.value(candidate);
                return original;
            });
            assertThat(returned).isSameAs(original);
            Report report = next();
            assertThat(report.status()).isEqualTo(COMPARED);
            assertThat(report.finalCheck().value()).isEqualTo(MATCH);
            assertThat(report.steps()).hasSize(3).allSatisfy(step -> {
                assertThat(step.structure()).isEqualTo(MATCHED);
                assertThat(step.baselineCount()).isEqualTo(1);
                assertThat(step.candidateCount()).isEqualTo(1);
            });
            assertThat(step(report, "value").value()).isEqualTo(MISMATCH);
            assertThat(step(report, "value").time()).isEqualTo(DISABLED);
            assertThat(step(report, "value").timing()).isNull();
            assertThat(step(report, "time").value()).isEqualTo(DISABLED);
            assertThat(step(report, "time").timing()).isNotNull();
            assertThat(step(report, "both").value()).isEqualTo(MISMATCH);
            assertThat(step(report, "both").timing()).isNotNull();
            assertThat(calls.get()).isEqualTo(7);
        });
    }

    @Test
    void annotationUsesOneMillisecondAndTwentyPercentWhenThereIsNoStepConfiguration() {
        AtomicLong clock = new AtomicLong();
        collecting().run(context -> {
            var steps = context.getBean(Steps.class);
            try (Shadow shadow = engine(true, 1, Policy.OFF, Map.of(), clock)) {
                shadow.compare("absolute-boundary", 0, (input, trace) -> steps.both(() -> advance(clock, 1, "same")),
                        (input, trace) -> steps.both(() -> advance(clock, 2, "same")));
                assertThat(step(next(), "both").time()).isEqualTo(WITHIN_TOLERANCE);
                shadow.compare("relative-boundary", 0, (input, trace) -> steps.both(() -> advance(clock, 10, "same")),
                        (input, trace) -> steps.both(() -> advance(clock, 12, "same")));
                assertThat(step(next(), "both").time()).isEqualTo(WITHIN_TOLERANCE);
                shadow.compare("above-both", 0, (input, trace) -> steps.both(() -> advance(clock, 1, "same")),
                        (input, trace) -> steps.both(() -> advance(clock, 3, "same")));
                assertThat(step(next(), "both").time()).isEqualTo(REGRESSION);
            }
        });
    }

    @Test
    void explicitConfigurationOverridesModeAndTimingToleranceIncludingOff() {
        collecting().withPropertyValues("shadow.steps.value.mode=TIME", "shadow.steps.value.absolute-tolerance=1h",
                        "shadow.steps.value.relative-tolerance=0", "shadow.steps.time.mode=VALUE",
                        "shadow.steps.both.mode=OFF")
                .run(context -> {
                    var shadow = context.getBean(Shadow.class);
                    var steps = context.getBean(Steps.class);
                    shadow.compare("overrides", 0, (input, trace) -> exerciseModes(steps, "left"),
                            (input, trace) -> exerciseModes(steps, "right"));
                    Report report = next();
                    assertThat(report.steps()).hasSize(2);
                    assertThat(step(report, "value").value()).isEqualTo(DISABLED);
                    assertThat(step(report, "value").time()).isEqualTo(WITHIN_TOLERANCE);
                    assertThat(step(report, "time").value()).isEqualTo(MISMATCH);
                    assertThat(step(report, "time").time()).isEqualTo(DISABLED);
                });
    }

    @Test
    void explicitAndProxiedStepsHaveIdenticalVerdictsAndTimingAtBothThresholds() {
        AtomicLong clock = new AtomicLong();
        Policy stepPolicy = new Policy(Mode.BOTH, Duration.ofMillis(5), 0.5);
        Policy finalPolicy = new Policy(Mode.BOTH, Duration.ofMillis(30), 0.20);
        collecting().run(context -> {
            var steps = context.getBean(Steps.class);
            assertThat(AopUtils.isAopProxy(steps)).isTrue();
            try (Shadow shadow = engine(true, 1, finalPolicy, Map.of("both", stepPolicy), clock)) {
                long[][] durations = { {10, 15}, {10, 16}, {20, 26}, {5, 10} };
                for (long[] duration : durations) {
                    Supplier<String> baseline = () -> advance(clock, duration[0], "left");
                    Supplier<String> candidate = () -> advance(clock, duration[1], "right");
                    shadow.compare("explicit", 0, (input, trace) -> trace.step("both", "@ShadowStep", baseline),
                            (input, trace) -> trace.step("both", "@ShadowStep", candidate));
                    Report explicit = next();
                    shadow.compare("annotated", 0, (input, trace) -> steps.both(baseline),
                            (input, trace) -> steps.both(candidate));
                    Report annotated = next();
                    assertThat(annotated.status()).isEqualTo(COMPARED);
                    assertThat(annotated.finalCheck()).isEqualTo(explicit.finalCheck());
                    assertThat(annotated.finalCheck().time()).isEqualTo(WITHIN_TOLERANCE);
                    assertThat(annotated.steps()).isEqualTo(explicit.steps()).hasSize(1);
                    assertThat(annotated.valueCounts()).isEqualTo(explicit.valueCounts());
                    assertThat(annotated.timeCounts()).isEqualTo(explicit.timeCounts());
                    Check measured = annotated.steps().getFirst();
                    assertThat(measured.value()).isEqualTo(MISMATCH);
                    assertThat(measured.time()).isEqualTo(duration[1] == 16 ? REGRESSION : WITHIN_TOLERANCE);
                    assertThat(measured.timing()).isEqualTo(new Timing(duration[0] * 1_000_000, duration[1] * 1_000_000));
                }
            }
        });
    }

    @Test
    void unevenCallsShareTheExplicitEngineAndSelfInvocationBypassesProxy() {
        collecting().withPropertyValues("shadow.steps.both.mode=BOTH").run(context -> {
            var shadow = context.getBean(Shadow.class);
            var steps = context.getBean(Steps.class);
            shadow.compare("structure", 0, (input, trace) -> {
                steps.both(() -> "value");
                trace.step("both", "@ShadowStep", () -> "value");
                steps.value(() -> "value");
                steps.callSelf();
                return 1;
            }, (input, trace) -> {
                steps.both(() -> "value");
                steps.time(() -> "value");
                return steps.self();
            });
            Report report = next();
            assertThat(report.steps()).hasSize(4);
            Check duplicate = step(report, "both");
            assertThat(duplicate.structure()).isEqualTo(DUPLICATE);
            assertThat(duplicate.baselineCount()).isEqualTo(2);
            assertThat(duplicate.candidateCount()).isEqualTo(1);
            assertThat(duplicate.value()).isEqualTo(EXCLUDED);
            assertThat(step(report, "value").structure()).isEqualTo(MISSING);
            assertThat(step(report, "time").structure()).isEqualTo(EXTRA);
            assertThat(step(report, "self").structure()).isEqualTo(EXTRA);
        });
    }

    @Test
    void incompatibleAnnotationModesForTheSameMatchedNameReportCollectionFailure() {
        collecting().run(context -> {
            var shadow = context.getBean(Shadow.class);
            var steps = context.getBean(Steps.class);
            shadow.compare("conflict", 0, (input, trace) -> steps.both(() -> "value"),
                    (input, trace) -> steps.conflictingMode());
            assertThat(next().status()).isEqualTo(COLLECTION_FAILED);
        });
    }

    @Test
    void propagatesTheSameCheckedExceptionAndRecordsCaughtFailuresAsExcluded() {
        collecting().run(context -> {
            var shadow = context.getBean(Shadow.class);
            var steps = context.getBean(Steps.class);
            var failure = new Exception("private-exception-value");
            AtomicInteger failures = new AtomicInteger();
            AtomicInteger candidates = new AtomicInteger();
            assertThat(catchThrowable(() -> steps.fail(failure, failures))).isSameAs(failure);
            assertThat(catchThrowable(() -> shadow.compare("baseline-fails", 0,
                    (input, trace) -> steps.fail(failure, failures), (input, trace) -> candidates.incrementAndGet())))
                    .isSameAs(failure);
            assertThat(candidates.get()).isZero();
            assertThat(reports).isEmpty();
            shadow.compare("caught-failures", 0, (input, trace) -> catchFailure(steps, failure, failures),
                    (input, trace) -> catchFailure(steps, failure, failures));
            Check check = step(next(), "failure");
            assertThat(check.structure()).isEqualTo(MATCHED);
            assertThat(check.value()).isEqualTo(EXCLUDED);
            assertThat(check.time()).isEqualTo(EXCLUDED);
            shadow.compare("candidate-fails", 0, (input, trace) -> 7,
                    (input, trace) -> steps.fail(failure, failures));
            assertThat(next().status()).isEqualTo(CANDIDATE_FAILED);
            assertThat(failures.get()).isEqualTo(5);
        });
    }

    @Test
    void restoresTheOuterTraceAfterNestedSuccessFailureAndBypassedComparisons() {
        collecting().run(context -> {
            var outer = context.getBean(Shadow.class);
            var steps = context.getBean(Steps.class);
            AtomicLong clock = new AtomicLong();
            try (Shadow inner = engine(true, 1, Policy.OFF, Map.of(), clock);
                 Shadow disabled = engine(false, 1, Policy.OFF, Map.of(), clock);
                 Shadow excluded = engine(true, 0.5, Policy.OFF, Map.of(), clock)) {
                outer.compare("outer", 0, (input, trace) -> {
                    for (Shadow bypass : new Shadow[] { disabled, excluded }) {
                        String result = bypass.compare("bypassed", input, (order, child) -> steps.both(() -> "silent"),
                                (order, child) -> { throw new AssertionError("bypassed candidate"); });
                        assertThat(result).isEqualTo("silent");
                    }
                    var failure = new Exception("inner baseline");
                    assertThat(catchThrowable(() -> inner.compare("inner-failure", input, (order, child) -> {
                        steps.both(() -> "inner-failure");
                        throw failure;
                    }, (order, child) -> { throw new AssertionError("failed baseline"); }))).isSameAs(failure);
                    inner.compare("inner", input, (order, child) -> steps.both(() -> "inner"),
                            (order, child) -> steps.both(() -> "inner"));
                    return steps.both(() -> "outer");
                }, (input, trace) -> steps.both(() -> "outer"));
                for (int i = 0; i < 2; i++) {
                    Report report = next();
                    assertThat(report.operation()).isIn("outer", "inner");
                    assertThat(report.steps()).singleElement().satisfies(check -> {
                        assertThat(check.structure()).isEqualTo(MATCHED);
                        assertThat(check.value()).isEqualTo(MATCH);
                        assertThat(check.baselineCount()).isEqualTo(1);
                        assertThat(check.candidateCount()).isEqualTo(1);
                    });
                }
                assertThat(reports).isEmpty();
            }
        });
    }

    @Test
    void isolatesConcurrentRequestsAndClearsComparisonScopesOnReusedWorker() {
        AtomicReference<Trace> candidateTrace = new AtomicReference<>();
        AtomicReference<Steps> proxiedSteps = new AtomicReference<>();
        AtomicInteger outsideCalls = new AtomicInteger();
        ValueComparator comparator = (op, key, left, right) -> {
            if (key == null) {
                proxiedSteps.get().self();
                if (candidateTrace.get().observations().size() != 1) {
                    throw new IllegalStateException("Candidate trace still active during value comparison");
                }
                outsideCalls.incrementAndGet();
            }
            return ValueComparator.DEEP_EQUALS.matches(op, key, left, right);
        };
        collecting().withBean(ValueComparator.class, () -> comparator).run(context -> {
            var shadow = context.getBean(Shadow.class);
            var steps = context.getBean(Steps.class);
            proxiedSteps.set(steps);
            CyclicBarrier bothRequests = new CyclicBarrier(2);
            var candidateThreads = ConcurrentHashMap.<Thread>newKeySet();
            try (var callers = Executors.newFixedThreadPool(2)) {
                for (int iteration = 0; iteration < 2; iteration++) {
                    var first = callers.submit(() -> concurrentRequest(shadow, steps, bothRequests, candidateTrace,
                            candidateThreads, "first"));
                    var second = callers.submit(() -> concurrentRequest(shadow, steps, bothRequests, candidateTrace,
                            candidateThreads, "second"));
                    assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("first");
                    assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo("second");
                    assertThat(List.of(next(), next())).extracting(Report::operation)
                            .containsExactlyInAnyOrder("first", "second");
                }
            }
            assertThat(candidateThreads).hasSize(1);
            assertThat(outsideCalls.get()).isEqualTo(4);
            assertThat(shadow.outcomeCount(COMPARED)).isEqualTo(4);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = { "true", "on" })
    void jdkProxyMatchesImplementationAndInterfaceAnnotations(String enabled) {
        collecting().withPropertyValues("shadow.enabled=" + enabled).withBean(Contract.class, ContractSteps::new)
                .run(context -> {
                    var shadow = context.getBean(Shadow.class);
                    var steps = context.getBean(Contract.class);
                    assertThat(AopUtils.isJdkDynamicProxy(steps)).isTrue();
                    shadow.compare("jdk", 0, (input, trace) -> contract(steps), (input, trace) -> contract(steps));
                    assertThat(next().steps()).extracting(check -> check.key().stepId())
                            .containsExactly("implementation", "interface");
                });
    }

    @Test
    void proxiedValuesAndExceptionDetailsStayOutOfReportsDefaultLogsAndMetricTags(CapturedOutput output) {
        runner.withPropertyValues("shadow.enabled=true").withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .run(context -> {
                    var shadow = context.getBean(Shadow.class);
                    var steps = context.getBean(Steps.class);
                    var meters = context.getBean(SimpleMeterRegistry.class);
                    shadow.compare("private-operation", 0, (input, trace) -> steps.both(() -> "secret-as-is"),
                            (input, trace) -> steps.both(() -> "secret-to-be"));
                    shadow.compare("private-failure-operation", 0, (input, trace) -> "ok",
                            (input, trace) -> steps.fail(new Exception("secret-exception"), new AtomicInteger()));
                    await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                            assertThat(output.getAll()).contains("status=COMPARED", "mismatches=2",
                                    "status=CANDIDATE_FAILED"));
                    assertThat(output.getAll()).doesNotContain("secret-", "private-operation",
                            "private-failure-operation");
                    assertThat(meters.getMeters()).extracting(meter -> meter.getId().toString())
                            .noneMatch(id -> id.contains("secret-") || id.contains("private-"));
                });
        collecting().run(context -> {
            var steps = context.getBean(Steps.class);
            context.getBean(Shadow.class).compare("report", 0, (input, trace) -> steps.both(() -> "secret-as-is"),
                    (input, trace) -> steps.both(() -> "secret-to-be"));
            assertThat(next().toString()).doesNotContain("secret-");
        });
    }

    private ApplicationContextRunner collecting() {
        return runner.withPropertyValues("shadow.enabled=true").withBean(ReportCollector.class, () -> reports::add);
    }

    private Report next() throws InterruptedException {
        Report report = reports.poll(5, TimeUnit.SECONDS);
        assertThat(report).isNotNull();
        return report;
    }

    private static Check step(Report report, String name) {
        return report.steps().stream().filter(check -> check.key().stepId().equals(name)).findFirst().orElseThrow();
    }

    private Shadow engine(boolean enabled, double sampleRate, Policy finalPolicy, Map<String, Policy> policies,
                          AtomicLong clock) {
        return new Shadow(new ShadowSettings(enabled, sampleRate, Duration.ofSeconds(3), 1, 8, 32, finalPolicy, policies),
                ValueComparator.DEEP_EQUALS, reports::add, clock::get, () -> 0.75);
    }

    private static Object exerciseModes(Steps steps, String value) {
        steps.value(() -> value);
        steps.time(() -> value);
        return steps.both(() -> value);
    }

    private static String advance(AtomicLong clock, long millis, String value) {
        clock.addAndGet(millis * 1_000_000);
        return value;
    }

    private static int catchFailure(Steps steps, Exception failure, AtomicInteger failures) {
        assertThat(catchThrowable(() -> steps.fail(failure, failures))).isSameAs(failure);
        return 7;
    }

    private static int contract(Contract steps) {
        return steps.fromImplementation() + steps.fromInterface();
    }

    private static String concurrentRequest(Shadow shadow, Steps steps, CyclicBarrier barrier,
                                            AtomicReference<Trace> candidateTrace, Set<Thread> candidateThreads,
                                            String id) throws Exception {
        return shadow.compare(id, id, (input, trace) -> {
            barrier.await(3, TimeUnit.SECONDS);
            return steps.both(() -> input);
        }, (input, trace) -> {
            candidateThreads.add(Thread.currentThread());
            candidateTrace.set(trace);
            return steps.both(() -> input);
        });
    }

    static class Steps {
        @ShadowStep(name = "value")
        public Object value(Supplier<Object> work) {
            return work.get();
        }

        @ShadowStep(name = "time", mode = Mode.TIME)
        public Object time(Supplier<Object> work) {
            return work.get();
        }

        @ShadowStep(name = "both", mode = Mode.BOTH)
        public <T> T both(Supplier<T> work) {
            return work.get();
        }

        @ShadowStep(name = "both", mode = Mode.VALUE)
        public String conflictingMode() {
            return "value";
        }

        public int callSelf() {
            return self();
        }

        @ShadowStep(name = "self")
        public int self() {
            return 1;
        }

        @ShadowStep(name = "failure", mode = Mode.BOTH)
        public int fail(Exception failure, AtomicInteger failures) throws Exception {
            failures.incrementAndGet();
            throw failure;
        }
    }

    interface Contract {
        int fromImplementation();

        @ShadowStep(name = "interface")
        int fromInterface();
    }

    static class ContractSteps implements Contract {
        @Override
        @ShadowStep(name = "implementation")
        public int fromImplementation() {
            return 1;
        }

        @Override
        public int fromInterface() {
            return 2;
        }
    }
}
