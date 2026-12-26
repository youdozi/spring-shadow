package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.CandidateExecution.Boundary;
import local.shadow.CutoverReadiness;
import local.shadow.HtmlValidationReport;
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
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowSettings;
import local.shadow.ValueComparator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;

/**
 * Pins meter names, types, units and tag keys, with the values of closed tags. A new meter also fails until the listing
 * includes it. Adding one is compatible, but the listing makes it a deliberate promise.
 */
class MetricsContractTest {
    private static final Set<String> OPEN_TAGS = Set.of("operation", "scope", "shadow_instance");
    private static final String TOKEN = "synthetic-contract-token-0123456789abcdef";
    private static final RemoteContract CONTRACT = new RemoteContract("quote", 1, Set.of("amount"), Set.of());

    private static final String SNAPSHOT = "shadow_validation_snapshot_";
    private static final Pattern SAMPLE = Pattern.compile("(\\w+)\\{(.*)} (\\S+)");
    private static final Pattern LABEL = Pattern.compile("(\\w+)=\"([^\"]*)\"(?:,|$)");
    private static final Pattern TYPE = Pattern.compile("# TYPE (\\w+) (\\w+)");
    private static final Timing TWO_TO_ONE_MILLIS = new Timing(2_000_000, 1_000_000);

    @TempDir
    Path directory;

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
                    var policy = new Policy(Mode.BOTH, Duration.ZERO, 0);
                    metrics.capture(new RemoteTrace(new RemoteTrace.Sample(policy, 1, 1L, 1L, true), Map.of()));
                    metrics.externalReplayCapture();
                    metrics.candidateBlocked(Boundary.DATABASE);
                    Contract.verify("metrics-target.txt", meters(context));
                });
    }

    @Test
    void prometheusSnapshotMatchesTheContract() throws Exception {
        long before = System.currentTimeMillis();
        String text = snapshot(true, List.of(compared(TWO_TO_ONE_MILLIS), everyStructure()));
        long after = System.currentTimeMillis();
        Contract.verify("metrics-snapshot.txt", describeSnapshot(text));

        // The unit is part of the name, so the values must follow it.
        var values = samples(text);
        for (String statistic : List.of("mean", "p50", "p95", "p99", "max")) {
            assertThat(values).contains(
                    entry("execution_milliseconds[scope=final,side=as-is,statistic=" + statistic + "]", 2.0),
                    entry("execution_milliseconds[scope=final,side=to-be,statistic=" + statistic + "]", 1.0),
                    entry("improvement_percent[scope=final,statistic=" + statistic + "]", 50.0));
        }
        for (String bound : List.of("lower", "upper")) {
            assertThat(values).contains(
                    entry("quantile_bound_milliseconds[bound=" + bound + ",scope=final,side=as-is,statistic=p95]", 2.0),
                    entry("improvement_bound_percent[bound=" + bound + ",scope=final,statistic=p95]", 50.0));
        }
        assertThat(values).contains(entry("axis_count[axis=value,kind=comparable,scope=final]", 2.0),
                entry("axis_percent[axis=value,scope=final]", 50.0), entry("axis_enabled[axis=time,scope=final]", 1.0),
                entry("quantiles_approximate[scope=final]", 0.0), entry("structure[kind=MATCHED,scope=final]", 2.0),
                entry("flow[kind=COMPARED]", 2.0), entry("outcomes[status=COMPARED]", 2.0),
                entry("sampling[decision=SELECTED]", 2.0), entry("decision[state=HOLD]", 1.0),
                entry("decision[state=PASS]", 0.0), entry("readiness[state=NOT_READY]", 1.0),
                entry("readiness[state=READY]", 0.0), entry("readiness_evidence[kind=opportunities]", 2.0),
                entry("readiness_evidence[kind=valid_comparisons]", 1.0), entry("readiness_evidence[kind=timing_pairs]", 1.0),
                entry("readiness_evidence[kind=coverage_percent]", 50.0), entry("readiness_evidence[kind=match_percent]", 100.0),
                entry("readiness_evidence[kind=error_percent]", 0.0),
                entry("readiness_evidence[kind=baseline_p95_ns]", 2_000_000.0),
                entry("readiness_evidence[kind=candidate_p95_ns]", 1_000_000.0));
        assertThat(values.get("period_seconds[boundary=start]")).isBetween(before / 1000.0, after / 1000.0);
        assertThat(values.get("period_seconds[boundary=end]")).isBetween(before / 1000.0, after / 1000.0);
    }

    @Test
    void prometheusSnapshotOmitsOnlyWhatItCannotCalculate() throws Exception {
        assertThat(new HtmlReportObserver(report(true)).prometheusSnapshot()).isEmpty();

        var always = Set.of("period_seconds", "decision", "flow", "outcomes", "sampling", "axis_enabled", "axis_count");
        assertThat(names(snapshot(false, List.of()))).isEqualTo(always);

        String withoutSamples = snapshot(true, List.of());
        assertThat(names(withoutSamples)).containsAll(always).hasSize(always.size() + 2)
                .contains("readiness", "readiness_evidence");
        assertThat(samples(withoutSamples).keySet().stream().filter(name -> name.startsWith("readiness_evidence")))
                .containsExactlyInAnyOrder("readiness_evidence[kind=opportunities]",
                        "readiness_evidence[kind=valid_comparisons]", "readiness_evidence[kind=timing_pairs]");

        var all = names(snapshot(true, List.of(compared(TWO_TO_ONE_MILLIS))));
        assertThat(all).hasSize(16);
        var readiness = Set.of("readiness", "readiness_evidence");
        assertThat(names(snapshot(false, List.of(compared(TWO_TO_ONE_MILLIS))))).isEqualTo(without(all, readiness));
        // An improvement over zero has no value.
        assertThat(names(snapshot(true, List.of(compared(new Timing(0, 1))))))
                .isEqualTo(without(all, Set.of("improvement_percent", "improvement_bound_percent")));
    }

    private static HtmlValidationReport report(boolean readiness) {
        return new HtmlValidationReport("contract", "one", "two", "LOCAL", new HtmlValidationReport.Criteria(1, 100, 0, 0),
                10, Mode.BOTH, Map.of("step", Mode.BOTH), null,
                readiness ? new CutoverReadiness.Criteria(1, 100, 100, 0, 0) : null);
    }

    /** Runs one real comparison per report, so the counts agree, and collects the fixed report in its place. */
    private String snapshot(boolean readiness, List<Report> reports) throws IOException {
        var observer = new HtmlReportObserver(report(readiness));
        var remaining = new java.util.concurrent.ConcurrentLinkedQueue<>(reports);
        try (var shadow = new Shadow(new ShadowSettings(true, 1, Duration.ofSeconds(5), 1, 8, 8,
                new Policy(Mode.BOTH, Duration.ZERO, 0), Map.of()), ValueComparator.DEEP_EQUALS,
                (ReportCollector) ignored -> observer.collect(remaining.remove(), List.of(), List.of()))) {
            reports.forEach(ignored -> shadow.compare("quote", () -> 1, () -> 1));
            org.awaitility.Awaitility.await().until(() -> shadow.reportDeliveryCount() == reports.size()
                    && shadow.outstandingReportCount() == 0);
            observer.write(directory.resolve("report.html"), shadow);
        }
        return observer.prometheusSnapshot();
    }

    private static Report compared(Timing timing) {
        var check = new Check(null, Structure.MATCHED, 1, 1, Verdict.MATCH, Verdict.WITHIN_TOLERANCE, timing);
        return new Report("quote", Status.COMPARED, 1L, true, check, List.of());
    }

    private static Report everyStructure() {
        var end = new Check(null, Structure.MATCHED, 1, 1, Verdict.MISMATCH, Verdict.WITHIN_TOLERANCE, TWO_TO_ONE_MILLIS);
        var steps = Arrays.stream(Structure.values()).map(structure -> structure == Structure.MATCHED
                ? new Check(new Key("step", "one"), structure, 1, 1, Verdict.MATCH, Verdict.WITHIN_TOLERANCE, TWO_TO_ONE_MILLIS)
                : new Check(new Key("step", "one"), structure, 1, 0, Verdict.EXCLUDED, Verdict.EXCLUDED, null)).toList();
        return new Report("quote", Status.COMPARED, 1L, true, end, steps, null, null,
                Arrays.stream(MissingSide.values()).map(side -> new RequiredStepGap("step", side, Mode.BOTH)).toList(),
                Arrays.stream(BindingSide.values()).map(side -> new StepBindingMismatch("step", side, Mode.BOTH,
                        Set.of(BindingReason.values()), Set.of(BindingReason.values()))).toList());
    }

    /** One line per name, declared type and tags. Other comments and lines fail. */
    private static Collection<String> describeSnapshot(String text) {
        var types = new HashMap<String, String>();
        var lines = new TreeSet<String>();
        for (String line : text.lines().toList()) {
            var type = TYPE.matcher(line);
            if (type.matches()) {
                types.put(type.group(1), type.group(2));
                continue;
            }
            var sample = SAMPLE.matcher(line);
            assertThat(sample.matches()).as(line).isTrue();
            lines.add(sample.group(1) + " " + types.getOrDefault(sample.group(1), "untyped") + " "
                    + labels(sample.group(2)).map(MetricsContractTest::describe).collect(Collectors.joining(",", "[", "]")));
        }
        return lines;
    }

    private static Stream<Tag> labels(String text) {
        assertThat(LABEL.matcher(text).replaceAll("")).as(text).isEmpty();
        return LABEL.matcher(text).results().map(label -> Tag.of(label.group(1), label.group(2))).sorted();
    }

    private static Map<String, Double> samples(String text) {
        var values = new TreeMap<String, Double>();
        for (String line : text.lines().toList()) {
            var sample = SAMPLE.matcher(line);
            if (sample.matches()) {
                String name = sample.group(1).substring(SNAPSHOT.length()) + labels(sample.group(2))
                        .map(tag -> tag.getKey() + "=" + tag.getValue()).collect(Collectors.joining(",", "[", "]"));
                assertThat(values.put(name, Double.valueOf(sample.group(3)))).as("Duplicate " + name).isNull();
            }
        }
        return values;
    }

    private static Set<String> names(String text) {
        return samples(text).keySet().stream().map(name -> name.substring(0, name.indexOf('['))).collect(Collectors.toSet());
    }

    private static Set<String> without(Set<String> names, Set<String> removed) {
        return names.stream().filter(name -> !removed.contains(name)).collect(Collectors.toSet());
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
