package local.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;

import local.shadow.QualityGate.Decision;
import org.junit.jupiter.api.Test;

class QualityGateTest {
    private static final QualityGate.Criteria CRITERIA = new QualityGate.Criteria(2, 50, 25, 20, 50);

    @Test
    void acceptsEveryInclusiveBoundaryAndRetainsSeparateDenominators() {
        var result = decide(true, 4, 1, 1, 1, 2, 100, 120);
        assertEquals(Decision.PASS, result.get("decision"));
        var metrics = (Map<?, ?>) result.get("metrics");
        assertEquals(6L, metrics.get("fixed_sample_exclusions"));
        assertEquals(1L, metrics.get("missing_without_error"));
        assertEquals(2L, metrics.get("missing_comparisons"));
        assertEquals(1L, metrics.get("baseline_errors"));
    }

    @Test
    void perfectMatchCanFailForMissingComparisonsOrLatency() {
        var missing = decide(true, 20, 2, 0, 0, 2, 100, 100);
        assertEquals(Decision.FAIL, missing.get("decision"));
        assertEquals(List.of("comparison_missing_percent"), missing.get("violations"));
        var latency = decide(true, 2, 2, 0, 0, 2, 100, 121);
        assertEquals(List.of("p95_increase_percent"), latency.get("violations"));
        var errors = decide(true, 3, 2, 0, 1, 2, 100, 100);
        assertEquals(List.of("error_percent"), errors.get("violations"));
    }

    @Test
    void insufficientUnpairedOrUnsettledEvidenceCannotPass() {
        assertEquals(Decision.INCONCLUSIVE, decide(true, 1, 1, 0, 0, 1, 100, 120).get("decision"));
        assertEquals(Decision.INCONCLUSIVE, decide(true, 2, 2, 0, 0, 1, 100, 120).get("decision"));
        assertEquals(Decision.INCONCLUSIVE, decide(true, 2, 2, 0, 0, 2, 0, 120).get("decision"));
        var unsettled = decide(false, 4, 1, 1, 1, 2, 100, 120);
        assertEquals(Decision.INCONCLUSIVE, unsettled.get("decision"));
        assertNull(((Map<?, ?>) unsettled.get("metrics")).get("comparison_missing_percent"));
    }

    @Test
    void ambiguousHistogramBoundaryIsInconclusive() {
        var result = QualityGate.assess(CRITERIA, new QualityGate.Counts(2, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0),
                new QualityGate.Timings(2, stats(100, 99, 101), stats(120, 119, 121)), true);
        assertEquals(Decision.INCONCLUSIVE, result.get("decision"));
        assertEquals(List.of("p95_boundary_uncertain"), result.get("unknown"));
    }

    private static Map<String, Object> decide(boolean complete, long opportunities, long matches, long mismatches,
                                              long errors, long timings, long baseline, long candidate) {
        var counts = new QualityGate.Counts(opportunities, 6, 0, 0, 0, errors, 0, 0, 0, matches, mismatches);
        return QualityGate.assess(CRITERIA, counts, new QualityGate.Timings(timings,
                stats(baseline, baseline, baseline), stats(candidate, candidate, candidate)), complete);
    }

    private static TimingDistribution.Stats stats(long estimate, long low, long high) {
        var p95 = new TimingDistribution.Quantile(estimate, low, high);
        return new TimingDistribution.Stats(estimate, p95, p95, p95, high, low != high);
    }
}
