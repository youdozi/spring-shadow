package local.shadow;

import static local.shadow.Report.Status.*;
import static local.shadow.Report.Structure.*;
import static local.shadow.Report.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import local.shadow.Report.Check;
import local.shadow.Report.Counts;
import local.shadow.Report.Key;
import local.shadow.Report.Timing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Timeout(10)
class ShadowComparisonTest {
    private final BlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final AtomicLong clock = new AtomicLong();

    @ParameterizedTest
    @EnumSource(value = Mode.class, names = {"VALUE", "TIME", "BOTH"})
    void modesCompareOnlyTheirEnabledAxis(Mode mode) throws Exception {
        AtomicInteger comparisons = new AtomicInteger();
        Policy policy = new Policy(mode, Duration.ofNanos(3), 0.1);
        try (Shadow shadow = shadow(policy, Map.of("step", policy), (op, key, baseline, candidate) -> {
            comparisons.incrementAndGet();
            return false;
        })) {
            assertEquals(2, shadow.<Integer, Integer, RuntimeException>compare("modes", 2, (input, trace) -> trace.step("step", "one", () -> {
                clock.addAndGet(10);
                return input;
            }), (input, trace) -> trace.step("step", "one", () -> {
                clock.addAndGet(15);
                return input + 1;
            })));
            Report report = next();
            for (Check check : List.of(report.finalCheck(), report.steps().getFirst())) {
                assertEquals(mode.valueEnabled() ? MISMATCH : DISABLED, check.value());
                assertEquals(mode.timeEnabled() ? REGRESSION : DISABLED, check.time());
                assertEquals(mode.timeEnabled() ? new Timing(10, 15) : null, check.timing());
            }
            assertEquals(mode.valueEnabled() ? 2 : 0, comparisons.get());
            assertEquals(new Counts(mode.valueEnabled() ? 2 : 0, 0), report.valueCounts());
            assertEquals(new Counts(mode.timeEnabled() ? 2 : 0, 0), report.timeCounts());
        }
    }

    @Test
    void timingOnlyTraceDoesNotStoreTheStepResult() {
        Trace trace = new Trace(Map.of("time", new Policy(Mode.TIME, Duration.ZERO, 0)), 1, clock::get);
        Object returned = new Object();
        assertSame(returned, trace.step("time", "one", () -> returned));
        assertNull(trace.observations().get(new Key("time", "one")).value());
    }

    @Test
    void matchesUniqueKeysInAnyOrderAndCountsExclusionsByAxis() throws Exception {
        Policy value = new Policy(Mode.VALUE, Duration.ZERO, 0);
        Policy time = new Policy(Mode.TIME, Duration.ZERO, 0);
        Policy both = new Policy(Mode.BOTH, Duration.ZERO, 0);
        try (Shadow shadow = shadow(value, Map.of("value", value, "both", both, "time", time),
                ValueComparator.DEEP_EQUALS)) {
            shadow.compare("keys", 0, (input, trace) -> {
                trace.step("both", "one", () -> 1);
                trace.step("both", "two", () -> 2);
                trace.step("value", "missing", () -> 3);
                trace.step("both", "duplicate", () -> 4);
                trace.step("both", "duplicate", () -> 4);
                trace.step("time", "duplicate-on-both-sides", () -> 5);
                trace.step("time", "duplicate-on-both-sides", () -> 5);
                return 85;
            }, (input, trace) -> {
                trace.step("both", "two", () -> 2);
                trace.step("both", "one", () -> 100);
                trace.step("time", "extra", () -> 8);
                trace.step("both", "duplicate", () -> 4);
                trace.step("time", "duplicate-on-both-sides", () -> 5);
                trace.step("time", "duplicate-on-both-sides", () -> 5);
                return 85;
            });
            Report report = next();
            assertEquals(MATCH, report.finalCheck().value());
            assertEquals(MISMATCH, step(report, "one").value());
            assertEquals(MATCH, step(report, "two").value());
            assertEquals(MISSING, step(report, "missing").structure());
            assertEquals(EXTRA, step(report, "extra").structure());
            assertEquals(DUPLICATE, step(report, "duplicate").structure());
            assertEquals(2, step(report, "duplicate").baselineCount());
            assertEquals(1, step(report, "duplicate").candidateCount());
            assertEquals(DUPLICATE, step(report, "duplicate-on-both-sides").structure());
            assertNull(step(report, "duplicate").timing());
            assertEquals(new Counts(3, 2), report.valueCounts());
            assertEquals(new Counts(2, 3), report.timeCounts());
        }
    }

