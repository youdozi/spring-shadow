package local.shadow;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only assessment of one settled validation report. */
@Internal
public final class QualityGate {
    private QualityGate() {
    }

    public record Criteria(long minimumValidComparisons, double minimumMatchPercent, double maximumErrorPercent,
                           double maximumP95IncreasePercent, double maximumMissingPercent) {
        public Criteria {
            if (minimumValidComparisons < 1 || !percent(minimumMatchPercent) || !percent(maximumErrorPercent)
                    || !percent(maximumMissingPercent) || !Double.isFinite(maximumP95IncreasePercent)
                    || maximumP95IncreasePercent < -100) {
                throw new IllegalArgumentException("Invalid quality gate criteria. Set minimum-valid-comparisons=" + minimumValidComparisons
                        + " to 1 or more, minimum-match-percent=" + minimumMatchPercent + ", maximum-error-percent="
                        + maximumErrorPercent + " and maximum-missing-percent=" + maximumMissingPercent
                        + " to 0..100, and maximum-p95-increase-percent=" + maximumP95IncreasePercent + " to -100 or more");
            }
        }

        private static boolean percent(double value) {
            return value >= 0 && value <= 100;
        }
    }

    @Internal
    public enum Decision { PASS, FAIL, INCONCLUSIVE }

    record Counts(long opportunities, long fixedSkips, long adaptiveSkips, long capacitySkips, long blocked,
                  long baselineErrors, long comparisonErrors, long collectorErrors, long unpaired,
                  long matches, long mismatches) {
    }

    record Timings(long pairs, TimingDistribution.Quantile baseline, TimingDistribution.Quantile candidate,
                   boolean approximate) {
        Timings(long pairs, TimingDistribution.Stats baseline, TimingDistribution.Stats candidate) {
            this(pairs, baseline == null ? null : baseline.p95(), candidate == null ? null : candidate.p95(),
                    baseline != null && baseline.approximate());
        }
    }

    static Map<String, Object> assess(Criteria criteria, Counts counts, Timings timings, boolean settled) {
        long valid = counts.matches + counts.mismatches;
        long errors = counts.baselineErrors + counts.comparisonErrors;
        long opportunities = counts.opportunities;
        var baseline = timings.baseline;
        var candidate = timings.candidate;
        long missing = opportunities - valid;
        var failures = new ArrayList<String>();
        var unknown = new ArrayList<String>();
        settled &= missing >= errors;
        if (!settled) {
            unknown.add("unreconciled_window");
        }
        if (valid < criteria.minimumValidComparisons()) {
            unknown.add("insufficient_valid_comparisons");
        }
        Ratio match = new Ratio(counts.matches, valid);
        Ratio error = new Ratio(errors, opportunities);
        Ratio loss = new Ratio(missing, opportunities);
        if (settled && match.known() && match.compare(criteria.minimumMatchPercent()) < 0) {
            failures.add("match_percent");
        }
        if (settled && error.known() && error.compare(criteria.maximumErrorPercent()) > 0) {
            failures.add("error_percent");
        }
        if (settled && loss.known() && loss.compare(criteria.maximumMissingPercent()) > 0) {
            failures.add("comparison_missing_percent");
        }
        if (opportunities == 0) {
            unknown.add("no_comparison_opportunities");
        }
        Ratio low = null;
        Ratio high = null;
        if (!settled || timings.pairs < criteria.minimumValidComparisons() || timings.pairs != valid
                || baseline == null || candidate == null || baseline.lower() == 0) {
            unknown.add("p95_unavailable");
        } else {
            low = new Ratio(candidate.lower() - baseline.upper(), baseline.upper());
            high = new Ratio(candidate.upper() - baseline.lower(), baseline.lower());
            if (low.compare(criteria.maximumP95IncreasePercent()) > 0) {
                failures.add("p95_increase_percent");
            } else if (high.compare(criteria.maximumP95IncreasePercent()) > 0) {
                unknown.add("p95_boundary_uncertain");
            }
        }
        Decision decision = !failures.isEmpty() ? Decision.FAIL
                : unknown.isEmpty() ? Decision.PASS : Decision.INCONCLUSIVE;
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("opportunities", opportunities);
        metrics.put("fixed_sample_exclusions", counts.fixedSkips);
        metrics.put("adaptive_skips", counts.adaptiveSkips);
        metrics.put("report_capacity_skips", counts.capacitySkips);
        metrics.put("blocked_comparisons", counts.blocked);
        metrics.put("comparisons_without_usable_value", counts.unpaired);
        metrics.put("baseline_errors", counts.baselineErrors);
        metrics.put("comparison_errors", counts.comparisonErrors);
        metrics.put("collector_errors", counts.collectorErrors);
        metrics.put("valid_comparisons", valid);
        metrics.put("matches", counts.matches);
        metrics.put("mismatches", counts.mismatches);
        metrics.put("missing_comparisons", settled ? missing : null);
        metrics.put("missing_without_error", settled ? missing - errors : null);
        metrics.put("match_percent", settled ? match.percent() : null);
        metrics.put("error_percent", settled ? error.percent() : null);
        metrics.put("comparison_missing_percent", settled ? loss.percent() : null);
        metrics.put("timing_pairs", timings.pairs);
        metrics.put("baseline_p95_ns", baseline == null ? null : baseline.estimate());
        metrics.put("candidate_p95_ns", candidate == null ? null : candidate.estimate());
        metrics.put("p95_approximate", timings.approximate);
        metrics.put("p95_increase_lower_percent", low == null ? null : low.percent());
        metrics.put("p95_increase_upper_percent", high == null ? null : high.percent());
        return Map.of("schema_version", 1, "decision", decision, "violations", List.copyOf(failures),
                "unknown", List.copyOf(unknown), "metrics", metrics, "criteria", Map.of(
                        "minimum_valid_comparisons", criteria.minimumValidComparisons(),
                        "minimum_match_percent", criteria.minimumMatchPercent(),
                        "maximum_error_percent", criteria.maximumErrorPercent(),
                        "maximum_p95_increase_percent", criteria.maximumP95IncreasePercent(),
                        "maximum_missing_percent", criteria.maximumMissingPercent()));
    }

    record Ratio(long numerator, long denominator) {
        boolean known() {
            return denominator > 0;
        }

        int compare(double percentage) {
            return scaled().compareTo(BigDecimal.valueOf(percentage).multiply(BigDecimal.valueOf(denominator)));
        }

        BigDecimal percent() {
            return known() ? scaled().divide(BigDecimal.valueOf(denominator), MathContext.DECIMAL128) : null;
        }

        private BigDecimal scaled() {
            return BigDecimal.valueOf(numerator).scaleByPowerOfTen(2);
        }
    }
}
