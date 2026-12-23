package local.shadow;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(10)
class CandidateRunTimesTest {
    private static final long MS = 1_000_000L;
    private static final long TIMEOUT = 100 * MS;
    private final CandidateRunTimes times = new CandidateRunTimes();

    @Test
    void skipsOnlyWhenTheUsualRunTimeWithAnEighthToSpareDoesNotFit() {
        assertTrue(times.canFinish("quote", 0, 1, TIMEOUT), "Nothing is known yet");
        times.record("quote", 40 * MS, true);
        assertTrue(times.canFinish("quote", MS, 45 * MS, TIMEOUT));
        assertFalse(times.canFinish("quote", MS, 45 * MS - 1, TIMEOUT));
        assertTrue(times.canFinish("other", MS, 1, TIMEOUT), "Operations are independent");
    }

    @Test
    void aFewSlowRunsDoNotSkipCandidatesThatUsuallyFinish() {
        times.canFinish("quote", 0, TIMEOUT, TIMEOUT);
        for (int run = 0; run < 100; run++) {
            times.record("quote", (run % 5 == 0 ? 90 : 10) * MS, true);
        }
        assertTrue(times.canFinish("quote", 0, 12 * MS, TIMEOUT));
    }

    @Test
    void anAlwaysSkippedOperationRunsOncePerTimeoutAndRecoversAfterOneFinishes() {
        times.canFinish("quote", 0, TIMEOUT, TIMEOUT);
        for (int run = 0; run < 31; run++) {
            times.record("quote", TIMEOUT, false);
        }
        assertFalse(times.canFinish("quote", TIMEOUT - 1, TIMEOUT, TIMEOUT));
        assertTrue(times.canFinish("quote", TIMEOUT, TIMEOUT, TIMEOUT));
        assertFalse(times.canFinish("quote", TIMEOUT + 1, TIMEOUT, TIMEOUT));
        times.record("quote", 10 * MS, true);
        assertTrue(times.canFinish("quote", TIMEOUT + 11 * MS, 12 * MS, TIMEOUT));
    }

    @Test
    void anInterruptedRunNeverLowersTheEstimate() {
        times.canFinish("quote", 0, TIMEOUT, TIMEOUT);
        times.record("quote", 40 * MS, true);
        for (int run = 0; run < 31; run++) {
            times.record("quote", MS, false);
        }
        assertFalse(times.canFinish("quote", MS, 30 * MS, TIMEOUT));
    }

    @Test
    void operationsBeyondTheLimitAlwaysRun() {
        for (int index = 0; index < CandidateRunTimes.MAX_OPERATIONS; index++) {
            times.canFinish("operation-" + index, 0, TIMEOUT, TIMEOUT);
        }
        assertTrue(times.canFinish("extra", 0, TIMEOUT, TIMEOUT));
        times.record("extra", TIMEOUT, true);
        assertTrue(times.canFinish("extra", 0, 1, TIMEOUT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aQueuedCandidateThatCannotFinishTimesOutWithoutRunningUnlessACircuitWatchesIt(boolean circuit) throws Exception {
        var clock = new AtomicLong();
        var reports = new LinkedBlockingQueue<Report>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ran = new AtomicBoolean();
        RemoteTrace.Circuit closed = new RemoteTrace.Circuit() {
            @Override public boolean rejectAdmission() { return false; }
            @Override public RemoteTrace.Attempt acquire() { return health -> { }; }
        };
        var settings = new ShadowSettings(true, 1, Duration.ofMillis(100), 1, 4, 4,
                new Policy(Mode.VALUE, Duration.ZERO, 0), Map.of());
        try (var shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, clock::get, () -> 0, true, null,
                AdaptiveSampling.DISABLED, null, Set.of(), null, false,
                circuit ? Map.of("quote", closed) : Map.of(), null)) {
            shadow.compare("quote", 1, (input, trace) -> input, (input, trace) -> {
                clock.addAndGet(40 * MS);
                return input;
            });
            assertEquals(Report.Status.COMPARED, take(reports).status());
            shadow.compare("blocker", 2, (input, trace) -> input, (input, trace) -> {
                entered.countDown();
                release.await();
                return input;
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            shadow.compare("quote", 3, (input, trace) -> input, (input, trace) -> {
                ran.set(true);
                return input;
            });
            // 41 ms remain, less than the usual 40 ms plus an eighth.
            clock.addAndGet(59 * MS);
            release.countDown();
            assertEquals("blocker", take(reports).operation());
            Report late = take(reports);
            assertEquals(circuit, ran.get());
            assertEquals(circuit, late.candidateStarted());
            assertEquals(circuit ? Report.Status.COMPARED : Report.Status.TIMED_OUT, late.status());
            assertEquals(59 * MS, late.queueNanos());
        } finally {
            release.countDown();
        }
    }

    private static Report take(LinkedBlockingQueue<Report> reports) throws InterruptedException {
        Report report = reports.poll(3, TimeUnit.SECONDS);
        assertNotNull(report);
        return report;
    }
}
