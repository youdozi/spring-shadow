package local.shadow;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(10)
class CandidateRunTimesTest {
    private static final long MS = 1_000_000L;
    private static final long TIMEOUT = 100 * MS;
    private final CandidateRunTimes times = new CandidateRunTimes();

    @Test
    void yieldsOnlyWhenTheUsualRunTimeWithAnEighthToSpareDoesNotFitAfterWaiting() {
        assertFalse(skip("quote", 0, 99, true), "Nothing is known yet");
        times.record("quote", 40 * MS, true);
        assertFalse(skip("quote", 1, 55, true));
        assertTrue(skip("quote", 1, 56, true));
        assertFalse(skip("quote", 1, 56, false), "The usual run still fits, so there is no reason to idle");
        assertFalse(skip("other", 1, 99, true), "Operations are independent");
    }

    @Test
    void aCandidateThatDidNotWaitIsNeverSkippedWhenSomeRunsFinish() {
        skip("quote", 0, 0, true);
        for (int run = 0; run < 31; run++) {
            times.record("quote", (run % 5 < 2 ? 10 : 101) * MS, true);
        }
        assertFalse(skip("quote", 1, 0, true));
        skip("near", 0, 0, true);
        times.record("near", 95 * MS, true);
        assertFalse(skip("near", 1, 0, true));
        assertTrue(skip("near", 1, 4, true));
    }

    @Test
    void withoutOthersWaitingOnlyAHopelessCandidateIsSkipped() {
        skip("quote", 0, 0, false);
        for (int run = 0; run < 31; run++) {
            times.record("quote", (run == 0 ? 10 : 80) * MS, true);
        }
        assertFalse(skip("quote", 1, 80, false), "One recent run was fast enough");
        times.record("quote", 80 * MS, true);
        assertTrue(skip("quote", 1, 80, false));
    }

    @Test
    void aFewSlowRunsDoNotSkipCandidatesThatUsuallyFinish() {
        skip("quote", 0, 0, true);
        for (int run = 0; run < 100; run++) {
            times.record("quote", (run % 5 == 0 ? 90 : 10) * MS, true);
        }
        assertFalse(skip("quote", 0, 88, true));
    }

    @Test
    void anAlwaysExpiredOperationYieldsButRunsOncePerTimeoutAndRecoversAfterOneFinishes() {
        skip("quote", 0, 0, true);
        for (int run = 0; run < 31; run++) {
            times.record("quote", TIMEOUT + 1, false);
        }
        assertFalse(skip("quote", 1, 0, false), "A free worker costs nothing");
        assertTrue(skip("quote", 100, 0, true));
        assertFalse(skip("quote", 101, 0, true));
        assertTrue(skip("quote", 102, 0, true));
        times.record("quote", 10 * MS, true);
        assertFalse(skip("quote", 103, 88, true));
    }

    @Test
    void anInterruptedRunNeverLowersTheEstimate() {
        skip("quote", 0, 0, true);
        times.record("quote", 40 * MS, true);
        for (int run = 0; run < 31; run++) {
            times.record("quote", MS, false);
        }
        assertTrue(skip("quote", 1, 70, true));
    }

    @Test
    void operationsBeyondTheLimitAlwaysRun() {
        for (int index = 0; index < CandidateRunTimes.MAX_OPERATIONS; index++) {
            skip("operation-" + index, 0, 0, true);
        }
        assertFalse(skip("extra", 0, 0, true));
        times.record("extra", TIMEOUT, true);
        assertFalse(skip("extra", 0, 99, true));
    }

    private boolean skip(String operation, long nowMillis, long waitedMillis, boolean othersWaiting) {
        return times.skip(operation, nowMillis * MS, waitedMillis * MS, TIMEOUT, () -> othersWaiting);
    }

