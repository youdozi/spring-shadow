package local.shadow.boot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import local.shadow.Mode;
import local.shadow.RemoteTrace;
import local.shadow.Report;
import local.shadow.Report.BindingReason;
import local.shadow.Report.BindingSide;
import local.shadow.Report.Status;
import local.shadow.Report.StepBindingMismatch;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowStep;
import local.shadow.ValueComparator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.config.AopConfigUtils;
import org.springframework.aop.TargetSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ShadowMethodBindingTest {
    private static final String YAML = """
            operation: order
            version: 1
            schemaVersion: 1
            absoluteToleranceNanos: 1000000
            relativeTolerance: 0.20
            inputs: []
            final: {mode: VALUE, type: INT64, unit: KRW}
            steps:
              - {id: discount, required: true, mode: BOTH, type: INT64, unit: KRW}
            methodBindings:
              SOURCE:
                - {id: discount, class: %s, method: amount, parameters: [int]}
              TARGET:
                - {id: discount, class: %s, method: promotion, parameters: [long]}
            """.formatted(SourceRules.class.getName(), TargetRules.class.getName());

    private static final RemoteContract CONTRACT = new RemoteContract("order", 1, Set.of(), Set.of("discount"));
    private final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final AtomicInteger comparisons = new AtomicInteger();
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class))
            .withBean("sourceRules", Rules.class, SourceRules::new)
            .withBean("substitute", Rules.class, OtherSourceRules::new)
            .withBean(TargetRules.class, TargetRules::new)
            .withBean(ReportCollector.class, () -> reports::add)
            .withBean(ValueComparator.class, () -> (operation, key, left, right) -> {
                comparisons.incrementAndGet();
                return ValueComparator.DEEP_EQUALS.matches(operation, key, left, right);
            })
            .withPropertyValues("shadow.timeout=5s");

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void distinguishesEqualSingletonsByProxyIdentityThroughBothProxyTypes(boolean classProxy) {
        String named = YAML.replace("parameters: [int]", "parameters: [int], beanName: sourceAlias")
                .replace(TargetRules.class.getName() + ", method: promotion, parameters: [long]",
                        SourceRules.class.getName() + ", method: amount, parameters: [int], beanName: targetRules");
        ApplicationContextRunner enabled = runner.withPropertyValues("shadow.enabled=true")
                .withBean("sourceTwin", Rules.class, SourceRules::new)
                .withBean("targetRules", Rules.class, SourceRules::new)
                .withBean("targetTwin", Rules.class, SourceRules::new)
                .withInitializer(context -> context.addBeanFactoryPostProcessor(factory -> {
                    var definitions = (BeanDefinitionRegistry) factory;
                    definitions.registerAlias("sourceRules", "sourceAlias");
                    if (classProxy) {
                        AopConfigUtils.forceAutoProxyCreatorToUseClassProxying(definitions);
                    }
                }));
        enabled.run(context -> {
            var beans = context.getBeanFactory();
            var advisor = context.getBean(ShadowStepAdvisor.class);
            var shadow = context.getBean(Shadow.class);
            var contract = parse(named);
            var source = contract.definition(RemoteProperties.Role.SOURCE, beans.getBeanClassLoader(), advisor.recorder(), beans);
            var target = contract.definition(RemoteProperties.Role.TARGET, beans.getBeanClassLoader(), advisor.recorder(), beans);
            Rules original = context.getBean("sourceRules", Rules.class);
            Rules twin = context.getBean("sourceTwin", Rules.class);
            Rules candidate = context.getBean("targetRules", Rules.class);
            Rules candidateTwin = context.getBean("targetTwin", Rules.class);
            assertThat(original).isSameAs(context.getBean("sourceAlias"));
            assertThat(twin).isNotSameAs(original).isEqualTo(original);
            assertThat(candidateTwin).isNotSameAs(candidate).isEqualTo(candidate);
            assertThat(AopUtils.isCglibProxy(original)).isEqualTo(classProxy);
            assertThat(AopUtils.isJdkDynamicProxy(original)).isEqualTo(!classProxy);
            assertThat(AopUtils.isCglibProxy(candidateTwin)).isEqualTo(classProxy);
            assertThat(AopUtils.isJdkDynamicProxy(candidateTwin)).isEqualTo(!classProxy);

            for (BindingSide side : BindingSide.values()) {
                Rules actualSource = side == BindingSide.TARGET ? original : twin;
                Rules actualTarget = side == BindingSide.SOURCE ? candidate : candidateTwin;
                int result = shadow.compareRemote("order", 1000, (price, trace) -> actualSource.amount(price),
                        (id, price) -> reply(shadow, price, (input, trace) -> actualTarget.amount(input), target),
                        CONTRACT.projection(), source);
                assertThat(result).isEqualTo(1000);
                Report report = next();
                Set<BindingReason> reason = Set.of(BindingReason.BEAN_INSTANCE);
                assertThat(report.status()).isEqualTo(Status.STEP_BINDING_MISMATCH);
                assertThat(report.stepBindingMismatches()).containsExactly(new StepBindingMismatch("discount", side, Mode.BOTH,
                        side == BindingSide.TARGET ? Set.of() : reason, side == BindingSide.SOURCE ? Set.of() : reason));
                assertThat(report.valueCounts()).isEqualTo(new Report.Counts(0, 1));
                assertThat(report.timeCounts()).isEqualTo(new Report.Counts(0, 1));
            }
            assertThat(comparisons).hasValue(0);
            shadow.compareRemote("order", 1000, (price, trace) -> original.amount(price),
                    (id, price) -> reply(shadow, price, (input, trace) -> candidate.amount(input), target),
                    CONTRACT.projection(), source);
            assertThat(next().status()).isEqualTo(Status.COMPARED);

            SourceRules actualReceiver = (SourceRules) ShadowStepAdvisor.singletonTarget(original);
            ProxyFactory factory = new ProxyFactory(Rules.class, new TargetSource() {
                @Override public Class<?> getTargetClass() { return SourceRules.class; }
                @Override public boolean isStatic() { return false; }
                @Override public Object getTarget() { return actualReceiver; }
                @Override public void releaseTarget(Object released) { }
            });
            factory.addAdvisor(advisor);
            Rules dynamic = (Rules) factory.getProxy();
            shadow.compareRemote("order", 1000, (price, trace) -> dynamic.amount(price),
                    (id, price) -> reply(shadow, price, (input, trace) -> candidate.amount(input), target),
                    CONTRACT.projection(), source);
            assertThat(next().stepBindingMismatches()).containsExactly(new StepBindingMismatch("discount",
                    BindingSide.SOURCE, Mode.BOTH, Set.of(BindingReason.BEAN_IDENTITY_UNAVAILABLE), Set.of()));
            beans.registerSingleton("dynamicRules", dynamic);
            assertThatIllegalArgumentException().isThrownBy(() -> parse(named.replace("sourceAlias", "dynamicRules"))
                    .definition(RemoteProperties.Role.SOURCE, beans.getBeanClassLoader(), advisor.recorder(), beans))
                    .withMessageContaining("identity cannot be verified for SOURCE/discount");

            assertThat(contract.identity()).isNotEqualTo(parse(named.replace("sourceAlias", "sourceRules")).identity());
            assertThat(parse(named.replace("beanName: sourceAlias", "beanName: 'sourceAlias'")).identity())
                    .isEqualTo(contract.identity());
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifiesExactImplementationAndOverloadThroughBothProxyTypes(boolean classProxy) {
        var enabled = runner.withPropertyValues("shadow.enabled=true");
        if (classProxy) {
            enabled = enabled.withInitializer(context -> context.addBeanFactoryPostProcessor(factory ->
                    AopConfigUtils.forceAutoProxyCreatorToUseClassProxying((BeanDefinitionRegistry) factory)));
        }
        enabled.run(context -> {
            var shadow = context.getBean(Shadow.class);
            var recorder = context.getBean(ShadowStepAdvisor.class).recorder();
            var contract = parse(YAML);
            var sourceDefinition = definition(contract, RemoteProperties.Role.SOURCE, recorder);
            var targetDefinition = definition(contract, RemoteProperties.Role.TARGET, recorder);
            var source = context.getBean("sourceRules", Rules.class);
            var substitute = context.getBean("substitute", Rules.class);
            var target = context.getBean(TargetRules.class);
            assertThat(AopUtils.isCglibProxy(source)).isEqualTo(classProxy);
            assertThat(AopUtils.isJdkDynamicProxy(source)).isEqualTo(!classProxy);

            Shadow.Operation<Integer, Integer, RuntimeException> goodSource = (input, trace) -> source.amount(input);
            RemoteTrace.Exchange<Integer> goodTarget = (id, input) ->
                    reply(shadow, input, (price, trace) -> target.promotion(price.longValue()), targetDefinition);
            RemoteTrace.Exchange<Integer> wrongTarget = (id, input) ->
                    reply(shadow, input, (price, trace) -> target.copied(price), targetDefinition);
            AtomicInteger sourceCalls = new AtomicInteger();
            Shadow.Operation<Integer, Integer, RuntimeException> wrongOverload = (input, trace) -> {
                sourceCalls.incrementAndGet();
                return source.amount(input.longValue());
            };
            assertThat(shadow.compareRemote("order", 1000, goodSource, goodTarget, CONTRACT.projection(), sourceDefinition))
                    .isEqualTo(1000);
            Report match = next();
            assertThat(match.status()).isEqualTo(Status.COMPARED);
            assertThat(match.steps()).singleElement().satisfies(step -> assertThat(step.value()).isEqualTo(Report.Verdict.MATCH));
            assertThat(comparisons).hasValue(2);

            assertThat(shadow.compareRemote("order", 1000, wrongOverload, wrongTarget, CONTRACT.projection(), sourceDefinition))
                    .isEqualTo(1000);
            assertMismatch(next(), BindingSide.BOTH);
            assertThat(sourceCalls).hasValue(1);

            shadow.compareRemote("order", 1000, (input, trace) -> substitute.amount(input),
                    goodTarget, CONTRACT.projection(), sourceDefinition);
            assertMismatch(next(), BindingSide.SOURCE);
            shadow.compareRemote("order", 1000, goodSource, wrongTarget, CONTRACT.projection(), sourceDefinition);
            assertMismatch(next(), BindingSide.TARGET);

            shadow.compareRemote("order", 1000, (input, trace) -> trace.step("discount", "manual", () -> input),
                    goodTarget, CONTRACT.projection(), sourceDefinition);
            assertMismatch(next(), BindingSide.SOURCE);
            var method = SourceRules.class.getMethod("amount", int.class);
            var annotation = method.getAnnotation(ShadowStep.class);
            shadow.compareRemote("order", 1000, (input, trace) -> Shadow.recordStep(annotation, () -> input),
                    goodTarget, CONTRACT.projection(), sourceDefinition);
            assertMismatch(next(), BindingSide.SOURCE);
            shadow.compareRemote("order", 1000, (input, trace) ->
                            new Shadow.StepRecorder().record(annotation, SourceRules.class, method, () -> input),
                    goodTarget, CONTRACT.projection(), sourceDefinition);
            assertMismatch(next(), BindingSide.SOURCE);
            assertThat(comparisons).hasValue(2);

            shadow.compareRemote("order", 1000, (input, trace) -> input, goodTarget,
                    CONTRACT.projection(), sourceDefinition);
            assertThat(next().status()).isEqualTo(Status.REQUIRED_STEPS_MISSING);
            shadow.compareRemote("order", 1000, (input, trace) -> {
                source.amount(input);
                return source.amount(input);
            }, goodTarget, CONTRACT.projection(), sourceDefinition);
            assertThat(next().steps()).singleElement().satisfies(step -> {
                assertThat(step.structure()).isEqualTo(Report.Structure.DUPLICATE);
                assertThat(step.value()).isEqualTo(Report.Verdict.EXCLUDED);
            });
            shadow.compareRemote("order", 1000, goodSource, (id, input) ->
                            reply(shadow, input + 1, (price, trace) -> target.promotion(price.longValue()), targetDefinition),
                    CONTRACT.projection(), sourceDefinition);
            assertThat(next().steps()).singleElement().satisfies(step ->
                    assertThat(step.value()).isEqualTo(Report.Verdict.MISMATCH));

            var expected = new IllegalStateException();
            assertThatThrownBy(() -> shadow.compareRemote("order", 1000, (input, trace) -> {
                wrongOverload.run(input, trace);
                throw expected;
            }, goodTarget, CONTRACT.projection(), sourceDefinition)).isSameAs(expected);
            assertThat(sourceCalls).hasValue(2);
            assertThat(reports).isEmpty();
        });
    }

    @Test
    void detectsAnAnnotationMovedFromTheRegisteredMethod() {
        var moved = parse(YAML.replace("method: amount", "method: unannotated"));
        runner.withPropertyValues("shadow.enabled=true").run(context -> {
            var shadow = context.getBean(Shadow.class);
            var recorder = context.getBean(ShadowStepAdvisor.class).recorder();
            var source = context.getBean("sourceRules", Rules.class);
            var target = context.getBean(TargetRules.class);
            shadow.compareRemote("order", 1000, (input, trace) -> source.amount(input),
                    (id, input) -> reply(shadow, input, (price, trace) -> target.promotion(price.longValue()),
                            definition(moved, RemoteProperties.Role.TARGET, recorder)),
                    CONTRACT.projection(), definition(moved, RemoteProperties.Role.SOURCE, recorder));
            assertMismatch(next(), BindingSide.SOURCE);
        });
    }

    @Test
    void disabledComparisonPreservesReturnAndSkipsBindingAndExchange() {
        runner.withPropertyValues("shadow.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(ShadowStepAdvisor.class);
            var shadow = context.getBean(Shadow.class);
            var source = context.getBean("sourceRules", Rules.class);
            assertThat(AopUtils.isAopProxy(source)).isFalse();
            Object original = new Object();
            AtomicInteger sourceCalls = new AtomicInteger();
            Object returned = shadow.compareRemote("order", original, (input, trace) -> {
                sourceCalls.incrementAndGet();
                trace.step("discount", "manual", () -> 1000);
                return input;
            }, (id, input) -> { throw new AssertionError("Disabled comparison started TARGET"); }, CONTRACT.projection(),
                    definition(parse(YAML), RemoteProperties.Role.SOURCE, new Shadow.StepRecorder()));
            assertThat(returned).isSameAs(original);
            assertThat(sourceCalls).hasValue(1);
            assertThat(reports).isEmpty();
        });
    }

    @Test
    void rejectsMissingDuplicateAndUnresolvableRegistrations() {
        assertThatIllegalArgumentException().isThrownBy(() -> parse(YAML.replace("id: discount, class:", "id: other, class:")))
                .withMessageContaining("unknown or duplicate method binding ID");
        assertThatIllegalArgumentException().isThrownBy(() -> parse(YAML.substring(0, YAML.indexOf("  TARGET:"))
                + "  TARGET: []\n"))
                .withMessageContaining("missing method binding");
        String last = YAML.lines().reduce((first, second) -> second).orElseThrow();
        assertThatIllegalArgumentException().isThrownBy(() -> parse(YAML + last + "\n"))
                .withMessageContaining("duplicate method binding ID");
        assertThatIllegalArgumentException().isThrownBy(() -> definition(
                parse(YAML.replace("parameters: [int]", "parameters: [double]")),
                RemoteProperties.Role.SOURCE, new Shadow.StepRecorder())).withMessageContaining("unresolvable");
        assertThat(parse(YAML.replace("parameters: [int]", "parameters: [long]")).identity())
                .isNotEqualTo(parse(YAML).identity());
    }

    @Test
    void bindingFailureWirePayloadContainsOnlyRegisteredIdsAndRejectsInvalidData() throws Exception {
        var header = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
        RemoteTrace invalid = new RemoteTrace(null, Map.of(), Set.of("discount"));
        byte[] body = RemoteWire.response(header, invalid, 1024, true);
        assertThat(RemoteWire.readResponse(body, header, CONTRACT, 10, true)).isEqualTo(invalid);
        assertThat(new String(body, StandardCharsets.US_ASCII)).doesNotContain(SourceRules.class.getName(), "amount");
        var unknown = RemoteWire.response(header, new RemoteTrace(null, Map.of(), Set.of("unregistered")), 1024, true);
        assertThatThrownBy(() -> RemoteWire.readResponse(unknown, header, CONTRACT, 10, true))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> RemoteWire.readResponse(body, header, CONTRACT, 10, false))
                .isInstanceOf(IllegalArgumentException.class);

        var named = new RemoteTrace(null, Map.of(), Map.of("discount",
                Set.of(BindingReason.METHOD, BindingReason.BEAN_IDENTITY_UNAVAILABLE, BindingReason.BEAN_INSTANCE)));
        byte[] namedBody = RemoteWire.response(header, named, 1024, true, true);
        assertThat(RemoteWire.readResponse(namedBody, header, CONTRACT, 10, true, true)).isEqualTo(named);
        assertThat(new String(namedBody, StandardCharsets.US_ASCII)).doesNotContain("sourceRules", "BEAN_INSTANCE");
        namedBody[namedBody.length - 1] = 8;
        assertThatThrownBy(() -> RemoteWire.readResponse(namedBody, header, CONTRACT, 10, true, true))
                .isInstanceOf(IOException.class);
    }

    private static RemoteTrace.Reply reply(Shadow shadow, int amount,
                                           Shadow.Operation<Integer, Integer, RuntimeException> target,
                                           RemoteTrace.Definition definition) {
        return new RemoteTrace.Reply(shadow.captureRemote(amount, target, CONTRACT.projection(), definition), null, null);
    }

    private static ShadowContract parse(String yaml) {
        return ShadowContract.parse(yaml.getBytes(StandardCharsets.UTF_8));
    }

    private static RemoteTrace.Definition definition(ShadowContract contract, RemoteProperties.Role role,
                                                      Shadow.StepRecorder recorder) {
        return contract.definition(role, ShadowMethodBindingTest.class.getClassLoader(), recorder);
    }

    private Report next() throws InterruptedException {
        Report report = reports.poll(5, TimeUnit.SECONDS);
        assertThat(report).isNotNull();
        return report;
    }

    private static void assertMismatch(Report report, BindingSide side) {
        assertThat(report.status()).isEqualTo(Status.STEP_BINDING_MISMATCH);
        assertThat(report.stepBindingMismatches()).containsExactly(new StepBindingMismatch("discount", side, Mode.BOTH));
        assertThat(report.steps()).isEmpty();
        assertThat(report.requiredStepGaps()).isEmpty();
        assertThat(report.finalCheck()).isNull();
        assertThat(report.valueCounts()).isEqualTo(new Report.Counts(0, 1));
        assertThat(report.timeCounts()).isEqualTo(new Report.Counts(0, 1));
    }

    public interface Rules {
        int amount(int price);

        int amount(long price);
    }

    public static class SourceRules implements Rules {
        @Override
        public boolean equals(Object other) {
            return other != null && other.getClass() == getClass();
        }

        @Override
        public int hashCode() {
            return getClass().hashCode();
        }

        @Override
        @ShadowStep(name = "discount")
        public int amount(int price) {
            return price;
        }

        @Override
        @ShadowStep(name = "discount")
        public int amount(long price) {
            return Math.toIntExact(price);
        }

        public int unannotated(int price) {
            return price;
        }
    }

    public static class OtherSourceRules extends SourceRules {
    }

    public static class TargetRules {
        @ShadowStep(name = "discount")
        public int promotion(long price) {
            return Math.toIntExact(price);
        }

        @ShadowStep(name = "discount")
        public int copied(int price) {
            return price;
        }
    }
}
