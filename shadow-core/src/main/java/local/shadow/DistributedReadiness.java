package local.shadow;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import local.shadow.ComparisonWindows.Count;
import local.shadow.ComparisonWindows.Evidence;
import local.shadow.ComparisonWindows.Window;
import local.shadow.CutoverReadiness.Decision;

/** Conservative cutover assessment for one aligned window and an explicit instance roster. */
@Internal
public final class DistributedReadiness {
    private DistributedReadiness() {
    }

    @Internal
    public record Result(Decision decision, Map<String, Object> aggregate, Map<String, Object> instances) {
    }

    public static Result assess(long start, Set<String> expected, Set<String> operations, Map<String, Window> evidence,
                                Set<String> unavailable, CutoverReadiness.Criteria criteria) {
        var aggregate = new Totals();
        var instances = new TreeMap<String, Object>();
        boolean failed = false;
        boolean unknown = false;
        for (String id : expected) {
            Window window = evidence.get(id);
            if (unavailable.contains(id) || window == null || window.start() != start
                    || window.operations().size() != operations.size() + 1
                    || !window.operations().keySet().containsAll(operations)
                    || !window.operations().containsKey(ComparisonWindows.OTHER)) {
                unknown = true;
                instances.put(id, Map.of("decision", Decision.INCONCLUSIVE, "state",
                        unavailable.contains(id) ? "unavailable" : window == null ? "missing" : "invalid"));
                continue;
            }
            var totals = new Totals();
            var scopes = new TreeMap<String, Object>();
            boolean scopeFailed = false;
            boolean scopeUnknown = !window.complete();
            try {
                for (var entry : window.operations().entrySet()) {
                    var scope = new Totals();
                    scope.add(entry.getValue());
                    totals.add(entry.getValue());
                    if (entry.getKey().equals(ComparisonWindows.OTHER)) {
                        scopeUnknown |= scope.count(Count.OPPORTUNITIES) != 0;
                        scope.assess(criteria);
                        scopes.put(entry.getKey(), raw(scope.evidence()));
                    } else {
                        var assessment = scope.assess(criteria);
                        scopeFailed |= decision(assessment) == Decision.NOT_READY;
                        scopeUnknown |= decision(assessment) == Decision.INCONCLUSIVE;
                        scopes.put(entry.getKey(), assessment);
                    }
                }
                var combined = totals.assess(criteria);
                aggregate.add(totals.evidence());
                scopeFailed |= decision(combined) == Decision.NOT_READY;
                scopeUnknown |= decision(combined) == Decision.INCONCLUSIVE;
                failed |= scopeFailed;
                unknown |= scopeUnknown;
                instances.put(id, Map.of("decision", decision(scopeFailed, scopeUnknown), "state",
                        window.complete() ? "complete" : "partial", "assessment", combined, "operations", scopes));
            } catch (IllegalArgumentException | ArithmeticException malformed) {
                unknown = true;
                instances.put(id, Map.of("decision", Decision.INCONCLUSIVE, "state", "invalid"));
            }
        }
        var combined = aggregate.assess(criteria);
        failed |= decision(combined) == Decision.NOT_READY;
        unknown |= decision(combined) == Decision.INCONCLUSIVE || expected.isEmpty();
        return new Result(decision(failed, unknown), combined, instances);
    }

    private static Decision decision(Map<String, Object> assessment) {
        return (Decision) assessment.get("decision");
    }

    private static Decision decision(boolean failed, boolean unknown) {
        return failed ? Decision.NOT_READY : unknown ? Decision.INCONCLUSIVE : Decision.READY;
    }

    private static final class Totals {
        private final EnumMap<Count, Long> counts = new EnumMap<>(Count.class);
        private final Map<Integer, Long> baseline = new TreeMap<>();
        private final Map<Integer, Long> candidate = new TreeMap<>();
        private final long[] offeredBySlice = new long[ComparisonWindows.SLICES];
        private final long[] validBySlice = new long[ComparisonWindows.SLICES];

        void add(Evidence evidence) {
            if (evidence.counts().values().stream().anyMatch(count -> count < 0)) {
                throw new IllegalArgumentException("Negative comparison count");
            }
            if (Long.MAX_VALUE - count(Count.OPPORTUNITIES)
                    < evidence.counts().getOrDefault(Count.OPPORTUNITIES, 0L)) {
                throw new IllegalArgumentException("Comparison count overflow");
            }
            evidence.counts().forEach((key, value) -> counts.merge(key, value, Math::addExact));
            merge(baseline, evidence.baseline());
            merge(candidate, evidence.candidate());
            addSlices(offeredBySlice, evidence.offeredBySlice());
            addSlices(validBySlice, evidence.validBySlice());
        }

        private static void addSlices(long[] target, List<Long> source) {
            if (target.length != source.size()) {
                throw new IllegalArgumentException("Invalid comparison interval count");
            }
            for (int slice = 0; slice < target.length; slice++) {
                if (source.get(slice) < 0) {
                    throw new IllegalArgumentException("Negative comparison interval count");
                }
                target[slice] = Math.addExact(target[slice], source.get(slice));
            }
        }

        private static void merge(Map<Integer, Long> target, Map<Integer, Long> source) {
            for (var entry : source.entrySet()) {
                int bucket = entry.getKey();
                long value = entry.getValue();
                if (bucket < 0 || bucket > TimingDistribution.bucket(Long.MAX_VALUE) || value <= 0) {
                    throw new IllegalArgumentException("Invalid comparison timing bucket");
                }
                target.merge(bucket, value, Math::addExact);
            }
        }

        long count(Count key) {
            return counts.getOrDefault(key, 0L);
        }

