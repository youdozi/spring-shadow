package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.LockSupport;

import local.shadow.ComparisonRules;
import local.shadow.ComparisonWindows;
import local.shadow.CutoverReadiness;
import local.shadow.HtmlValidationReport;
import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.QualityGate;
import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.json.BasicJsonParser;

/** Pins report field names, value types and decision values. Human-readable sentences are not part of the contract. */
class JsonContractTest {
    /** Objects keyed by a closed set of names stay expanded. These are keyed by user data or timing buckets. */
    private static final Set<String> OPEN_OBJECTS = Set.of("distributed_readiness.instances", "baseline", "candidate",
            "operations", "diagnostics");

    @TempDir
    Path directory;

    record Quote(long total, String requestId) {
    }

    @Test
    void validationReportFieldsMatchTheContract() throws Exception {
        var policy = new Policy(Mode.BOTH, Duration.ZERO, 0);
        var report = new HtmlValidationReport("contract", "one", "two", "LOCAL",
                new HtmlValidationReport.Criteria(1, 100, 0, 0), 10, Mode.BOTH, Map.of("discount", Mode.BOTH),
                new QualityGate.Criteria(1, 100, 0, 1_000_000, 0),
                new CutoverReadiness.Criteria(1, 100, 100, 0, 1_000_000));
        var rules = new ComparisonRules(List.of(ComparisonRules.Rule.ignore("requestId")));
        var comparator = new RecordValueComparator(new DifferenceProperties(null, null), rules);
        try (var shadow = new Shadow(new ShadowSettings(true, 1, Duration.ofSeconds(5), 1, 8, 8, policy,
                Map.of("discount", policy)), comparator, report)) {
            shadow.compare("quote", 1, (input, trace) -> quote(trace, 1), (input, trace) -> quote(trace, 1));
            shadow.compare("quote", 1, (input, trace) -> quote(trace, 1), (input, trace) -> quote(trace, 2));
            org.awaitility.Awaitility.await().until(() -> shadow.reportDeliveryCount() == 2
                    && shadow.outstandingReportCount() == 0);
            report.writeJson(directory.resolve("report.json"), shadow);
        }
        String json = Files.readString(directory.resolve("report.json"));
        Contract.verify("json-report.txt", fields(json));
        var summary = new BasicJsonParser().parseMap(json);
        for (String kind : List.of("hold", "insufficient")) {
            assertThat((List<?>) summary.get(kind + "_reason_codes")).hasSameSizeAs((List<?>) summary.get(kind + "_reasons"))
                    .allSatisfy(code -> assertThat((String) code).matches("[a-z][a-z0-9_]+"));
        }
        assertThat((List<?>) summary.get("hold_reason_codes")).asList().contains("value_match_below_minimum");
    }

    private static Quote quote(local.shadow.Trace trace, long total) throws Exception {
        trace.step("discount", "one", () -> total);
        return new Quote(total, "request-" + total);
    }

    @Test
    void distributedReadinessFieldsMatchTheContract() throws Exception {
        var clock = new Clock() {
            private long now = 10_000;

            @Override public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override public Instant instant() {
                return Instant.ofEpochMilli(now);
            }
        };
        var properties = new ReadinessWindowProperties("contract", "one", Set.of("one"), Set.of("quote"),
                ReadinessWindowProperties.Backend.MEMORY, null, Duration.ofSeconds(5), Duration.ZERO,
                Duration.ofSeconds(1), 5, 1, 100, 100, 0, 1_000_000);
        var recorder = new ComparisonWindows(properties.window(), properties.settlement(), clock, properties.operations());
        var policy = new Policy(Mode.BOTH, Duration.ZERO, 0);
        try (var shadow = new Shadow(new ShadowSettings(true, 1, Duration.ofSeconds(5), 1, 8, 8, policy, Map.of()),
                local.shadow.ValueComparator.DEEP_EQUALS, (ReportCollector) report -> { });
             var windows = new ReadinessWindows(properties, recorder, new ReadinessWindowStore.Memory(), clock, false)) {
            shadow.trackComparisonWindows(recorder);
            shadow.compare("quote", JsonContractTest::measurable, JsonContractTest::measurable);
            org.awaitility.Awaitility.await().until(() -> shadow.reportDeliveryCount() == 1
                    && shadow.outstandingReportCount() == 0);
            clock.now = 15_000;
            windows.refresh();
            Contract.verify("json-distributed.txt", fields(windows.latestJson()));
        }
    }

    /** Takes long enough for a clock with coarse resolution to report a positive duration. */
    private static int measurable() {
        LockSupport.parkNanos(100_000);
        return 1;
    }

    @Test
    void decisionAndCountNamesMatchTheContract() throws Exception {
        var values = new TreeSet<String>();
        for (Class<?> type : List.of(HtmlValidationReport.Decision.class, QualityGate.Decision.class,
                CutoverReadiness.Decision.class, Report.Status.class, Shadow.SamplingDecision.class,
                ComparisonWindows.Count.class, Mode.class)) {
            values.add(type.getName() + " " + Arrays.stream(type.getEnumConstants()).map(Object::toString).sorted().toList());
        }
        Contract.verify("json-values.txt", values);
    }

    private static Collection<String> fields(String json) {
        var lines = new TreeSet<String>();
        describe("", new BasicJsonParser().parseMap(json), lines);
        assertThat(lines).isNotEmpty();
        return lines;
    }

    private static void describe(String path, Object value, Collection<String> lines) {
        if (value instanceof Map<?, ?> map) {
            boolean open = OPEN_OBJECTS.contains(path) || OPEN_OBJECTS.contains(path.substring(path.lastIndexOf('.') + 1));
            map.forEach((key, item) -> describe((path.isEmpty() ? "" : path + ".") + (open ? "*" : key), item, lines));
        } else if (value instanceof List<?> list) {
            lines.add(path + "[]");
            list.forEach(item -> describe(path + "[]", item, lines));
        } else {
            lines.add(path + " " + (value == null || "null".equals(value) ? "null" : value instanceof Number ? "number"
                    : List.of("true", "false").contains(value.toString()) ? "boolean" : "string"));
        }
    }
}
