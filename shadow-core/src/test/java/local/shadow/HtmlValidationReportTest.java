package local.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import local.shadow.HtmlValidationReport.Criteria;
import local.shadow.HtmlValidationReport.Decision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HtmlValidationReportTest {
    @TempDir Path output;
    private final AtomicLong clock = new AtomicLong();

    @Test
    void minimumSampleMatchAndRegressionBoundariesAreInclusive() throws Exception {
        var report = report(new Criteria(2, 50, 50, -20), 2, Mode.BOTH, Map.of());
        try (var shadow = shadow(report, Mode.BOTH, Map.of())) {
            assertEquals(Decision.INSUFFICIENT, write(report, shadow));
            compare(shadow, 100_000, 80_000, true);
            assertEquals(Decision.INSUFFICIENT, write(report, shadow));
            compare(shadow, 100_000, 120_000, false);
            assertEquals(Decision.PASS, write(report, shadow));
            String html = Files.readString(output.resolve("report.html"));
            assertTrue(html.contains("값 일치율 50.000% · 시간 퇴행률 50.000%"));
            assertTrue(html.contains("<th scope=\"row\">p95</th><td>0.100000</td><td>0.120000</td><td>-20.000%"));
            assertTrue(report.prometheusSnapshot().contains("scope=\"final\",statistic=\"p95\",side=\"to-be\"} 0.12"));
            assertTrue(report.prometheusSnapshot().contains("scope=\"final\",axis=\"value\"} 50.0"));
            assertTrue(html.contains("&lt;script&gt;&amp;"));
            assertFalse(html.contains("<script>"));
            assertFalse(html.contains("request-secret"));
        }
    }

    @Test
    void reportsAggregateFieldsWithoutPublishingPreviewValues() throws Exception {
        var report = report(new Criteria(1, 100, 0, 0), 2, Mode.BOTH, Map.of());
        var end = new Report.Check(null, Report.Structure.MATCHED, 1, 1, Report.Verdict.MISMATCH,
                Report.Verdict.WITHIN_TOLERANCE, new Report.Timing(100, 80));
        var mismatch = new Report("private-operation", Report.Status.COMPARED, 0L, true, end, List.of());
        report.collect(mismatch, List.of(new Report.FieldChange("totals.shipping", "private-before", "private-after")));
        report.collect(mismatch);
        report.collect(mismatch, List.of(new Report.FieldChange("<invalid>", null, null)));
        try (var shadow = shadow(report, Mode.BOTH, Map.of())) {
            var json = output.resolve("report.json");
            assertEquals(Decision.HOLD, report.writeJson(json, shadow));
            var text = Files.readString(json);
            assertTrue(text.contains("\"totals.shipping\""));
            assertTrue(text.contains("\"final_mismatches_without_fields\":1"));
            assertTrue(text.contains("\"omitted_field_occurrences\":1"));
            assertTrue(text.contains("\"baseline_p95_ns\":100"));
            assertTrue(text.contains("\"candidate_p95_ns\":80"));
            assertTrue(text.contains("\"mismatch_percent\":100.0"));
            assertFalse(text.contains("private-") || text.contains("<invalid>"));
            write(report, shadow);
            assertTrue(Files.readString(output.resolve("report.html")).contains("totals.shipping"));
        }
    }

    @Test
    void recordsOnlyAppliedRuleIdentitiesInBothReports() throws Exception {
        var collector = report(new Criteria(1, 100, 0, 0), 2, Mode.VALUE, Map.of());
        var rule = new ComparisonRules(List.of(ComparisonRules.Rule.ignore("accessToken")));
        var settings = new ShadowSettings(true, 1, Duration.ofSeconds(10), 1, 1, 8,
                new Policy(Mode.VALUE, Duration.ZERO, 0), Map.of());
        record Result(String accessToken) {}
        try (var engine = new Shadow(settings, rule, collector)) {
            var original = new Result("synthetic-private-baseline");
            assertEquals(original, engine.compare("rule", () -> original, () -> new Result("synthetic-private-candidate")));
            awaitIdle(engine);
            Path json = output.resolve("rule.json");
            Path html = output.resolve("rule.html");
            collector.writeJson(json, engine);
            collector.write(html, engine);
            for (Path file : List.of(json, html)) {
                String content = Files.readString(file);
                assertTrue(content.contains("accessToken"));
                assertTrue(content.contains("IGNORE"));
                assertFalse(content.contains("synthetic-private"));
            }
        }
    }

    @Test
    void improvementBoundaryAndZeroBaseline() throws Exception {
        var end = report(new Criteria(1, 100, 0, 20), 2, Mode.BOTH, Map.of());
        try (var shadow = shadow(end, Mode.BOTH, Map.of())) {
            compare(shadow, 100_000, 80_000, true);
            assertEquals(Decision.PASS, write(end, shadow));
            compare(shadow, 100_000, 80_001, true);
            assertEquals(Decision.HOLD, write(end, shadow));
        }
        var zero = report(new Criteria(1, 100, 0, 0), 1, Mode.BOTH, Map.of());
        try (var shadow = shadow(zero, Mode.BOTH, Map.of())) {
            compare(shadow, 0, 0, true);
            assertEquals(Decision.HOLD, write(zero, shadow));
            assertTrue(Files.readString(output.resolve("report.html")).contains("AS-IS p95가 0"));
        }
    }

    @Test
    void disabledAxisDoesNotGateAndCapacitySwitchKeepsStatistics() throws Exception {
        var valueOnly = report(new Criteria(1, 100, 0, 99), 1, Mode.VALUE, Map.of());
        try (var shadow = shadow(valueOnly, Mode.VALUE, Map.of())) {
            compare(shadow, 0, 999, true);
            assertEquals(Decision.PASS, write(valueOnly, shadow));
            assertTrue(Files.readString(output.resolve("report.html")).contains("시간 퇴행률 비활성"));
        }
        var capped = report(new Criteria(1, 100, 0, 0), 1, Mode.BOTH, Map.of());
        try (var shadow = shadow(capped, Mode.BOTH, Map.of())) {
            compare(shadow, 100, 50, true);
            compare(shadow, 100, 50, true);
            assertEquals(Decision.PASS, write(capped, shadow));
            String html = Files.readString(output.resolve("report.html"));
            assertTrue(html.contains("근사치입니다"));
            assertTrue(html.contains("<table>"));
            assertTrue(capped.prometheusSnapshot().contains("quantiles_approximate{scope=\"final\"} 1"));
            assertFalse(html.contains("짝지은 시간 원자료 누락"));
        }
    }

    @Test
    void estimateAtThresholdCannotMaskWorseBound() throws Exception {
        var report = report(new Criteria(1, 100, 0, 0), 1, Mode.BOTH, Map.of());
        try (var shadow = shadow(report, Mode.BOTH, Map.of())) {
            compare(shadow, 1024, 1024, true);
            compare(shadow, 1038, 1038, true);
            assertEquals(Decision.HOLD, write(report, shadow));
            assertTrue(Files.readString(output.resolve("report.html")).contains("개선율 하한이 기준에 미달"));
        }
    }

    @Test
    void omittedOptionalStepDoesNotChangePassingFinalVerdict() throws Exception {
        var report = report(new Criteria(1, 100, 0, 0), 1, Mode.VALUE, Map.of("shipping", Mode.BOTH));
        try (var shadow = shadow(report, Mode.VALUE, Map.of("shipping", new Policy(Mode.BOTH, Duration.ZERO, 0)))) {
            compare(shadow, 0, 0, true);
            assertEquals(Decision.PASS, write(report, shadow));
            assertTrue(report.prometheusSnapshot().contains("scope=\"step.shipping\",axis=\"value\",kind=\"excluded\"} 0"));
            assertFalse(report.prometheusSnapshot().contains("shadow_validation_snapshot_axis_percent{scope=\"step.shipping\",axis=\"value\"}"));
            assertFalse(Files.readString(output.resolve("report.html")).contains("shipping / 값 표본"));

        }
    }

    @Test
    void countsStructuralProblemsOnceAndKeepsDisabledAxesOutOfTheDenominator() throws Exception {
        var report = report(new Criteria(1, 100, 0, 0), 4, Mode.OFF, Map.of("shipping", Mode.VALUE));
        var key = new Report.Key("shipping", "private-repeat");
        var duplicate = new Report.Check(key, Report.Structure.DUPLICATE, 2, 1,
                Report.Verdict.EXCLUDED, Report.Verdict.DISABLED, null);
        var missing = new Report.Check(key, Report.Structure.MISSING, 1, 0,
                Report.Verdict.EXCLUDED, Report.Verdict.DISABLED, null);
        var mismatch = new Report.StepBindingMismatch("shipping", Report.BindingSide.SOURCE, Mode.VALUE);
        var gap = new Report.RequiredStepGap("shipping", Report.MissingSide.TARGET, Mode.VALUE);
        var structural = new Report("private-operation", Report.Status.REQUIRED_STEPS_MISSING, null, true,
                null, List.of(duplicate, missing), null, null, List.of(gap), List.of(mismatch));
        assertEquals(new Report.Counts(0, 3), structural.valueCounts());
        assertEquals(new Report.Counts(0, 0), structural.timeCounts());
        report.collect(structural);
        try (var shadow = shadow(report, Mode.OFF, Map.of())) {
            assertEquals(Decision.HOLD, write(report, shadow));
            String rendered = report.prometheusSnapshot();
            assertTrue(rendered.contains("scope=\"step.shipping\",axis=\"value\",kind=\"excluded\"} 3"));
            assertTrue(rendered.contains("scope=\"step.shipping\",axis=\"time\",kind=\"disabled\"} 3"));
            for (String kind : List.of("DUPLICATE", "MISSING", "required_TARGET", "binding_SOURCE_METHOD")) {
                assertTrue(rendered.contains("scope=\"step.shipping\",kind=\"" + kind + "\"} 1"));
            }
            assertFalse(rendered.contains("private-"));
        }
    }

    private HtmlValidationReport report(Criteria criteria, int capacity, Mode mode, Map<String, Mode> steps) {
        return new HtmlValidationReport("<script>&", "v1", "v2", "LOCAL", criteria, capacity, mode, steps);
    }

    private Shadow shadow(ReportCollector report, Mode mode, Map<String, Policy> steps) {
        var settings = new ShadowSettings(true, 1, Duration.ofSeconds(10), 1, 1, 8,
                new Policy(mode, Duration.ZERO, 0), steps);
        return new Shadow(settings, ValueComparator.DEEP_EQUALS, report, clock::get, () -> 0);
    }

    private void compare(Shadow shadow, long baseline, long candidate, boolean match) throws Exception {
        int result = shadow.compare("request-secret", 1, (input, trace) -> {
            clock.addAndGet(baseline);
            return input;
        }, (input, trace) -> {
            clock.addAndGet(candidate);
            return match ? input : 2;
        });
        assertEquals(1, result);
        awaitIdle(shadow);
    }

    private void awaitIdle(Shadow shadow) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (shadow.outstandingReportCount() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals(0, shadow.outstandingReportCount());
    }

    private Decision write(HtmlValidationReport report, Shadow shadow) throws Exception {
        return report.write(output.resolve("report.html"), shadow);
    }
}