    @Test
    void nestedStepsDoNotAddUpToTheFinalLatency() throws Exception {
        Policy time = new Policy(Mode.TIME, Duration.ZERO, 0);
        try (Shadow shadow = shadow(time, Map.of("outer", time, "inner", time), ValueComparator.DEEP_EQUALS)) {
            shadow.compare("nested", 0, (input, trace) -> nested(trace, 7), (input, trace) -> nested(trace, 12));
            Report report = next();
            assertEquals(new Timing(20, 25), report.finalCheck().timing());
            assertEquals(new Timing(13, 18), step(report, "segment").timing());
            assertEquals(new Timing(7, 12), step(report, "nested").timing());
            assertEquals(0L, report.queueNanos());
            assertEquals(new Counts(0, 0), report.valueCounts());
        }
    }

    @Test
    void regressionsRequireStrictlyExceedingBothTolerances() throws Exception {
        Policy time = new Policy(Mode.TIME, Duration.ofNanos(20), 0.25);
        try (Shadow shadow = shadow(time, Map.of(), ValueComparator.DEEP_EQUALS)) {
            for (long candidate : List.of(120L, 125L, 126L, 80L)) {
                shadow.compare("thresholds", 0, (input, trace) -> clock.addAndGet(100),
                        (input, trace) -> clock.addAndGet(candidate));
                assertEquals(candidate == 126 ? REGRESSION : WITHIN_TOLERANCE, next().finalCheck().time());
            }
        }
        Policy absoluteDominant = new Policy(Mode.TIME, Duration.ofNanos(20), 0.1);
        assertFalse(absoluteDominant.regressed(100, 120));
        assertTrue(absoluteDominant.regressed(100, 121));
        assertFalse(absoluteDominant.regressed(0, 20));
        assertTrue(absoluteDominant.regressed(0, 21));
        Policy decimalBoundary = new Policy(Mode.TIME, Duration.ZERO, 0.29);
        assertFalse(decimalBoundary.regressed(100, 129));
        assertTrue(decimalBoundary.regressed(100, 130));
    }

    @Test
    void customComparatorHandlesNullsAndCanFailWithoutLosingTimeOrOtherValues() throws Exception {
        Policy both = new Policy(Mode.BOTH, Duration.ZERO, 0);
        try (Shadow shadow = shadow(both, Map.of("label", both), (op, key, baseline, candidate) -> {
            if (key == null) {
                assertNull(baseline);
                throw new IOException("sensitive comparator message");
            }
            return ((String) baseline).equalsIgnoreCase((String) candidate);
        })) {
            assertNull(shadow.compare("custom", 0, (input, trace) -> {
                trace.step("label", "one", () -> "ABC");
                return null;
            }, (input, trace) -> {
                trace.step("label", "one", () -> "abc");
                return "candidate";
            }));
            Report report = next();
            assertEquals(COMPARATOR_FAILED, report.status());
            assertEquals(ERROR, report.finalCheck().value());
            assertEquals(WITHIN_TOLERANCE, report.finalCheck().time());
            assertEquals(MATCH, report.steps().getFirst().value());
            assertEquals(new Counts(1, 1), report.valueCounts());
            assertEquals(new Counts(2, 0), report.timeCounts());
            assertFalse(report.toString().contains("sensitive comparator message"));
        }
    }

    @Test
    void caughtBusinessStepErrorExcludesThatPairOnBothAxes() throws Exception {
        Policy both = new Policy(Mode.BOTH, Duration.ZERO, 0);
        try (Shadow shadow = shadow(both, Map.of("step", both), ValueComparator.DEEP_EQUALS)) {
            assertEquals(7, shadow.<Integer, Integer, RuntimeException>compare("caught", 0, (input, trace) -> {
                assertThrows(IllegalStateException.class,
                        () -> trace.step("step", "one", () -> { throw new IllegalStateException(); }));
                return 7;
            }, (input, trace) -> {
                trace.step("step", "one", () -> 6);
                return 7;
            }));
            Report report = next();
            assertEquals(MATCHED, report.steps().getFirst().structure());
            assertEquals(EXCLUDED, report.steps().getFirst().value());
            assertEquals(EXCLUDED, report.steps().getFirst().time());
            assertEquals(MATCH, report.finalCheck().value());
        }
    }

    private int nested(Trace trace, long innerNanos) {
        clock.addAndGet(3);
        trace.step("outer", "segment", () -> {
            clock.addAndGet(2);
            trace.step("inner", "nested", () -> clock.addAndGet(innerNanos));
            return clock.addAndGet(4);
        });
        clock.addAndGet(4);
        return 0;
    }

    private Shadow shadow(Policy finalPolicy, Map<String, Policy> policies, ValueComparator comparator) {
        return new Shadow(new ShadowSettings(true, 1, Duration.ofSeconds(20), 1, 4, 100, finalPolicy, policies),
                comparator, reports::add, clock::get, () -> 0);
    }

    private Report next() throws InterruptedException {
        Report report = reports.poll(5, TimeUnit.SECONDS);
        assertNotNull(report);
        return report;
    }

    private static Check step(Report report, String key) {
        return report.steps().stream().filter(check -> check.key().repeatKey().equals(key)).findFirst().orElseThrow();
    }
}
