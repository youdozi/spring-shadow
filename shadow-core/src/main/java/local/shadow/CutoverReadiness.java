package local.shadow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only cutover assessment over all enabled comparison targets. */
@Internal
public final class CutoverReadiness {
    private CutoverReadiness() {
    }

    @Internal
    public enum Decision { READY, NOT_READY, INCONCLUSIVE }

    public record Criteria(long minimumValidComparisons, double minimumCoveragePercent, double minimumMatchPercent,
                           double maximumErrorPercent, double maximumP95IncreasePercent) {
        public Criteria {
            if (!(minimumCoveragePercent > 0 && minimumCoveragePercent <= 100)) {
                throw new IllegalArgumentException("Invalid minimum-coverage-percent="
                        + minimumCoveragePercent + ". Expected above 0 and up to 100");
            }
            new QualityGate.Criteria(minimumValidComparisons, minimumMatchPercent, maximumErrorPercent,
                    maximumP95IncreasePercent, 100);
        }
    }

    public static Report.Verdict valueVerdict(Report report) {
        var end = report.finalCheck();
        if (report.status() != Report.Status.COMPARED || end == null
                || end.value() != Report.Verdict.MATCH && end.value() != Report.Verdict.MISMATCH
                || !report.requiredStepGaps().isEmpty() || !report.stepBindingMismatches().isEmpty()) {
            return Report.Verdict.EXCLUDED;
        }
        var verdict = end.value();
        for (var step : report.steps()) {
            if (step.structure() != Report.Structure.MATCHED || step.value() == Report.Verdict.ERROR
                    || step.value() == Report.Verdict.EXCLUDED) {
                return Report.Verdict.EXCLUDED;
            }
            if (step.value() == Report.Verdict.MISMATCH) {
                verdict = Report.Verdict.MISMATCH;
            }
        }
        return verdict;
    }

    record Flow(long selected, long adaptiveRateExclusions, long invalidRates, long pending, long drainTimeouts,
                long observed, long delivered, Map<Report.Status, Long> outcomes) {
    }

    static Map<String, Object> assess(Criteria criteria, QualityGate.Counts counts, QualityGate.Timings timings,
                                      Flow flow) {
        long total = counts.opportunities();
        long terminal = flow.outcomes.values().stream().mapToLong(Long::longValue).sum();
        long valid = counts.matches() + counts.mismatches();
        boolean settled = flow.pending == 0 && flow.drainTimeouts == 0 && counts.collectorErrors() == 0
                && flow.invalidRates == 0 && flow.observed == flow.delivered && flow.delivered == terminal
                && terminal + counts.baselineErrors() == flow.selected
                && total == flow.selected + counts.fixedSkips() + counts.adaptiveSkips() + counts.capacitySkips()
                && flow.outcomes.get(Report.Status.COMPARED) == valid + counts.unpaired();
        var quality = QualityGate.assess(new QualityGate.Criteria(criteria.minimumValidComparisons,
                criteria.minimumMatchPercent, criteria.maximumErrorPercent, criteria.maximumP95IncreasePercent, 100),
                counts, timings, settled);
        var violations = new ArrayList<Object>((List<?>) quality.get("violations"));
        var unknown = (List<?>) quality.get("unknown");
        var coverage = new QualityGate.Ratio(valid, total);
        if (settled && coverage.known() && coverage.compare(criteria.minimumCoveragePercent) < 0) {
            violations.add("coverage_percent");
        }
        Decision decision = !violations.isEmpty() ? Decision.NOT_READY
                : unknown.isEmpty() ? Decision.READY : Decision.INCONCLUSIVE;
        Map<String, Object> metrics = new LinkedHashMap<>();
        ((Map<?, ?>) quality.get("metrics")).forEach((key, value) -> metrics.put((String) key, value));
        metrics.put("coverage_percent", settled ? coverage.percent() : null);
        metrics.put("selected", flow.selected);
        metrics.put("adaptive_rate_exclusions", flow.adaptiveRateExclusions);
        metrics.put("adaptive_queue_skips", counts.adaptiveSkips() - flow.adaptiveRateExclusions);
        metrics.put("lost_comparisons", settled ? total - valid - counts.fixedSkips() - flow.adaptiveRateExclusions : null);
        metrics.put("invalid_sample_rates", flow.invalidRates);
        metrics.put("pending", flow.pending);
        metrics.put("drain_timeouts", flow.drainTimeouts);
        metrics.put("observed", flow.observed);
        metrics.put("delivered", flow.delivered);
        metrics.put("baseline_p95_lower_ns", timings.baseline() == null ? null : timings.baseline().lower());
        metrics.put("baseline_p95_upper_ns", timings.baseline() == null ? null : timings.baseline().upper());
        metrics.put("candidate_p95_lower_ns", timings.candidate() == null ? null : timings.candidate().lower());
        metrics.put("candidate_p95_upper_ns", timings.candidate() == null ? null : timings.candidate().upper());
        return Map.of("schema_version", 1, "decision", decision, "violations", List.copyOf(violations),
                "unknown", unknown, "metrics", metrics, "outcomes", flow.outcomes,
                "criteria", Map.of("minimum_valid_comparisons", criteria.minimumValidComparisons,
                        "minimum_coverage_percent", criteria.minimumCoveragePercent,
                        "minimum_match_percent", criteria.minimumMatchPercent,
                        "maximum_error_percent", criteria.maximumErrorPercent,
                        "maximum_p95_increase_percent", criteria.maximumP95IncreasePercent));
    }
}
