package local.shadow;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import local.shadow.Report.Key;
import local.shadow.Report.MissingSide;
import local.shadow.Report.RequiredStepGap;
import local.shadow.Report.Status;
import local.shadow.Report.Structure;
import local.shadow.Report.Verdict;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ShadowRequiredStepsTest {
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ZERO, 0);
    private static final RemoteTrace.Definition DEFINITION =
            new RemoteTrace.Definition(VALUE, Map.of("required", VALUE, "optional", VALUE), Set.of("required"));
    private static final RemoteTrace.Projection PROJECTION = new RemoteTrace.Projection() {
        @Override
        public void checkStep(Key key) {
        }

        @Override
        public Long value(Key key, Object value) {
            return (Long) value;
        }
    };

    @Test
    void countsEachMissingSideAndKeepsTheFinalMatch() throws Exception {
        verifyGap(false, true, MissingSide.SOURCE, List.of(Structure.EXTRA));
        verifyGap(true, false, MissingSide.TARGET, List.of(Structure.MISSING));
        verifyGap(false, false, MissingSide.BOTH, List.of());
        verifyGap(true, true, null, List.of(Structure.MATCHED));
    }

    @Test
    void preservesRepeatKeysDuplicatesAndActualValueMismatches() throws Exception {
        Report report = compare(trace -> {
            trace.step("required", "mismatch", () -> 1L);
            trace.step("required", "duplicate", () -> 2L);
            trace.step("required", "duplicate", () -> 2L);
            trace.step("required", "old-key", () -> 3L);
        }, trace -> {
            trace.step("required", "mismatch", () -> 2L);
            trace.step("required", "duplicate", () -> 2L);
            trace.step("required", "new-key", () -> 3L);
        });
        assertEquals(Status.COMPARED, report.status());
        assertEquals(List.of(), report.requiredStepGaps());
        assertEquals(List.of(Structure.MATCHED, Structure.DUPLICATE, Structure.MISSING, Structure.EXTRA),
                report.steps().stream().map(Report.Check::structure).toList());
        assertEquals(List.of(Verdict.MISMATCH, Verdict.EXCLUDED, Verdict.EXCLUDED, Verdict.EXCLUDED),
                report.steps().stream().map(Report.Check::value).toList());
    }

    @Test
    void rejectsAnUnregisteredExplicitStepWithoutChangingTheBaseline() throws Exception {
        Report report = compare(trace -> trace.step("unknown", "a", () -> 1L), trace -> { });
        assertEquals(Status.COLLECTION_FAILED, report.status());
        assertNull(report.finalCheck());
        assertEquals(List.of(), report.requiredStepGaps());
    }

    private static void verifyGap(boolean source, boolean target, MissingSide side, List<Structure> structures)
            throws Exception {
        Report report = compare(trace -> observe(trace, source), trace -> observe(trace, target));
        assertEquals(side == null ? Status.COMPARED : Status.REQUIRED_STEPS_MISSING, report.status());
        assertEquals(Verdict.MATCH, report.finalCheck().value());
        assertEquals(side == null ? List.of() : List.of(new RequiredStepGap("required", side, Mode.VALUE)),
                report.requiredStepGaps());
        assertEquals(structures, report.steps().stream().map(Report.Check::structure).toList());
        assertEquals(side == null ? new Report.Counts(2, 0) : new Report.Counts(1, 1), report.valueCounts());
    }

    private static void observe(Trace trace, boolean enabled) {
        if (enabled) {
            trace.step("required", "a", () -> 2L);
        }
    }

    private static Report compare(java.util.function.Consumer<Trace> baseline, java.util.function.Consumer<Trace> candidate)
            throws Exception {
        var reports = new LinkedBlockingQueue<Report>();
        var settings = new ShadowSettings(true, 1, Duration.ofSeconds(1), 1, 2, 10, Policy.OFF, Map.of());
        try (var source = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add);
             var target = new Shadow(settings, ValueComparator.DEEP_EQUALS, ignored -> { })) {
            long result = source.compareRemote("synthetic", 8500L, (price, trace) -> {
                baseline.accept(trace);
                return price;
            }, (id, price) -> new RemoteTrace.Reply(target.captureRemote(price, (value, trace) -> {
                candidate.accept(trace);
                return value;
            }, PROJECTION, DEFINITION), null, 1L), PROJECTION, DEFINITION);
            assertEquals(8500L, result);
            Report report = reports.poll(2, TimeUnit.SECONDS);
            assertNotNull(report);
            return report;
        }
    }
}