        Evidence evidence() {
            return new Evidence(counts, baseline, candidate, ComparisonWindows.sliceList(offeredBySlice),
                    ComparisonWindows.sliceList(validBySlice));
        }

        Map<String, Object> assess(CutoverReadiness.Criteria criteria) {
            long opportunities = count(Count.OPPORTUNITIES);
            long terminal = 0;
            for (Count key : Count.values()) {
                if (key != Count.OPPORTUNITIES && key != Count.SKIPPED_BASELINE_ERROR) {
                    terminal = Math.addExact(terminal, count(key));
                }
            }
            long matches = count(Count.MATCH);
            long mismatches = count(Count.MISMATCH);
            long valid = Math.addExact(matches, mismatches);
            long left = sum(baseline);
            long right = sum(candidate);
            long offeredInSlices = 0;
            long validInSlices = 0;
            boolean sliceLow = false;
            for (int slice = 0; slice < offeredBySlice.length; slice++) {
                long offered = offeredBySlice[slice];
                long comparable = validBySlice[slice];
                if (comparable > offered) {
                    throw new IllegalArgumentException("Inconsistent comparison interval");
                }
                offeredInSlices = Math.addExact(offeredInSlices, offered);
                validInSlices = Math.addExact(validInSlices, comparable);
                var fraction = new QualityGate.Ratio(comparable, offered);
                sliceLow |= fraction.known() && fraction.compare(criteria.minimumCoveragePercent()) < 0;
            }
            if (terminal > opportunities || left != right || left > valid
                    || count(Count.SKIPPED_BASELINE_ERROR) > skipped() || offeredInSlices != opportunities
                    || validInSlices != valid) {
                throw new IllegalArgumentException("Inconsistent comparison window");
            }
            long originalErrors = Math.addExact(count(Count.BASELINE_ERROR), count(Count.SKIPPED_BASELINE_ERROR));
            long errors = count(Count.FAILED) + count(Count.BLOCKED) + count(Count.COLLECTOR_ERROR);
            var qualityCounts = new QualityGate.Counts(opportunities, count(Count.FIXED_SKIP),
                    count(Count.ADAPTIVE_RATE_SKIP) + count(Count.ADAPTIVE_QUEUE_SKIP), count(Count.CAPACITY_SKIP),
                    count(Count.BLOCKED), originalErrors, errors, count(Count.COLLECTOR_ERROR),
                    count(Count.UNUSABLE), matches, mismatches);
            boolean settled = opportunities == terminal && count(Count.INVALID_RATE) == 0;
            var baselineP95 = p95(baseline, left);
            var candidateP95 = p95(candidate, right);
            var gate = QualityGate.assess(new QualityGate.Criteria(criteria.minimumValidComparisons(),
                    criteria.minimumMatchPercent(), criteria.maximumErrorPercent(), criteria.maximumP95IncreasePercent(),
                    100), qualityCounts, new QualityGate.Timings(left, baselineP95, candidateP95, left > 0),
                    settled);
            var violations = new ArrayList<Object>((List<?>) gate.get("violations"));
            var unknown = new ArrayList<Object>((List<?>) gate.get("unknown"));
            var coverage = new QualityGate.Ratio(valid, opportunities);
            if (opportunities > 0 && coverage.compare(criteria.minimumCoveragePercent()) < 0 && settled) {
                violations.add("coverage_percent");
            } else if (settled && sliceLow) {
                violations.add("interval_coverage_percent");
            }
            if (count(Count.COLLECTOR_ERROR) != 0) {
                unknown.add("collector_failure");
            }
            Map<String, Object> metrics = new HashMap<>();
            ((Map<?, ?>) gate.get("metrics")).forEach((key, value) -> metrics.put((String) key, value));
            metrics.put("coverage_percent", coverage.percent());
            metrics.put("pending", opportunities - terminal);
            metrics.put("baseline_p95_lower_ns", baselineP95 == null ? null : baselineP95.lower());
            metrics.put("baseline_p95_upper_ns", baselineP95 == null ? null : baselineP95.upper());
            metrics.put("candidate_p95_lower_ns", candidateP95 == null ? null : candidateP95.lower());
            metrics.put("candidate_p95_upper_ns", candidateP95 == null ? null : candidateP95.upper());
            return Map.of("decision", decision(!violations.isEmpty(), !unknown.isEmpty()), "metrics", metrics,
                    "violations", violations, "unknown", unknown, "evidence", raw(evidence()));
        }

        private long skipped() {
            return count(Count.FIXED_SKIP) + count(Count.ADAPTIVE_RATE_SKIP) + count(Count.ADAPTIVE_QUEUE_SKIP)
                    + count(Count.CAPACITY_SKIP) + count(Count.INVALID_RATE);
        }

        private static long sum(Map<Integer, Long> histogram) {
            return histogram.values().stream().reduce(0L, Math::addExact);
        }

        private static TimingDistribution.Quantile p95(Map<Integer, Long> histogram, long count) {
            if (count == 0) {
                return null;
            }
            long rank = count - count / 20;
            for (var entry : histogram.entrySet()) {
                rank -= entry.getValue();
                if (rank <= 0) {
                    return TimingDistribution.bounds(entry.getKey());
                }
            }
            throw new IllegalArgumentException("Invalid comparison timing histogram");
        }
    }

    public static Map<String, Object> raw(Evidence evidence) {
        return Map.of("counts", evidence.counts(), "baseline", evidence.baseline(), "candidate", evidence.candidate(),
                "offered_by_slice", evidence.offeredBySlice(), "valid_by_slice", evidence.validBySlice());
    }

    public static String json(Map<String, Object> report) {
        var json = new StringBuilder();
        HtmlValidationReport.appendJson(json, report);
        return json.append('\n').toString();
    }
}
