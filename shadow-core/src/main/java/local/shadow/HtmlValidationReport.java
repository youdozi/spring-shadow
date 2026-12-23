package local.shadow;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

import local.shadow.Report.Check;
import local.shadow.Report.Status;
import local.shadow.Report.Timing;
import local.shadow.Report.Verdict;
import local.shadow.Shadow.SamplingDecision;
import local.shadow.TimingDistribution.Stats;

public final class HtmlValidationReport implements ReportCollector.WithRules {
    private static final int MAX_TRACKED_FIELDS = 128;
    private static final int TOP_FIELDS = 10;
    private static final int TREND_HOURS = 48;
    private static final Pattern SAFE_PATH = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*){0,3}");
    public record Criteria(int minimumSamples, double minimumMatchPercent, double maximumRegressionPercent,
                           double minimumFinalP95ImprovementPercent) {
        public Criteria {
            if (minimumSamples < 1 || !percent(minimumMatchPercent) || !percent(maximumRegressionPercent)
                    || !Double.isFinite(minimumFinalP95ImprovementPercent) || minimumFinalP95ImprovementPercent > 100) {
                throw new IllegalArgumentException("Invalid shadow.html-report criteria. Set minimum-samples=" + minimumSamples
                        + " to 1 or more, minimum-match-percent=" + minimumMatchPercent
                        + " and maximum-regression-percent=" + maximumRegressionPercent
                        + " to 0..100, and minimum-final-p95-improvement-percent=" + minimumFinalP95ImprovementPercent
                        + " to 100 or less");
            }
        }

        private static boolean percent(double value) {
            return value >= 0 && value <= 100;
        }
    }

    public enum Decision { PASS, HOLD, INSUFFICIENT }

    private final Object publicationLock = new Object();
    private final Instant started = Instant.ofEpochMilli(System.currentTimeMillis());
    private final String work;
    private final String baselineVersion;
    private final String candidateVersion;
    private final String executionMode;
    private final Criteria criteria;
    private final int capacity;
    private final Scope finalScope;
    private final QualityGate.Criteria qualityCriteria;
    private final Scope qualityScope;
    private final CutoverReadiness.Criteria readinessCriteria;
    private final Scope readinessScope;
    private long withoutReadinessValue;
    private final TreeMap<Instant, Hour> hourly = new TreeMap<>();
    private final Map<ComparisonRules.Applied, Long> appliedRules = new LinkedHashMap<>();
    private long omittedRuleOccurrences;
    private long withoutUsableValue;
    private final Map<String, Scope> steps = new LinkedHashMap<>();
    private final Map<String, Long> fieldCounts = new LinkedHashMap<>();
    private long omittedFieldOccurrences;
    private long mismatchesWithoutFields;
    private long observed;
    private long externalReplayComparisons;
    private long unconfigured;
    private volatile String prometheusSnapshot = "";

    public HtmlValidationReport(String work, String baselineVersion, String candidateVersion, String executionMode,
                                Criteria criteria, int pairedTimingCapacity, Mode finalMode, Map<String, Mode> stepModes) {
        this(work, baselineVersion, candidateVersion, executionMode, criteria, pairedTimingCapacity, finalMode,
                stepModes, null);
    }

    public HtmlValidationReport(String work, String baselineVersion, String candidateVersion, String executionMode,
                                Criteria criteria, int pairedTimingCapacity, Mode finalMode, Map<String, Mode> stepModes,
                                QualityGate.Criteria qualityCriteria) {
        this(work, baselineVersion, candidateVersion, executionMode, criteria, pairedTimingCapacity,
                finalMode, stepModes, qualityCriteria, null);
    }

    public HtmlValidationReport(String work, String baselineVersion, String candidateVersion, String executionMode,
                                Criteria criteria, int pairedTimingCapacity, Mode finalMode, Map<String, Mode> stepModes,
                                QualityGate.Criteria qualityCriteria, CutoverReadiness.Criteria readinessCriteria) {
        long scopes = stepModes.size() + 1L + (qualityCriteria == null ? 0 : 1) + (readinessCriteria == null ? 0 : 1);
        if (pairedTimingCapacity < 1 || scopes * pairedTimingCapacity > 1_000_000
                || stepModes.size() > 100) {
            throw new IllegalArgumentException("Invalid validation scope or timing capacity");
        }
        this.work = Objects.requireNonNull(work);
        this.baselineVersion = Objects.requireNonNull(baselineVersion);
        this.candidateVersion = Objects.requireNonNull(candidateVersion);
        this.executionMode = Objects.requireNonNull(executionMode);
        this.criteria = Objects.requireNonNull(criteria);
        capacity = pairedTimingCapacity;
        finalScope = new Scope("최종", "final", Objects.requireNonNull(finalMode));
        this.qualityCriteria = qualityCriteria;
        qualityScope = qualityCriteria == null ? null : new Scope("최종", "quality", Mode.BOTH);
        this.readinessCriteria = readinessCriteria;
        readinessScope = readinessCriteria == null ? null : new Scope("최종", "readiness", Mode.BOTH);
        stepModes.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> steps.put(entry.getKey(), new Scope(entry.getKey(), "step." + entry.getKey(), Objects.requireNonNull(entry.getValue()))));
    }

    @Override
    public void collect(Report report) {
        collect(report, List.of());
    }

    @Override
    public void collect(Report report, List<Report.FieldChange> differences) {
        collect(report, differences, List.of());
    }

    @Override
    public synchronized void collect(Report report, List<Report.FieldChange> differences,
                                     List<ComparisonRules.Applied> applied) {
        observed++;
        for (var rule : applied) {
            if (appliedRules.size() >= MAX_TRACKED_FIELDS && !appliedRules.containsKey(rule)) {
                omittedRuleOccurrences++;
            } else {
                appliedRules.merge(rule, 1L, Long::sum);
            }
        }
        if (report.externalReplay()) {
            externalReplayComparisons++;
        }
        Check end = report.finalCheck();
        Verdict readinessValue = CutoverReadiness.valueVerdict(report);
        Instant hourStart = Instant.now().truncatedTo(ChronoUnit.HOURS);
        Hour hour = hourly.computeIfAbsent(hourStart, ignored -> new Hour());
        hour.outcomes.merge(report.status(), 1L, Long::sum);
        if (readinessValue == Verdict.MATCH) {
            hour.matches++;
        } else if (readinessValue == Verdict.MISMATCH) {
            hour.mismatches++;
        }
        if (hourly.size() > TREND_HOURS) {
            hourly.pollFirstEntry();
        }
        if (readinessScope != null && report.status() == Status.COMPARED) {
            if (readinessValue == Verdict.EXCLUDED) {
                withoutReadinessValue++;
            } else {
                readinessScope.recordVerdicts(end, readinessValue, capacity);
            }
        }
        if (qualityScope != null && report.status() == Status.COMPARED) {
            if (end != null && (end.value() == Verdict.MATCH || end.value() == Verdict.MISMATCH)
                    && report.steps().stream().allMatch(step -> step.structure() == Report.Structure.MATCHED)) {
                qualityScope.recordVerdicts(end, capacity);
            } else {
                withoutUsableValue++;
            }
        }
        if (end != null) {
            finalScope.record(end, capacity);
            if (end.value() == Verdict.MISMATCH) {
                recordFields(differences);
            }
        }
        for (Check step : report.steps()) {
            Scope scope = steps.get(step.key().stepId());
            if (scope == null) {
                unconfigured++;
            } else {
                scope.record(step, capacity);
            }
        }
        report.forEachStructuralExclusion((step, check) -> {
            Scope scope = steps.get(step);
            if (scope == null) {
                unconfigured++;
            } else {
                scope.recordVerdicts(check, capacity);
            }
        });
        report.requiredStepGaps().forEach(gap -> diagnostic(gap.stepId(), "required_" + gap.missingSide()));
        report.stepBindingMismatches().forEach(mismatch -> {
            diagnostic(mismatch.stepId(), "binding_" + mismatch.side());
            mismatch.sourceReasons().forEach(reason -> diagnostic(mismatch.stepId(), "binding_SOURCE_" + reason));
            mismatch.targetReasons().forEach(reason -> diagnostic(mismatch.stepId(), "binding_TARGET_" + reason));
        });
    }

    private void recordFields(List<Report.FieldChange> differences) {
        if (differences.isEmpty()) {
            mismatchesWithoutFields++;
        }
        for (var difference : differences) {
            String path = difference.path();
            if (path == null || path.length() > 120 || !SAFE_PATH.matcher(path).matches()
                    || fieldCounts.size() >= MAX_TRACKED_FIELDS && !fieldCounts.containsKey(path)) {
                omittedFieldOccurrences++;
            } else {
                fieldCounts.merge(path, 1L, Long::sum);
            }
        }
    }

    private void diagnostic(String step, String reason) {
        Scope scope = steps.get(step);
        if (scope != null) {
            scope.diagnostics.merge(reason, 1L, Long::sum);
        }
    }

    private synchronized Snapshot snapshot(Shadow shadow) {
        Map<Status, Long> outcomes = new EnumMap<>(Status.class);
        for (Status status : Status.values()) {
            outcomes.put(status, shadow.outcomeCount(status));
        }
        Map<SamplingDecision, Long> sampling = new EnumMap<>(SamplingDecision.class);
        for (SamplingDecision decision : SamplingDecision.values()) {
            sampling.put(decision, shadow.samplingDecisionCount(decision));
        }
        return new Snapshot(Instant.ofEpochMilli(System.currentTimeMillis()), observed, unconfigured, outcomes, sampling, shadow.reportDeliveryCount(),
                shadow.collectorFailureCount(), shadow.sampledBaselineFailureCount(), shadow.outstandingReportCount(),
                shadow.reportDrainTimeoutCount(), externalReplayComparisons, finalScope.copy(),
                steps.values().stream().map(Scope::copy).toList(), Map.copyOf(fieldCounts), omittedFieldOccurrences,
                mismatchesWithoutFields, Map.copyOf(appliedRules), omittedRuleOccurrences,
                qualityScope == null ? null : qualityScope.copy(), withoutUsableValue,
                shadow.comparisonTargetCount(), shadow.adaptiveRateExclusionCount(), shadow.invalidSampleRateCount(),
                readinessScope == null ? null : readinessScope.copy(), withoutReadinessValue,
                hourly.entrySet().stream().map(entry -> entry.getValue().snapshot(entry.getKey())).toList());
    }

    /** Call after the comparison workload has settled, from an administrative or batch thread. */
    public Decision write(Path output, Shadow shadow) throws IOException {
        synchronized (publicationLock) {
            Assessment data = assessment(shadow);
            String html = render(data.snapshot, data.decision, data.holds, data.insufficient, data.qualityGate, data.readiness);
            String exposition = prometheus(data.snapshot, data.decision, data.readiness);
            writeAtomically(output, html);
            prometheusSnapshot = exposition;
            return data.decision;
        }
    }

    /** Writes a UTF-8 JSON snapshot after the workload has settled. Preview values are never included. */
    public Decision writeJson(Path output, Shadow shadow) throws IOException {
        synchronized (publicationLock) {
            Assessment data = assessment(shadow);
            var json = new StringBuilder();
            appendJson(json, jsonSummary(data));
            writeAtomically(output, json.append('\n').toString());
            return data.decision;
        }
    }

    private Assessment assessment(Shadow shadow) {
        Snapshot snapshot = snapshot(shadow);
        snapshot.scopes().forEach(Scope::calculateStats);
        List<Reason> holds = new ArrayList<>();
        List<Reason> insufficient = new ArrayList<>();
        Decision decision = assess(snapshot, holds, insufficient);
        return new Assessment(snapshot, decision, holds, insufficient, qualityGate(snapshot), readiness(snapshot));
    }

    private Map<String, Object> qualityGate(Snapshot snapshot) {
        Scope scope = snapshot.quality;
        if (scope == null) {
            return Map.of();
        }
        scope.calculateStats();
        long selected = snapshot.sampling.get(SamplingDecision.SELECTED);
        long adaptive = snapshot.sampling.get(SamplingDecision.ADAPTIVE_SKIP);
        long capacitySkips = snapshot.sampling.get(SamplingDecision.REPORT_CAPACITY_SKIP);
        boolean settled = snapshot.pending == 0 && snapshot.drainTimeouts == 0 && snapshot.collectorFailures == 0
                && snapshot.observed == snapshot.delivered && snapshot.observed == snapshot.emitted()
                && snapshot.emitted() + snapshot.baselineFailures == selected
                && snapshot.compared() == scope.values() + snapshot.withoutUsableValue;
        var counts = new QualityGate.Counts(selected + adaptive + capacitySkips,
                snapshot.sampling.get(SamplingDecision.FIXED_SKIP), adaptive, capacitySkips, snapshot.blocked(),
                snapshot.baselineFailures, snapshot.failures(), snapshot.collectorFailures, snapshot.withoutUsableValue,
                scope.matches, scope.mismatches);
        return QualityGate.assess(qualityCriteria, counts,
                new QualityGate.Timings(scope.timingPairs, scope.baseline, scope.candidate), settled);
    }

    private Map<String, Object> readiness(Snapshot data) {
        Scope scope = data.readiness;
        if (scope == null) {
            return Map.of();
        }
        scope.calculateStats();
        var counts = new QualityGate.Counts(data.targets, data.sampling.get(SamplingDecision.FIXED_SKIP),
                data.sampling.get(SamplingDecision.ADAPTIVE_SKIP), data.sampling.get(SamplingDecision.REPORT_CAPACITY_SKIP),
                data.blocked(), data.baselineFailures, data.failures(), data.collectorFailures,
                data.withoutReadinessValue, scope.matches, scope.mismatches);
        var flow = new CutoverReadiness.Flow(data.sampling.get(SamplingDecision.SELECTED),
                data.rateExclusions, data.invalidRates, data.pending, data.drainTimeouts,
                data.observed, data.delivered, data.outcomes);
        return CutoverReadiness.assess(readinessCriteria, counts,
                new QualityGate.Timings(scope.timingPairs, scope.baseline, scope.candidate), flow);
    }

    private static void writeAtomically(Path output, String contents) throws IOException {
        Path destination = output.toAbsolutePath();
        Path temp = Files.createTempFile(destination.getParent(), ".shadow-", ".tmp");
        try {
            Files.writeString(temp, contents, StandardCharsets.UTF_8);
            Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** The code is stable. The text is for people and may change. */
    private record Reason(String code, String text) {
        static List<String> codes(List<Reason> reasons) {
            return reasons.stream().map(Reason::code).toList();
        }

        static List<String> texts(List<Reason> reasons) {
            return reasons.stream().map(Reason::text).toList();
        }
    }

    private record Assessment(Snapshot snapshot, Decision decision, List<Reason> holds, List<Reason> insufficient,
                              Map<String, Object> qualityGate, Map<String, Object> readiness) {
    }

    private Map<String, Object> jsonSummary(Assessment assessment) {
        Snapshot data = assessment.snapshot;
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("schema_version", 1);
        summary.put("work", work);
        summary.put("baseline_version", baselineVersion);
        summary.put("candidate_version", candidateVersion);
        summary.put("execution_mode", executionMode);
        summary.put("started", started.toString());
        summary.put("ended", data.at.toString());
        summary.put("decision", assessment.decision);
        summary.put("hold_reasons", Reason.texts(assessment.holds));
        summary.put("hold_reason_codes", Reason.codes(assessment.holds));
        summary.put("insufficient_reasons", Reason.texts(assessment.insufficient));
        summary.put("insufficient_reason_codes", Reason.codes(assessment.insufficient));
        summary.put("flow", flow(data));
        summary.put("outcomes", data.outcomes);
        summary.put("sampling", data.sampling);
        summary.put("timed_out", data.outcomes.get(Status.TIMED_OUT));
        summary.put("scopes", data.scopes().stream().map(HtmlValidationReport::jsonScope).toList());
        summary.put("top_field_differences", data.topFields().stream()
                .map(entry -> Map.of("path", entry.getKey(), "count", entry.getValue())).toList());
        summary.put("tracked_field_paths", data.fieldCounts.size());
        summary.put("omitted_field_occurrences", data.omittedFieldOccurrences);
        summary.put("final_mismatches_without_fields", data.mismatchesWithoutFields);
        if (!data.rules.isEmpty()) {
            summary.put("applied_rules", ruleEntries(data).stream().map(entry -> Map.of(
                    "path", entry.getKey().path(), "kind", entry.getKey().kind(), "reports", entry.getValue())).toList());
            summary.put("omitted_rule_occurrences", data.omittedRuleOccurrences);
        }
        if (!assessment.qualityGate.isEmpty()) {
            summary.put("quality_gate", assessment.qualityGate);
        }
        summary.put("hourly_trend", data.hourly.stream().map(HourSnapshot::json).toList());
        if (!assessment.readiness.isEmpty()) {
            summary.put("readiness", assessment.readiness);
        }
        return summary;
    }

    private static List<Map.Entry<ComparisonRules.Applied, Long>> ruleEntries(Snapshot data) {
        return data.rules.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(ComparisonRules.Applied::path)
                        .thenComparing(ComparisonRules.Applied::kind)))
                .toList();
    }

    private static Map<String, Object> jsonScope(Scope scope) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scope", scope.id);
        result.put("mode", scope.mode);
        result.put("matches", scope.matches);
        result.put("mismatches", scope.mismatches);
        result.put("mismatch_percent", scope.values() == 0 ? null : rate(scope.mismatches, scope.values()));
        result.put("excluded_values", scope.excludedValue);
        result.put("value_errors", scope.valueErrors);
        result.put("comparable_timings", scope.times());
        result.put("timing_regressions", scope.regressions);
        result.put("excluded_timings", scope.excludedTime);
        result.put("timing_errors", scope.timeErrors);
        result.put("timing_pairs", scope.timingPairs);
        result.put("timing_pairs_missing", scope.times() - scope.timingPairs);
        result.put("baseline_p95_ns", scope.baseline == null ? null : scope.baseline.p95().estimate());
        result.put("candidate_p95_ns", scope.candidate == null ? null : scope.candidate.p95().estimate());
        result.put("p95_approximate", scope.baseline != null && scope.baseline.approximate());
        result.put("diagnostics", scope.diagnostics);
        return result;
    }

    static void appendJson(StringBuilder out, Object value) {
        if (value == null || value instanceof Number || value instanceof Boolean) {
            out.append(value);
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            String separator = "";
            for (var entry : map.entrySet()) {
                out.append(separator);
                appendJsonString(out, entry.getKey().toString());
                out.append(':');
                appendJson(out, entry.getValue());
                separator = ",";
            }
            out.append('}');
        } else if (value instanceof List<?> list) {
            out.append('[');
            String separator = "";
            for (Object item : list) {
                out.append(separator);
                appendJson(out, item);
                separator = ",";
            }
            out.append(']');
        } else {
            appendJsonString(out, value.toString());
        }
    }

    private static void appendJsonString(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                default -> {
                    if (c < 0x20 || Character.isSurrogate(c)) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /** Returns the complete exposition from the last successfully written HTML report. */
    public String prometheusSnapshot() {
        return prometheusSnapshot;
    }

    private Decision assess(Snapshot snapshot, List<Reason> holds, List<Reason> insufficient) {
        if (snapshot.pending != 0 || snapshot.observed != snapshot.emitted()
                || snapshot.observed != snapshot.delivered + snapshot.collectorFailures) {
            holds.add(new Reason("collection_incomplete",
                    "수집 진행 중이거나 엔진과 리포트 건수가 일치하지 않습니다. 작업 종료 후 다시 생성하세요."));
        }
        if (snapshot.failures() != 0 || snapshot.blocked() != 0 || snapshot.collectorFailures != 0
                || snapshot.baselineFailures != 0 || snapshot.drainTimeouts != 0) {
            holds.add(new Reason("comparisons_failed",
                    "비교·전달 실패 또는 차단이 발생했습니다. 처리 현황을 확인하세요."));
        }
        if (snapshot.unconfigured != 0) {
            holds.add(new Reason("steps_not_configured",
                    "보고서에 설정되지 않은 구간 관측 " + snapshot.unconfigured + "건"));
        }
        if (snapshot.scopes().stream().noneMatch(scope -> scope.values() + scope.times() > 0)) {
            insufficient.add(new Reason("no_comparison_samples",
                    "활성 검증 축의 비교 표본이 없습니다."));
        }
        for (Scope scope : snapshot.scopes()) {
            if (scope != snapshot.end && !scope.observed()) {
                continue;
            }
            assessAxis(scope, true, holds, insufficient);
            assessAxis(scope, false, holds, insufficient);
        }
        Scope end = snapshot.end;
        if (end.mode.timeEnabled() && end.times() >= criteria.minimumSamples() && end.completeTimings()) {
            Stats left = end.baseline;
            Stats right = end.candidate;
            if (left.p95().lower() == 0) {
                holds.add(new Reason("baseline_p95_zero",
                    "최종 AS-IS p95가 0이므로 p95 개선율을 판정할 수 없습니다."));
            } else if (belowCriterion(left.p95().lower(), right.p95().upper())) {
                holds.add(new Reason("p95_improvement_below_minimum",
                    "최종 p95 개선율 하한이 기준에 미달합니다."));
            }
        }
        return !holds.isEmpty() ? Decision.HOLD : !insufficient.isEmpty() ? Decision.INSUFFICIENT : Decision.PASS;
    }

    private void assessAxis(Scope scope, boolean value, List<Reason> holds, List<Reason> insufficient) {
        boolean enabled = value ? scope.mode.valueEnabled() : scope.mode.timeEnabled();
        long comparable = value ? scope.values() : scope.times();
        long excluded = value ? scope.excludedValue : scope.excludedTime;
        long disabled = value ? scope.disabledValue : scope.disabledTime;
        String prefix = value ? "value" : "time";
        String axis = scope.label + " / " + (value ? "값" : "시간");
        if ((!enabled && comparable + excluded > 0) || (enabled && disabled > 0)) {
            holds.add(new Reason(prefix + "_mode_mismatch",
                    axis + " 관측과 보고서 설정의 활성 상태가 다릅니다."));
        }
        if (!enabled) {
            return;
        }
        if (comparable < criteria.minimumSamples()) {
            insufficient.add(new Reason(prefix + "_samples_below_minimum",
                    axis + " 표본 " + comparable + "건 (최소 " + criteria.minimumSamples() + "건)"));
        } else if (value && rate(scope.matches, comparable) < criteria.minimumMatchPercent()) {
            holds.add(new Reason("value_match_below_minimum",
                    axis + " 일치율이 기준에 미달합니다."));
        } else if (!value && rate(scope.regressions, comparable) > criteria.maximumRegressionPercent()) {
            holds.add(new Reason("time_regression_above_maximum",
                    axis + " 퇴행률이 기준을 초과합니다."));
        }
        if (excluded != 0) {
            holds.add(new Reason(prefix + "_comparisons_excluded",
                    axis + " 제외 또는 비교 오류 " + excluded + "건"));
        }
        if (!value && !scope.completeTimings()) {
            holds.add(new Reason("timing_pairs_missing",
                    axis + " 짝지은 시간 원자료 누락 " + (comparable - scope.timingPairs) + "건"));
        }
    }

    private record Snapshot(Instant at, long observed, long unconfigured, Map<Status, Long> outcomes,
                            Map<SamplingDecision, Long> sampling, long delivered, long collectorFailures,
                            long baselineFailures, long pending, long drainTimeouts, long externalReplayComparisons,
                            Scope end, List<Scope> steps, Map<String, Long> fieldCounts, long omittedFieldOccurrences,
                            long mismatchesWithoutFields, Map<ComparisonRules.Applied, Long> rules,
                            long omittedRuleOccurrences, Scope quality, long withoutUsableValue, long targets,
                            long rateExclusions, long invalidRates, Scope readiness, long withoutReadinessValue,
                            List<HourSnapshot> hourly) {
        List<Map.Entry<String, Long>> topFields() {
            return fieldCounts.entrySet().stream()
                    .sorted(Comparator.<Map.Entry<String, Long>, Long>comparing(Map.Entry::getValue).reversed()
                            .thenComparing(Map.Entry::getKey))
                    .limit(TOP_FIELDS).toList();
        }

        long emitted() { return outcomes.values().stream().mapToLong(Long::longValue).sum(); }
        long compared() { return outcomes.get(Status.COMPARED); }
        long blocked() {
            return outcomes.get(Status.SATURATED) + outcomes.get(Status.REMOTE_CIRCUIT_OPEN)
                    + outcomes.get(Status.LOCAL_CIRCUIT_OPEN) + outcomes.get(Status.CLOSED);
        }
        long failures() { return emitted() - compared() - blocked(); }
        long skipped() { return sampling.entrySet().stream().filter(entry -> entry.getKey() != SamplingDecision.SELECTED)
                .mapToLong(Map.Entry::getValue).sum(); }

        List<Scope> scopes() {
            List<Scope> all = new ArrayList<>(steps.size() + 1);
            all.add(end);
            all.addAll(steps);
            return all;
        }
    }

    private static final class Hour {
        private final Map<Status, Long> outcomes = new EnumMap<>(Status.class);
        private long matches;
        private long mismatches;

        HourSnapshot snapshot(Instant start) {
            return new HourSnapshot(start, Map.copyOf(outcomes), matches, mismatches);
        }
    }

    private record HourSnapshot(Instant start, Map<Status, Long> outcomes, long matches, long mismatches) {
        Map<String, Object> json() {
            return Map.of("started", start.toString(), "outcomes", outcomes,
                    "valid_comparisons", matches + mismatches, "matches", matches, "mismatches", mismatches);
        }
    }

    private static final class Scope {
        private final String label;
        private final String id;
        private final Mode mode;
        private TimingDistribution baselineTimes = new TimingDistribution();
        private TimingDistribution candidateTimes = new TimingDistribution();
        private long timingPairs;
        private final Map<String, Long> diagnostics = new TreeMap<>();
        private Stats baseline;
        private Stats candidate;
        private long valueErrors;
        private long timeErrors;
        private long matches;
        private long mismatches;
        private long withinTolerance;
        private long regressions;
        private long excludedValue;
        private long excludedTime;
        private long disabledValue;
        private long disabledTime;

        Scope(String label, String id, Mode mode) {
            this.label = label;
            this.id = id;
            this.mode = mode;
        }

        long values() { return matches + mismatches; }
        long times() { return withinTolerance + regressions; }
        boolean completeTimings() { return times() == timingPairs; }

        boolean observed() {
            return values() + times() + excludedValue + excludedTime + disabledValue + disabledTime > 0;
        }

        void calculateStats() {
            if (times() > 0 && completeTimings()) {
                baseline = baselineTimes.stats();
                candidate = candidateTimes.stats();
            }
        }

        void record(Check check, int capacity) {
            diagnostics.merge(check.structure().name(), 1L, Long::sum);
            recordVerdicts(check, capacity);
        }

        void recordVerdicts(Check check, int capacity) {
            recordVerdicts(check, check.value(), capacity);
        }

        void recordVerdicts(Check check, Verdict value, int capacity) {
            switch (value) {
                case MATCH -> matches++;
                case MISMATCH -> mismatches++;
                case EXCLUDED -> excludedValue++;
                case ERROR -> { excludedValue++; valueErrors++; }
                case DISABLED -> disabledValue++;
                default -> throw new IllegalArgumentException("Unexpected value verdict");
            }
            switch (check.time()) {
                case WITHIN_TOLERANCE -> withinTolerance++;
                case REGRESSION -> regressions++;
                case EXCLUDED -> excludedTime++;
                case ERROR -> { excludedTime++; timeErrors++; }
                case DISABLED -> disabledTime++;
                default -> throw new IllegalArgumentException("Unexpected timing verdict");
            }
            Timing timing = check.timing();
            if ((check.time() == Verdict.WITHIN_TOLERANCE || check.time() == Verdict.REGRESSION)
                    && timing != null && timing.baselineNanos() >= 0 && timing.candidateNanos() >= 0) {
                baselineTimes.add(timing.baselineNanos(), capacity);
                candidateTimes.add(timing.candidateNanos(), capacity);
                timingPairs++;
            }
        }

        Scope copy() {
            Scope copy = new Scope(label, id, mode);
            copy.matches = matches;
            copy.mismatches = mismatches;
            copy.withinTolerance = withinTolerance;
            copy.regressions = regressions;
            copy.excludedValue = excludedValue;
            copy.excludedTime = excludedTime;
            copy.disabledValue = disabledValue;
            copy.disabledTime = disabledTime;
            copy.valueErrors = valueErrors;
            copy.timeErrors = timeErrors;
            copy.diagnostics.putAll(diagnostics);
            copy.baselineTimes = baselineTimes.copy();
            copy.candidateTimes = candidateTimes.copy();
            copy.timingPairs = timingPairs;
            return copy;
        }
    }

    private static final String[] STAT_IDS = {"mean", "p50", "p95", "p99", "max"};

    private boolean belowCriterion(long baseline, long candidate) {
        BigDecimal observed = BigDecimal.valueOf(baseline - candidate).movePointRight(2);
        BigDecimal required = BigDecimal.valueOf(criteria.minimumFinalP95ImprovementPercent())
                .multiply(BigDecimal.valueOf(baseline));
        return observed.compareTo(required) < 0;
    }

    private static double rate(long numerator, long denominator) {
        return 100.0 * numerator / denominator;
    }

    private static double improvement(double baseline, double candidate) {
        return 100 * (baseline - candidate) / baseline;
    }

    private static String percent(double value) {
        return String.format(Locale.ROOT, "%.3f%%", value);
    }

    private static String ratio(long numerator, long denominator) {
        return denominator == 0 ? "—" : percent(rate(numerator, denominator));
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private String render(Snapshot data, Decision decision, List<Reason> holds, List<Reason> insufficient,
                          Map<String, Object> qualityGate, Map<String, Object> readiness) {
        StringBuilder html = new StringBuilder("""
                <!doctype html><html lang="ko"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
                <title>Shadow 검증 리포트</title><style>
                :root{color-scheme:light;font:16px/1.6 system-ui,sans-serif;color:#19283b;background:#edf3f8}
                *{box-sizing:border-box} body{margin:0} main{max-width:1160px;margin:auto;padding:clamp(1rem,4vw,3rem)}
                header{background:#172b46;color:#fff;border-radius:20px;padding:clamp(1rem,5vw,3rem);overflow-wrap:anywhere}
                header p{color:#d2e4f3} h1,h2,h3,p,dl{margin:0 0 .65rem} h1{font-size:clamp(1.9rem,4.5vw,3.4rem)}
                section{margin-top:1.1rem;padding:clamp(1rem,3vw,1.65rem);background:#fff;border-radius:16px;overflow-wrap:anywhere}
                dl{display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:.55rem}
                dl div{background:#f2f6fa;padding:.65rem;border-radius:8px} dt{color:#42536a;font-size:.85rem}
                dd{margin:0;font-size:1.2rem;font-weight:650;font-variant-numeric:tabular-nums}
                .PASS{color:#087052}.HOLD{color:#98391e}.INSUFFICIENT{color:#66510f}
                .scroll{overflow-x:auto} table{width:100%;border-collapse:collapse;font-variant-numeric:tabular-nums}
                th,td{padding:.55rem;text-align:right;border-bottom:1px solid #dbe4ec;white-space:nowrap}
                thead th{background:#eef4f9} th:first-child{text-align:left} .note{color:#42536a;font-size:.9rem}
                details{margin-top:.65rem} summary{cursor:pointer} ul{padding-left:1.4rem}
                </style></head><body><main><header><h1>Shadow 검증 리포트</h1>
                """);
        html.append("<p>").append(escape(work)).append(" · ").append(escape(executionMode)).append("</p><p>AS-IS ")
                .append(escape(baselineVersion)).append(" → TO-BE ").append(escape(candidateVersion))
                .append("</p><p>수집 기간 (UTC) ").append(started).append(" ~ ").append(data.at).append("</p></header>");
        html.append("<section id=\"decision\"><h2 class=\"").append(decision).append("\">")
                .append(decision == Decision.INSUFFICIENT ? "표본부족" : decision).append("</h2>");
        if (decision == Decision.PASS) {
            html.append("<p>활성 축의 표본과 판정 기준을 모두 충족했습니다.</p>");
        } else {
            html.append("<ul>");
            for (Reason reason : holds) html.append("<li>").append(escape(reason.text)).append("</li>");
            for (Reason reason : insufficient) html.append("<li>").append(escape(reason.text)).append("</li>");
            html.append("</ul>");
        }
        html.append("<p class=\"note\">활성 축별 최소 ").append(criteria.minimumSamples()).append("건 · 값 일치율 ≥ ")
                .append(percent(criteria.minimumMatchPercent())).append(" · 시간 퇴행률 ≤ ")
                .append(percent(criteria.maximumRegressionPercent())).append(" · 최종 p95 개선율 ≥ ")
                .append(percent(criteria.minimumFinalP95ImprovementPercent())).append(" (최종 시간 축 활성 시)</p></section>");
        html.append("<section id=\"flow\"><h2>처리 현황</h2><dl>");
        flow(data).forEach((key, count) -> metric(html, key.title, count));
        html.append("</dl><p class=\"note\">비교 완료·차단·비교 실패는 비교 종료 상태입니다. 리포트 전달은 종료 상태와 별도로 집계됩니다. 비활성 요청은 생략 카운터에 포함되지 않습니다.</p>")
                .append("<details><summary>종료 상태와 샘플링 내역</summary><dl>");
        data.outcomes.forEach((key, count) -> metric(html, key.name(), count));
        data.sampling.forEach((key, count) -> metric(html, key.name(), count));
        html.append("</dl></details></section>");
        if (!qualityGate.isEmpty()) {
            html.append("<section id=\"quality-gate\"><h2>품질 게이트 · ").append(qualityGate.get("decision"))
                    .append("</h2><p>기준 위반 ").append(qualityGate.get("violations"))
                    .append("</p><p>미확인 ").append(qualityGate.get("unknown")).append("</p></section>");
        }
        if (!readiness.isEmpty()) {
            html.append("<section id=\"cutover-readiness\"><h2>전환 준비 · ").append(readiness.get("decision"))
                    .append("</h2><p>기준 위반 ").append(readiness.get("violations"))
                    .append("</p><p>미확인 ").append(readiness.get("unknown")).append("</p><dl>");
            var metrics = (Map<?, ?>) readiness.get("metrics");
            for (String key : List.of("opportunities", "valid_comparisons", "coverage_percent", "match_percent",
                    "error_percent", "timing_pairs", "baseline_p95_ns", "candidate_p95_ns")) {
                Object value = metrics.get(key);
                html.append("<div><dt>").append(key).append("</dt><dd>")
                        .append(value == null ? "—" : value).append("</dd></div>");
            }
            html.append("</dl></section>");
        }
        if (!data.rules.isEmpty()) {
            html.append("<section id=\"comparison-rules\"><h2>적용한 비교 규칙</h2><dl>");
            ruleEntries(data).forEach(entry -> metric(html, escape(entry.getKey().path()) + " · "
                    + entry.getKey().kind(), entry.getValue()));
            metric(html, "규칙 집계에서 누락된 관측", data.omittedRuleOccurrences);
            html.append("</dl></section>");
        }
        for (Scope scope : data.scopes()) {
            renderScope(html, scope);
        }
        html.append("<section id=\"field-differences\"><h2>최종 결과의 상위 필드 차이</h2><dl>");
        for (var entry : data.topFields()) {
            metric(html, entry.getKey(), entry.getValue());
        }
        metric(html, "상세 필드가 없는 최종 불일치", data.mismatchesWithoutFields);
        html.append("<div><dt>최종 값 불일치율</dt><dd>")
                .append(data.end.values() == 0 ? "—" : percent(rate(data.end.mismatches, data.end.values())))
                .append("</dd></div>");
        metric(html, "필드 집계에서 누락된 관측", data.omittedFieldOccurrences);
        html.append("</dl><p class=\"note\">경로별 관측 횟수입니다. 최초 ")
                .append(MAX_TRACKED_FIELDS).append("개 경로 중 상위 ").append(TOP_FIELDS)
                .append("개를 표시합니다.</p></section>");
        if (!data.hourly.isEmpty()) {
            html.append("<section id=\"hourly-trend\"><h2>시간별 수집 추세 (UTC)</h2><div class=\"scroll\"><table>")
                    .append("<thead><tr><th>시작</th><th>리포트</th><th>유효 비교</th><th>불일치</th>")
                    .append("<th>비교 이외 종결</th></tr></thead><tbody>");
            for (HourSnapshot hour : data.hourly) {
                long observed = hour.outcomes.values().stream().mapToLong(Long::longValue).sum();
                html.append("<tr><th>").append(hour.start).append("</th><td>").append(observed)
                        .append("</td><td>").append(hour.matches + hour.mismatches).append("</td><td>")
                        .append(hour.mismatches).append("</td><td>")
                        .append(observed - hour.outcomes.getOrDefault(Status.COMPARED, 0L)).append("</td></tr>");
            }
            html.append("</tbody></table></div></section>");
        }
        html.append("<section><h2>집계 방법</h2><p>구간 표본은 확인된 호출 쌍입니다. 한 요청에 동일 구간이 여러 번 실행되면 표본도 여러 건이 될 수 있습니다. 값 분모는 일치와 불일치, 시간 분모는 허용 범위와 퇴행입니다. 선택 구간을 양쪽에서 생략하면 집계와 판정에 추가하지 않습니다.</p>")
                .append("<p>시간은 양쪽 실행 구간의 측정값입니다. 외부 HTTP 응답을 재생한 비교는 실행 시간 통계와 성능 판정에서 제외합니다. 큐 및 원격 왕복 시간은 실행 시간과 별도입니다. 백분위는 최근접 순위를 사용합니다. 개선율 = (AS-IS − TO-BE) ÷ AS-IS. 근사 집계 시 최종 p95 판정에는 개선율 하한을 적용합니다.</p>")
                .append("<p>수집기 시작 이후 누적 결과입니다. 구간당 시간 ").append(capacity)
                .append("쌍까지 정확한 백분위를 계산하며, 초과 시 전체 표본을 고정 크기 히스토그램으로 집계합니다. 백분위는 구간 중앙값으로 추정하며 참값 대비 오차는 최대 0.782%입니다. 평균·건수·최대는 전체 표본으로 계산합니다. 실제 시간 쌍 누락이 있으면 해당 구간의 시간 통계를 표시하지 않습니다.</p></section></main></body></html>");
        return html.toString();
    }

    private enum Flow {
        COMPARED("비교 완료"), DELIVERED("리포트 전달"), BLOCKED("차단"), SKIPPED("표본 생략"),
        FAILED("비교 실패"), COLLECTOR_FAILURES("전달 실패"), BASELINE_FAILURES("선택 후 AS-IS 실패"),
        PENDING("미완료"), OBSERVED("수집기 관측"), DRAIN_TIMEOUTS("수집 종료 시간 초과"),
        UNCONFIGURED("미설정 구간 관측"), EXTERNAL_REPLAY_COMPARISONS("외부 HTTP 응답 재생 비교");

        final String title;

        Flow(String title) {
            this.title = title;
        }
    }

    private static Map<Flow, Long> flow(Snapshot data) {
        Map<Flow, Long> counts = new EnumMap<>(Flow.class);
        counts.put(Flow.COMPARED, data.compared());
        counts.put(Flow.DELIVERED, data.delivered);
        counts.put(Flow.BLOCKED, data.blocked());
        counts.put(Flow.SKIPPED, data.skipped());
        counts.put(Flow.FAILED, data.failures());
        counts.put(Flow.COLLECTOR_FAILURES, data.collectorFailures);
        counts.put(Flow.BASELINE_FAILURES, data.baselineFailures);
        counts.put(Flow.PENDING, data.pending);
        counts.put(Flow.OBSERVED, data.observed);
        counts.put(Flow.DRAIN_TIMEOUTS, data.drainTimeouts);
        counts.put(Flow.UNCONFIGURED, data.unconfigured);
        counts.put(Flow.EXTERNAL_REPLAY_COMPARISONS, data.externalReplayComparisons);
        return counts;
    }

    private String prometheus(Snapshot data, Decision decision, Map<String, Object> readiness) {
        StringBuilder out = new StringBuilder();
        sample(out, "period_seconds", "boundary", "start", started.toEpochMilli() / 1000.0);
        sample(out, "period_seconds", "boundary", "end", data.at.toEpochMilli() / 1000.0);
        for (Decision state : Decision.values()) {
            sample(out, "decision", "state", state.name(), decision == state ? 1 : 0);
        }
        if (!readiness.isEmpty()) {
            for (var state : CutoverReadiness.Decision.values()) {
                sample(out, "readiness", "state", state.name(), readiness.get("decision") == state ? 1 : 0);
            }
            var metrics = (Map<?, ?>) readiness.get("metrics");
            for (String key : List.of("opportunities", "valid_comparisons", "coverage_percent", "match_percent",
                    "error_percent", "timing_pairs", "baseline_p95_ns", "candidate_p95_ns")) {
                if (metrics.get(key) instanceof Number value) {
                    sample(out, "readiness_evidence", "kind", key, value);
                }
            }
        }
        flow(data).forEach((key, count) -> sample(out, "flow", "kind", key.name(), count));
        data.outcomes.forEach((key, count) -> sample(out, "outcomes", "status", key.name(), count));
        data.sampling.forEach((key, count) -> sample(out, "sampling", "decision", key.name(), count));
        for (Scope scope : data.scopes()) {
            String labels = "scope=\"" + prometheusLabel(scope.id) + "\"";
            axis(out, labels + ",axis=\"value\"", scope.mode.valueEnabled(), scope.values(), scope.matches,
                    scope.mismatches, scope.excludedValue, scope.disabledValue, scope.valueErrors);
            axis(out, labels + ",axis=\"time\"", scope.mode.timeEnabled(), scope.times(), scope.regressions,
                    scope.withinTolerance, scope.excludedTime, scope.disabledTime, scope.timeErrors);
            scope.diagnostics.forEach((reason, count) ->
                    sample(out, "structure", labels + ",kind=\"" + reason + "\"", count));
            if (scope.baseline != null) {
                sample(out, "quantiles_approximate", labels, scope.baseline.approximate() ? 1 : 0);
                quantileBounds(out, labels, "as-is", scope.baseline);
                quantileBounds(out, labels, "to-be", scope.candidate);
                var baseline = scope.baseline.quantiles();
                var candidate = scope.candidate.quantiles();
                for (int index = 0; index < baseline.length; index++) {
                    if (baseline[index].lower() > 0) {
                        String tags = labels + ",statistic=\"" + STAT_IDS[index + 1] + "\"";
                        sample(out, "improvement_bound_percent", tags + ",bound=\"lower\"",
                                improvement(baseline[index].lower(), candidate[index].upper()));
                        sample(out, "improvement_bound_percent", tags + ",bound=\"upper\"",
                                improvement(baseline[index].upper(), candidate[index].lower()));
                    }
                }
                double[] left = scope.baseline.values();
                double[] right = scope.candidate.values();
                for (int index = 0; index < STAT_IDS.length; index++) {
                    String statistic = labels + ",statistic=\"" + STAT_IDS[index] + "\"";
                    sample(out, "execution_milliseconds", statistic + ",side=\"as-is\"", left[index] / 1_000_000);
                    sample(out, "execution_milliseconds", statistic + ",side=\"to-be\"", right[index] / 1_000_000);
                    if (left[index] > 0) {
                        sample(out, "improvement_percent", statistic, improvement(left[index], right[index]));
                    }
                }
            }
        }
        return out.toString();
    }

    private static void quantileBounds(StringBuilder out, String labels, String side, Stats stats) {
        var quantiles = stats.quantiles();
        for (int index = 0; index < quantiles.length; index++) {
            String tags = labels + ",statistic=\"" + STAT_IDS[index + 1] + "\",side=\"" + side + "\"";
            sample(out, "quantile_bound_milliseconds", tags + ",bound=\"lower\"", quantiles[index].lower() / 1_000_000.0);
            sample(out, "quantile_bound_milliseconds", tags + ",bound=\"upper\"", quantiles[index].upper() / 1_000_000.0);
        }
    }

    private static void axis(StringBuilder out, String labels, boolean enabled, long comparable, long numerator,
                             long other, long excluded, long disabled, long errors) {
        sample(out, "axis_enabled", labels, enabled ? 1 : 0);
        sample(out, "axis_count", labels + ",kind=\"comparable\"", comparable);
        sample(out, "axis_count", labels + ",kind=\"numerator\"", numerator);
        sample(out, "axis_count", labels + ",kind=\"other\"", other);
        sample(out, "axis_count", labels + ",kind=\"excluded\"", excluded);
        sample(out, "axis_count", labels + ",kind=\"disabled\"", disabled);
        sample(out, "axis_count", labels + ",kind=\"error\"", errors);
        if (enabled && comparable > 0) {
            sample(out, "axis_percent", labels, rate(numerator, comparable));
        }
    }

    private static String prometheusLabel(String value) {
        return value.replace("\\", "\\\\").replace("\n", "\\n").replace("\"", "\\\"");
    }

    private static void sample(StringBuilder out, String name, String tag, String label, Number value) {
        sample(out, name, tag + "=\"" + label + "\"", value);
    }

    private static void sample(StringBuilder out, String name, String labels, Number value) {
        out.append("shadow_validation_snapshot_").append(name).append('{').append(labels)
                .append("} ").append(value).append('\n');
    }

    private static void metric(StringBuilder html, String label, long count) {
        html.append("<div><dt>").append(label).append("</dt><dd>").append(count).append("</dd></div>");
    }

    private static void renderScope(StringBuilder html, Scope scope) {
        html.append("<section class=\"scope\"><h2>").append(escape(scope.label)).append("</h2><dl>");
        metric(html, "값 비교 표본", scope.values());
        metric(html, "값 불일치", scope.mismatches);
        metric(html, "값 제외·오류", scope.excludedValue);
        metric(html, "시간 비교 표본", scope.times());
        metric(html, "시간 퇴행", scope.regressions);
        metric(html, "시간 제외·오류", scope.excludedTime);
        metric(html, "값 비활성", scope.disabledValue);
        metric(html, "시간 비활성", scope.disabledTime);
        metric(html, "값 비교 오류", scope.valueErrors);
        metric(html, "시간 비교 오류", scope.timeErrors);
        html.append("</dl>");
        if (!scope.diagnostics.isEmpty()) {
            html.append("<details><summary>관측 구조</summary><dl>");
            scope.diagnostics.forEach((reason, count) -> metric(html, escape(reason), count));
            html.append("</dl></details>");
        }
        html.append("<p>값 일치율 ").append(scope.mode.valueEnabled() ? ratio(scope.matches, scope.values()) : "비활성")
                .append(" · 시간 퇴행률 ").append(scope.mode.timeEnabled() ? ratio(scope.regressions, scope.times()) : "비활성")
                .append("</p>");
        if (scope.baseline == null) {
            html.append("<p class=\"note\">실행 시간 통계 없음</p></section>");
            return;
        }
        if (scope.baseline.approximate()) {
            html.append("<p class=\"note\">p50·p95·p99와 해당 개선율은 근사치입니다.</p>");
        }
        double[] left = scope.baseline.values();
        double[] right = scope.candidate.values();
        String[] labels = {"평균", "p50", "p95", "p99", "최대"};
        html.append("<div class=\"scroll\" tabindex=\"0\" aria-label=\"실행 시간 비교\"><table><thead><tr><th>통계</th><th>AS-IS (ms)</th><th>TO-BE (ms)</th><th>개선율</th></tr></thead><tbody>");
        for (int i = 0; i < labels.length; i++) {
            html.append(String.format(Locale.ROOT, "<tr><th scope=\"row\">%s</th><td>%.6f</td><td>%.6f</td><td>%s</td></tr>",
                    labels[i], left[i] / 1_000_000, right[i] / 1_000_000,
                    left[i] == 0 ? "—" : percent(improvement(left[i], right[i]))));
        }
        html.append("</tbody></table></div>");
        if (scope.baseline.approximate()) {
            var baseline = scope.baseline.quantiles();
            var candidate = scope.candidate.quantiles();
            html.append("<details><summary>참값 범위 (ns) 및 개선율 범위</summary><ul>");
            for (int index = 0; index < baseline.length; index++) {
                var leftBound = baseline[index];
                var rightBound = candidate[index];
                html.append("<li>").append(STAT_IDS[index + 1]).append(" · AS-IS ")
                        .append(leftBound.lower()).append("–").append(leftBound.upper()).append(" · TO-BE ")
                        .append(rightBound.lower()).append("–").append(rightBound.upper()).append(" · 개선율 ");
                if (leftBound.lower() > 0) {
                    html.append(percent(improvement(leftBound.lower(), rightBound.upper()))).append(" ~ ")
                            .append(percent(improvement(leftBound.upper(), rightBound.lower())));
                } else {
                    html.append("—");
                }
                html.append("</li>");
            }
            html.append("</ul></details>");
        }
        html.append("</section>");
    }
}