    /** The usual run time plus an eighth is longer than the whole deadline, so the estimate alone always says no. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCandidateRunsWheneverNoOtherCandidateNeedsItsWorker(boolean adaptive) throws Exception {
        try (var engine = new Engine(2, 250, adaptive)) {
            for (int call = 0; call < 40; call++) {
                engine.quote(230);
                Report report = take(engine.reports);
                // Starts are 230 ms apart, too close for the run that each timeout allows.
                assertEquals(Report.Status.COMPARED, report.status(), "Call " + call);
            }
        }
    }

    @Test
    void candidatesThatArriveTogetherAllRunWhileEachHasAFreeWorker() throws Exception {
        try (var engine = new Engine(2, 250, false)) {
            engine.quote(230);
            assertEquals(Report.Status.COMPARED, take(engine.reports).status());
            for (int round = 0; round < 200; round++) {
                // Neither candidate finishes before both have started.
                var both = new CyclicBarrier(2, () -> engine.clock.addAndGet(230 * MS));
                for (int call = 0; call < 2; call++) {
                    engine.shadow.compare("quote", call, (input, trace) -> input, (input, trace) -> {
                        both.await(3, TimeUnit.SECONDS);
                        return input;
                    });
                }
                assertEquals(Report.Status.COMPARED, take(engine.reports).status(), "Round " + round);
                assertEquals(Report.Status.COMPARED, take(engine.reports).status(), "Round " + round);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLateCandidateGivesItsWorkerToTheNextOneUnlessACircuitWatchesIt(boolean circuit) throws Exception {
        try (var engine = new Engine(1, 100, false, circuit)) {
            engine.quote(40);
            assertEquals(Report.Status.COMPARED, take(engine.reports).status());
            var release = engine.block();
            var ran = new AtomicBoolean();
            engine.shadow.compare("quote", 3, (input, trace) -> input, (input, trace) -> {
                ran.set(true);
                return input;
            });
            engine.clock.addAndGet(59 * MS);
            engine.shadow.compare("next", 4, (input, trace) -> input, (input, trace) -> input);
            // 41 ms remain for the first one, less than the usual 40 ms plus an eighth.
            release.countDown();
            assertEquals("blocker", take(engine.reports).operation());
            Report late = take(engine.reports);
            assertEquals(circuit, ran.get());
            assertEquals(circuit, late.candidateStarted());
            assertEquals(circuit ? Report.Status.COMPARED : Report.Status.TIMED_OUT, late.status());
            assertEquals(59 * MS, late.queueNanos());
            assertEquals(Report.Status.COMPARED, take(engine.reports).status());
        }
    }

    /** The first candidate takes its usual time while the second one waits behind it. */
    @ParameterizedTest
    @CsvSource({"48, COMPARED", "60, TIMED_OUT"})
    void theLastWaitingCandidateRunsUnlessWaitingLeftTooLittleTime(int usual, Report.Status expected) throws Exception {
        try (var engine = new Engine(1, 100, false)) {
            engine.quote(usual);
            assertEquals(Report.Status.COMPARED, take(engine.reports).status());
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            engine.shadow.compare("quote", 1, (input, trace) -> input, (input, trace) -> {
                entered.countDown();
                release.await();
                engine.clock.addAndGet(usual * MS);
                return input;
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            engine.quote(usual);
            release.countDown();
            assertEquals(Report.Status.COMPARED, take(engine.reports).status());
            Report last = take(engine.reports);
            assertEquals(expected, last.status());
            assertEquals(expected == Report.Status.COMPARED, last.candidateStarted());
            assertEquals(usual * MS, last.queueNanos());
        }
    }

    @Test
    void aTimedOutCandidateThatIgnoresTheInterruptStillHoldsItsWorker() throws Exception {
        try (var engine = new Engine(2, 200, false)) {
            engine.quote(190);
            assertEquals(Report.Status.COMPARED, take(engine.reports).status());
            var release = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            engine.shadow.compare("stuck", 0, (input, trace) -> input, (input, trace) -> {
                entered.countDown();
                while (release.getCount() != 0) {
                    Thread.onSpinWait();
                }
                return input;
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertEquals(Report.Status.TIMED_OUT, take(engine.reports).status());
            var blocker = engine.block();
            engine.quote(0);
            engine.clock.addAndGet(6 * MS);
            engine.quote(0);
            blocker.countDown();
            assertEquals("blocker", take(engine.reports).operation());
            // One worker is left, so the first late candidate yields and the last one runs.
            Report first = take(engine.reports);
            assertEquals(Report.Status.TIMED_OUT, first.status());
            assertFalse(first.candidateStarted());
            assertEquals(Report.Status.COMPARED, take(engine.reports).status());
            release.countDown();
        }
    }

    @Test
    void anOperationThatAlwaysExpiredRecoversWithoutWaitingForTheProbe() throws Exception {
        try (var engine = new Engine(1, 250, false)) {
            for (int sample = 0; sample < 31; sample++) {
                engine.quote(250);
                assertEquals(Report.Status.TIMED_OUT, take(engine.reports).status());
            }
            for (int call = 0; call < 31; call++) {
                engine.quote(10);
                assertEquals(Report.Status.COMPARED, take(engine.reports).status(), "Call " + call);
            }
        }
    }

    /** An engine whose candidates advance a test clock instead of taking time. */
    private static final class Engine implements AutoCloseable {
        final AtomicLong clock = new AtomicLong();
        final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
        final Shadow shadow;

        Engine(int workers, int timeout, boolean adaptive) {
            this(workers, timeout, adaptive, false);
        }

        Engine(int workers, int timeout, boolean adaptive, boolean circuit) {
            RemoteTrace.Circuit closed = new RemoteTrace.Circuit() {
                @Override public boolean rejectAdmission() { return false; }
                @Override public RemoteTrace.Attempt acquire() { return health -> { }; }
            };
            var settings = new ShadowSettings(true, 1, Duration.ofMillis(timeout), workers, 4, 8,
                    new Policy(Mode.VALUE, Duration.ZERO, 0), Map.of());
            shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, clock::get, () -> 0, true, null,
                    adaptive ? new AdaptiveSampling(true, 1) : AdaptiveSampling.DISABLED, null, Set.of(), null, false,
                    circuit ? Map.of("quote", closed) : Map.of(),
                    adaptive ? new AdaptiveSampling.Feedback(0.01, 1.0, 0.01) : null);
        }

        void quote(int millis) {
            shadow.compare("quote", 1, (input, trace) -> input, (input, trace) -> {
                clock.addAndGet(millis * MS);
                return input;
            });
        }

        CountDownLatch block() throws InterruptedException {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            shadow.compare("blocker", 2, (input, trace) -> input, (input, trace) -> {
                entered.countDown();
                release.await();
                return input;
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            return release;
        }

        @Override
        public void close() {
            shadow.close();
        }
    }

    private static Report take(LinkedBlockingQueue<Report> reports) throws InterruptedException {
        Report report = reports.poll(3, TimeUnit.SECONDS);
        assertNotNull(report);
        return report;
    }
}
