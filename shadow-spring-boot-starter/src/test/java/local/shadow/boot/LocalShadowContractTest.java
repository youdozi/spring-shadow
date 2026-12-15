package local.shadow.boot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.Mode;
import local.shadow.Report;
import local.shadow.Report.BindingReason;
import local.shadow.Report.BindingSide;
import local.shadow.Report.MissingSide;
import local.shadow.Report.RequiredStepGap;
import local.shadow.Report.Status;
import local.shadow.Report.StepBindingMismatch;
import local.shadow.Report.Structure;
import local.shadow.Report.Verdict;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.boot.ShadowMethodBindingTest.Rules;
import local.shadow.boot.ShadowMethodBindingTest.SourceRules;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.TargetSource;
import org.springframework.aop.config.AopConfigUtils;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalShadowContractTest {
    private static final String YAML = """
            operation: order
            version: 1
            schemaVersion: 1
            absoluteToleranceNanos: 1000000
            relativeTolerance: 0.20
            inputs: [{id: price, type: INT64, unit: KRW}]
            final: {mode: BOTH, type: INT64, unit: KRW}
            steps:
              - {id: discount, required: true, mode: BOTH, type: INT64, unit: KRW}
            methodBindings:
              SOURCE:
                - {id: discount, class: %s, method: amount, parameters: [int], beanName: sourceAlias}
              TARGET:
                - {id: discount, class: %s, method: amount, parameters: [int], beanName: target}
            """.formatted(SourceRules.class.getName(), SourceRules.class.getName());

    @TempDir
    Path directory;

    private final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, ShadowMetricsAutoConfiguration.class))
            .withBean("source", Rules.class, SourceRules::new)
            .withBean("target", Rules.class, SourceRules::new)
            .withBean("plain", Object.class, Object::new)
            .withBean("prototypeRules", Rules.class, SourceRules::new,
                    definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE))
            .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(ReportCollector.class, () -> reports::add)
            .withInitializer(context -> context.addBeanFactoryPostProcessor(factory ->
                    ((BeanDefinitionRegistry) factory).registerAlias("source", "sourceAlias")))
            .withPropertyValues("shadow.enabled=true", "shadow.timeout=5s", "shadow.final-check.mode=OFF");

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void validatesAliasAndDistinguishesEqualSingletonProxiesInBothRoles(boolean classProxy) throws Exception {
        ApplicationContextRunner configured = configured(YAML);
        if (classProxy) {
            configured = configured.withInitializer(context -> context.addBeanFactoryPostProcessor(factory ->
                    AopConfigUtils.forceAutoProxyCreatorToUseClassProxying((BeanDefinitionRegistry) factory)));
        }
        configured.run(context -> {
            Shadow shadow = context.getBean(Shadow.class);
            Rules source = context.getBean("source", Rules.class);
            Rules target = context.getBean("target", Rules.class);
            assertThat(source).isSameAs(context.getBean("sourceAlias")).isEqualTo(target).isNotSameAs(target);
            assertThat(AopUtils.isCglibProxy(source)).isEqualTo(classProxy);
            assertThat(AopUtils.isJdkDynamicProxy(target)).isEqualTo(!classProxy);
            assertThat(compare(shadow, source, target).status()).isEqualTo(Status.COMPARED);
            for (BindingSide side : BindingSide.values()) {
                Report report = compare(shadow, side == BindingSide.TARGET ? source : target,
                        side == BindingSide.SOURCE ? target : source);
                assertBinding(report, side, BindingReason.BEAN_INSTANCE);
            }
            var meters = context.getBean(SimpleMeterRegistry.class);
            for (BindingSide side : BindingSide.values()) {
                assertThat(meters.get("shadow.binding.mismatch")
                        .tags("scope", "step.discount", "side", side.name()).counter().count()).isEqualTo(1);
            }
            for (String side : new String[]{"SOURCE", "TARGET"}) {
                assertThat(meters.get("shadow.binding.mismatch.reason").tags("scope", "step.discount",
                        "side", side, "reason", "BEAN_INSTANCE").counter().count()).isEqualTo(2);
            }
            for (String axis : new String[]{"value", "time"}) {
                assertThat(meters.get("shadow.checks").tags("scope", "step.discount",
                        "axis", axis, "verdict", "EXCLUDED").counter().count()).isEqualTo(3);
            }
            for (String scope : new String[]{"final", "step.discount"}) {
                assertThat(meters.get("shadow.checks").tags("scope", scope, "axis", "value",
                        "verdict", "MATCH").counter().count()).isEqualTo(1);
                for (String side : new String[]{"as-is", "to-be"}) {
                    assertThat(meters.get("shadow.execution").tags("scope", scope, "side", side).timer().count())
                            .isEqualTo(1);
                }
            }
        });
    }

    @ParameterizedTest
    @EnumSource(MissingSide.class)
    void reportsMissingRequiredStepsAndIgnoresAnOmittedOptionalStep(MissingSide side) throws Exception {
        configured(withoutBindings().replace("steps:\n",
                "steps:\n  - {id: optional, required: false, mode: BOTH, type: INT64, unit: KRW}\n"))
                .run(context -> {
                    Shadow shadow = context.getBean(Shadow.class);
                    int result = shadow.compare("order", 8500,
                            (price, trace) -> side == MissingSide.TARGET
                                    ? trace.step("discount", "one", () -> price) : price,
                            (price, trace) -> side == MissingSide.SOURCE
                                    ? trace.step("discount", "one", () -> price) : price);
                    assertThat(result).isEqualTo(8500);
                    Report report = next();
                    assertThat(report.status()).isEqualTo(Status.REQUIRED_STEPS_MISSING);
                    assertThat(report.finalCheck().value()).isEqualTo(Verdict.MATCH);
                    assertThat(report.requiredStepGaps()).containsExactly(new RequiredStepGap("discount", side, Mode.BOTH));
                    assertThat(report.valueCounts()).isEqualTo(new Report.Counts(1, 1));
                    assertThat(report.timeCounts()).isEqualTo(new Report.Counts(1, 1));
                    if (side == MissingSide.BOTH) {
                        assertThat(report.steps()).isEmpty();
                    } else {
                        assertThat(report.steps()).singleElement().satisfies(step -> {
                            assertThat(step.structure()).isEqualTo(side == MissingSide.SOURCE
                                    ? Structure.EXTRA : Structure.MISSING);
                            assertThat(step.timing()).isNull();
                        });
                    }
                    var meters = context.getBean(SimpleMeterRegistry.class);
                    assertThat(meters.get("shadow.required.missing").tags("scope", "step.discount", "side", side.name())
                            .counter().count()).isEqualTo(1);
                    assertThat(meters.find("shadow.execution").tag("scope", "step.discount").timer()).isNull();
                    assertThat(meters.find("shadow.checks").tag("scope", "step.optional").counter()).isNull();
                });
    }

    @Test
    void rejectsWrongOverloadDirectInstrumentationAndUntrustedRecorder() throws Exception {
        var method = SourceRules.class.getMethod("amount", int.class);
        var annotation = method.getAnnotation(local.shadow.ShadowStep.class);
        configured(YAML).run(context -> {
            Shadow shadow = context.getBean(Shadow.class);
            Rules source = context.getBean("source", Rules.class);
            Rules target = context.getBean("target", Rules.class);
            shadow.compare("order", 8500, (price, trace) -> source.amount(price),
                    (price, trace) -> target.amount(price.longValue()));
            assertBinding(next(), BindingSide.TARGET, BindingReason.METHOD);
            shadow.compare("order", 8500, (price, trace) -> trace.step("discount", "direct", () -> source.amount(price)),
                    (price, trace) -> Shadow.recordStep(annotation, () -> price));
            assertBinding(next(), BindingSide.BOTH, BindingReason.METHOD);
            shadow.compare("order", 8500, (price, trace) -> new Shadow.StepRecorder().record(
                    annotation, SourceRules.class, method, source, () -> price), (price, trace) -> target.amount(price));
            assertBinding(next(), BindingSide.SOURCE, BindingReason.METHOD);
        });
    }

    @Test
    void rejectsInvocationWithUnverifiableProxyIdentity() throws Exception {
        configured(YAML).run(context -> {
            Shadow shadow = context.getBean(Shadow.class);
            Rules source = context.getBean("source", Rules.class);
            Rules target = context.getBean("target", Rules.class);
            Object receiver = ShadowStepAdvisor.singletonTarget(target);
            ProxyFactory dynamic = new ProxyFactory(Rules.class, new TargetSource() {
                @Override public Class<?> getTargetClass() { return SourceRules.class; }
                @Override public boolean isStatic() { return false; }
                @Override public Object getTarget() { return receiver; }
                @Override public void releaseTarget(Object released) { }
            });
            dynamic.addAdvisor(context.getBean(ShadowStepAdvisor.class));
            assertBinding(compare(shadow, source, (Rules) dynamic.getProxy()), BindingSide.TARGET,
                    BindingReason.BEAN_IDENTITY_UNAVAILABLE);
        });
    }

    @Test
    void acceptsDifferentBeansWithMethodOnlyContract() throws Exception {
        configured(YAML.replace(", beanName: sourceAlias", "").replace(", beanName: target", "")).run(context -> {
            Shadow shadow = context.getBean(Shadow.class);
            Rules source = context.getBean("source", Rules.class);
            Rules target = context.getBean("target", Rules.class);
            assertThat(compare(shadow, target, source).status()).isEqualTo(Status.COMPARED);
            shadow.compare("order", 8500, (price, trace) -> source.amount(price.longValue()),
                    (price, trace) -> target.amount(price));
            assertBinding(next(), BindingSide.SOURCE, BindingReason.METHOD);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOURCE", "TARGET"})
    void rejectsInvalidNamesTypesScopesAndMethodsAtStartup(String role) throws Exception {
        String expectedName = role.equals("SOURCE") ? "sourceAlias" : "target";
        String binding = "parameters: [int], beanName: " + expectedName;
        for (String replacement : new String[]{"absent", "plain", "prototypeRules"}) {
            String diagnostic = switch (replacement) {
                case "absent" -> "Spring bean does not exist";
                case "plain" -> "Spring bean type differs from method binding";
                default -> "Spring bean must be a singleton";
            };
            configured(YAML.replace(binding, "parameters: [int], beanName: " + replacement)).run(context ->
                    assertThat(context.getStartupFailure()).hasStackTraceContaining(diagnostic + " for " + role + "/discount"));
        }
        configured(YAML.replace(binding, "parameters: [String], beanName: " + expectedName)).run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("unresolvable method binding for " + role + "/discount"));
    }

    @Test
    void rejectsMalformedContractAtStartupButIgnoresItWhenDisabled() throws Exception {
        var malformed = configured("malformed contract");
        malformed.run(context -> assertThat(context.getStartupFailure()).hasStackTraceContaining("Invalid shadow contract"));
        malformed.withPropertyValues("shadow.enabled=false").run(context -> {
            assertThat(AopUtils.isAopProxy(context.getBean("source"))).isFalse();
            Shadow shadow = context.getBean(Shadow.class);
            int result = shadow.compare("order", 8500, (price, trace) -> price, (price, trace) -> {
                throw new AssertionError("Disabled candidate");
            });
            assertThat(result).isEqualTo(8500);
            assertThat(reports).isEmpty();
        });
    }

    @Test
    void preservesExceptionsAndRunsCandidateIndependently() throws Exception {
        configured(YAML).run(context -> {
            Shadow shadow = context.getBean(Shadow.class);
            Rules source = context.getBean("source", Rules.class);
            Rules target = context.getBean("target", Rules.class);
            IOException failure = new IOException("source");
            assertThatThrownBy(() -> shadow.compare("order", 8500, (price, trace) -> {
                source.amount(price);
                throw failure;
            }, (price, trace) -> {
                throw new AssertionError("Candidate must not run after AS-IS failure");
            })).isSameAs(failure);
            Thread caller = Thread.currentThread();
            var release = new CountDownLatch(1);
            var started = new CountDownLatch(1);
            try {
                int result = shadow.compare("order", 8500, (price, trace) -> source.amount(price), (price, trace) -> {
                    started.countDown();
                    if (Thread.currentThread() == caller || !release.await(2, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Candidate must run asynchronously");
                    }
                    return target.amount(price);
                });
                assertThat(result).isEqualTo(8500);
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(reports).isEmpty();
            } finally {
                release.countDown();
            }
            assertThat(next().status()).isEqualTo(Status.COMPARED);
            shadow.compare("order", 8500, (price, trace) -> target.amount(price), (price, trace) -> {
                throw new IOException("target");
            });
            Report failed = next();
            assertThat(failed.status()).isEqualTo(Status.CANDIDATE_FAILED);
            assertThat(failed.stepBindingMismatches()).containsExactly(new StepBindingMismatch(
                    "discount", BindingSide.SOURCE, Mode.BOTH, Set.of(BindingReason.BEAN_INSTANCE), Set.of()));
        });
    }

    @Test
    void unmatchedOperationDoesNotFallBackToUnboundComparison() throws Exception {
        configured(YAML).run(context -> {
            Shadow shadow = context.getBean(Shadow.class);
            int result = shadow.compare("other", 8500, (price, trace) -> price, (price, trace) -> {
                throw new AssertionError("Unconfigured candidate");
            });
            assertThat(result).isEqualTo(8500);
            assertThat(next().status()).isEqualTo(Status.COLLECTION_FAILED);
        });
    }

    private ApplicationContextRunner configured(String yaml) throws IOException {
        Path contract = directory.resolve("order.yml");
        Files.writeString(contract, yaml);
        return runner.withPropertyValues("shadow.contract-location=file:" + contract);
    }

    private static String withoutBindings() {
        return YAML.substring(0, YAML.indexOf("methodBindings:"));
    }

    private Report compare(Shadow shadow, Rules source, Rules target) throws InterruptedException {
        int result = shadow.compare("order", 8500, (price, trace) -> source.amount(price),
                (price, trace) -> target.amount(price));
        assertThat(result).isEqualTo(8500);
        return next();
    }

    private Report next() throws InterruptedException {
        Report report = reports.poll(5, TimeUnit.SECONDS);
        assertThat(report).isNotNull();
        assertThat(report.comparisonId()).isNull();
        assertThat(report.httpNanos()).isNull();
        return report;
    }

    private static void assertBinding(Report report, BindingSide side, BindingReason reason) {
        assertThat(report.status()).isEqualTo(Status.STEP_BINDING_MISMATCH);
        assertThat(report.stepBindingMismatches()).containsExactly(new StepBindingMismatch("discount", side, Mode.BOTH,
                side == BindingSide.TARGET ? Set.of() : Set.of(reason), side == BindingSide.SOURCE ? Set.of() : Set.of(reason)));
        assertThat(report.finalCheck()).isNull();
        assertThat(report.requiredStepGaps()).isEmpty();
        assertThat(report.steps()).isEmpty();
        assertThat(report.valueCounts()).isEqualTo(new Report.Counts(0, 1));
        assertThat(report.timeCounts()).isEqualTo(new Report.Counts(0, 1));
    }
}
