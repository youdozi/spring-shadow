package local.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import local.shadow.ComparisonWindows.Count;
import local.shadow.ComparisonWindows.Evidence;
import local.shadow.ComparisonWindows.Window;
import org.junit.jupiter.api.Test;

class DistributedReadinessTest {
    private static final CutoverReadiness.Criteria CRITERIA = new CutoverReadiness.Criteria(1, 50, 90, 0, 500);
    private static final Set<String> INSTANCES = Set.of("east", "west", "canary");
    private static final Evidence EMPTY = evidence(0, 0, 0, 0, List.of(0L, 0L, 0L, 0L), List.of(0L, 0L, 0L, 0L));

    @Test
    void deliveryAcrossABoundaryStaysWithTheOriginalOpportunity() throws Exception {
        var wall = new AtomicLong(5_000);
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(wall.get()); }
        };
        var recorder = new ComparisonWindows(Duration.ofSeconds(5), Duration.ofSeconds(1), clock, Set.of("quote"));
        var settings = new ShadowSettings(true, 1, Duration.ofSeconds(2), 1, 4, 4,
                new Policy(Mode.BOTH, Duration.ZERO, 0), Map.of());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, report -> {})) {
            shadow.trackComparisonWindows(recorder);
            int original = shadow.compare("quote", 5, (value, trace) -> value, (value, trace) -> {
                entered.countDown();
                assertTrue(release.await(2, TimeUnit.SECONDS));
                return value;
            });
            assertEquals(5, original);
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            wall.set(10_500);
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (shadow.outstandingReportCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertEquals(0, shadow.outstandingReportCount());
        }
        wall.set(11_000);
        var finished = recorder.freeze(5_000).operations().get("quote");
        assertEquals(1L, finished.counts().get(Count.MATCH));
        assertEquals(List.of(1L, 0L, 0L, 0L), finished.offeredBySlice());
        wall.set(16_000);
        assertEquals(Map.of(), recorder.freeze(10_000).operations().get("quote").counts());
        var late = recorder.open("quote");
        wall.set(21_000);
        late.end(Count.FIXED_SKIP);
        assertEquals(Map.of(Count.OPPORTUNITIES, 1L), recorder.freeze(15_000).operations().get("quote").counts());
    }

    @Test
    void pooledP95UsesMergedBucketsAndAWeakInstanceStillBlocksReadiness() {
        var result = DistributedReadiness.assess(0, INSTANCES, Set.of("quote"),
                Map.of("east", window(0, true, evidence(90, 90, 0, 100)),
                        "west", window(0, true, evidence(10, 10, 0, 200)),
                        "canary", window(0, true, evidence(1, 0, 1, 900))), Set.of(), CRITERIA);
        assertEquals(CutoverReadiness.Decision.NOT_READY, result.decision());
        assertEquals(CutoverReadiness.Decision.READY, result.aggregate().get("decision"));
        var metrics = (Map<?, ?>) result.aggregate().get("metrics");
        assertEquals(200L, metrics.get("baseline_p95_ns"));
        assertEquals(0, new BigDecimal("100").compareTo((BigDecimal) metrics.get("coverage_percent")));
    }

    @Test
    void missingStalePartialAndTemporallyBiasedWindowsCannotPass() {
        var full = window(0, true, evidence(10, 10, 0, 100));
        for (Window invalid : List.of(window(-5000, true, evidence(10, 10, 0, 100)),
                window(0, false, evidence(10, 10, 0, 100)))) {
            var result = DistributedReadiness.assess(0, INSTANCES, Set.of("quote"),
                    Map.of("east", full, "west", full, "canary", invalid), Set.of(), CRITERIA);
            assertEquals(CutoverReadiness.Decision.INCONCLUSIVE, result.decision());
        }
        var skew = evidence(10, 5, 0, 100, List.of(5L, 5L, 0L, 0L), List.of(5L, 0L, 0L, 0L));
        var result = DistributedReadiness.assess(0, INSTANCES, Set.of("quote"),
                Map.of("east", full, "west", full, "canary", window(0, true, skew)), Set.of(), CRITERIA);
        var member = (Map<?, ?>) result.instances().get("canary");
        var assessment = (Map<?, ?>) member.get("assessment");
        assertEquals(List.of("interval_coverage_percent"), assessment.get("violations"));
        assertEquals(CutoverReadiness.Decision.NOT_READY, result.decision());
    }

    private static Window window(long start, boolean complete, Evidence data) {
        return new Window(start, complete, Map.of("quote", data, ComparisonWindows.OTHER, EMPTY));
    }

    private static Evidence evidence(long offered, long matches, long mismatches, long timing) {
        return evidence(offered, matches, mismatches, timing, List.of(offered, 0L, 0L, 0L),
                List.of(matches + mismatches, 0L, 0L, 0L));
    }

    private static Evidence evidence(long offered, long matches, long mismatches, long timing,
                                     List<Long> offeredBySlice, List<Long> validBySlice) {
        long valid = matches + mismatches;
        var histogram = valid == 0 ? Map.<Integer, Long>of() : Map.of(TimingDistribution.bucket(timing), valid);
        return new Evidence(Map.of(Count.OPPORTUNITIES, offered, Count.MATCH, matches, Count.MISMATCH, mismatches,
                Count.ADAPTIVE_RATE_SKIP, offered - valid), histogram, histogram, offeredBySlice, validBySlice);
    }
}
