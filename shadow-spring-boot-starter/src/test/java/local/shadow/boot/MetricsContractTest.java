package local.shadow.boot;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.CandidateExecution.Boundary;
import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.RemoteTrace;
import local.shadow.Report;
import local.shadow.Report.BindingReason;
import local.shadow.Report.BindingSide;
import local.shadow.Report.Check;
import local.shadow.Report.Key;
import local.shadow.Report.MissingSide;
import local.shadow.Report.RequiredStepGap;
import local.shadow.Report.Status;
import local.shadow.Report.StepBindingMismatch;
import local.shadow.Report.Structure;
import local.shadow.Report.Timing;
import local.shadow.Report.Verdict;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;

/** Pins meter names, types, units and tag keys, with the values of closed tags. */
class MetricsContractTest {
    private static final Set<String> OPEN_TAGS = Set.of("operation", "scope", "shadow_instance");
    private static final String TOKEN = "synthetic-contract-token-0123456789abcdef";
    private static final RemoteContract CONTRACT = new RemoteContract("quote", 1, Set.of("amount"), Set.of());

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, ShadowMetricsAutoConfiguration.class,
                    RemoteAutoConfiguration.class, ReadinessWindowAutoConfiguration.class))
            .withBean(SimpleMeterRegistry.class)
            .withPropertyValues("shadow.enabled=true", "shadow.metrics.execution-histogram=true",
                    "shadow.circuit-breaker.enabled=true");

    @Test
    void localMetersMatchTheContract() {
        runner.withPropertyValues("shadow.circuit-breaker.local-operations=quote", "shadow.readiness-windows.enabled=true",
                "shadow.readiness-windows.deployment=synthetic", "shadow.readiness-windows.instance=one",
                "shadow.readiness-windows.expected-instances=one", "shadow.readiness-windows.operations=quote")
                .run(context -> {
                    collectEveryReportKind(context);
                    // Spring Boot binds these beans when its own metrics support is present.
                    context.getBeansOfType(MeterBinder.class).values()
                            .forEach(binder -> binder.bindTo(context.getBean(SimpleMeterRegistry.class)));
                    Contract.verify("metrics-local.txt", meters(context));
                });
    }

    @Test
    void remoteSourceMetersMatchTheContract() {
        remote("SOURCE").withPropertyValues("shadow.target.port=9").run(context -> {
            context.getBean(RemoteSource.class).register(CONTRACT, (Long input) -> Map.of("amount", input),
                    (input, trace) -> input);
            collectEveryReportKind(context);
            Contract.verify("metrics-source.txt", meters(context));
        });
    }

    @Test
    void remoteTargetMetersMatchTheContract() {
        remote("TARGET").withBean(RemoteTargetOperation.class, () -> new RemoteTargetOperation<>(CONTRACT,
                fields -> fields.get("amount"), (input, trace) -> input)).run(context -> {
                    var metrics = context.getBean(ShadowAutoConfiguration.ShadowMetrics.class);
                    var policy = new Policy(Mode.BOTH, java.time.Duration.ZERO, 0);
                    metrics.capture(new RemoteTrace(new RemoteTrace.Sample(policy, 1, 1L, 1L, true), Map.of()));
                    metrics.externalReplayCapture();
                    metrics.candidateBlocked(Boundary.DATABASE);
                    Contract.verify("metrics-target.txt", meters(context));
                });
    }

    private ApplicationContextRunner remote(String role) {
        return runner.withPropertyValues("shadow.mode=REMOTE", "shadow.role=" + role, "shadow.target.token=" + TOKEN);
    }

    private static void collectEveryReportKind(ApplicationContext context) {
        var metrics = context.getBean(ShadowAutoConfiguration.ShadowMetrics.class);
        var check = new Check(null, Structure.MATCHED, 1, 1, Verdict.MATCH, Verdict.WITHIN_TOLERANCE, new Timing(1, 1));
        metrics.collect(new Report("quote", Status.COMPARED, 1L, true, check, List.of(), null, 1L,
                List.of(new RequiredStepGap("step", MissingSide.BOTH, Mode.BOTH)),
                List.of(new StepBindingMismatch("step", BindingSide.BOTH, Mode.BOTH, Set.of(BindingReason.METHOD),
                        Set.of(BindingReason.METHOD))), true));
    }

    private static Collection<String> meters(ApplicationContext context) {
        return context.getBean(SimpleMeterRegistry.class).getMeters().stream().map(meter -> meter.getId())
                .filter(id -> !id.getName().endsWith(".percentile") && !id.getName().endsWith(".histogram"))
                .map(id -> id.getName() + " " + id.getType() + " " + id.getBaseUnit() + " " + id.getTags().stream()
                        .map(MetricsContractTest::describe).collect(Collectors.joining(",", "[", "]")))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static String describe(Tag tag) {
        return tag.getKey() + "=" + (OPEN_TAGS.contains(tag.getKey()) ? "*" : tag.getValue());
    }
}
