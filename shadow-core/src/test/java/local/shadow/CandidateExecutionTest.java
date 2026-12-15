package local.shadow;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import local.shadow.CandidateExecution.Boundary;
import local.shadow.Report.Status;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CandidateExecutionTest {
    @Test
    void restoresNestedAndConcurrentCandidateContexts() throws Exception {
        try (var workers = Executors.newFixedThreadPool(2)) {
            var entered = new CountDownLatch(2);
            var local = workers.submit(() -> {
                assertThrows(CandidateExecution.Blocked.class,
                        () -> CandidateExecution.run(CandidateExecution.Mode.LOCAL, Set.of(Boundary.HTTP), () -> {
                            entered.countDown();
                            assertTrue(entered.await(5, TimeUnit.SECONDS));
                            assertEquals(CandidateExecution.Mode.LOCAL, CandidateExecution.currentMode());
                            assertThrows(CandidateExecution.Blocked.class, () -> CandidateExecution.run(
                                    CandidateExecution.Mode.REMOTE_TARGET, Set.of(), () -> {
                                        CandidateExecution.check(Boundary.HTTP);
                                        return null;
                                    }));
                            assertEquals(CandidateExecution.Mode.LOCAL, CandidateExecution.currentMode());
                            return null;
                        }));
                assertNull(CandidateExecution.currentMode());
                CandidateExecution.check(Boundary.HTTP);
            });
            var remote = workers.submit(() -> CandidateExecution.run(
                    CandidateExecution.Mode.REMOTE_TARGET, Set.of(Boundary.MESSAGE), () -> {
                        entered.countDown();
                        assertTrue(entered.await(5, TimeUnit.SECONDS));
                        assertEquals(CandidateExecution.Mode.REMOTE_TARGET, CandidateExecution.currentMode());
                        CandidateExecution.check(Boundary.HTTP);
                        return 1;
                    }));
            local.get(6, TimeUnit.SECONDS);
            assertEquals(1, remote.get(6, TimeUnit.SECONDS));
            assertNull(CandidateExecution.currentMode());
        }
    }

    @Test
    void timedOutCandidateRemainsProtectedUntilItExitsAndWorkerIsReusable() throws Exception {
        var settings = new ShadowSettings(true, 1, Duration.ofMillis(300), 1, 4, 2,
                new Policy(Mode.VALUE, Duration.ZERO, 0), Map.of());
        var reports = new LinkedBlockingQueue<Report>();
        var entered = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        try (var shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add,
                true, null, AdaptiveSampling.DISABLED, null, Set.of(Boundary.DATABASE))) {
            long caller = Thread.currentThread().threadId();
            int original = shadow.compare("timeout", 1, (id, trace) -> {
                assertEquals(caller, Thread.currentThread().threadId());
                assertNull(CandidateExecution.currentMode());
                return id;
            }, (id, trace) -> {
                entered.countDown();
                try {
                    new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    assertEquals(CandidateExecution.Mode.LOCAL, CandidateExecution.currentMode());
                    assertThrows(CandidateExecution.Blocked.class, () -> CandidateExecution.check(Boundary.DATABASE));
                    cancelled.countDown();
                }
                return id;
            });
            assertEquals(1, original);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(Status.TIMED_OUT, reports.poll(5, TimeUnit.SECONDS).status());
            assertTrue(cancelled.await(5, TimeUnit.SECONDS));
            int next = shadow.compare("next", 2, (id, trace) -> id, (id, trace) -> {
                assertEquals(CandidateExecution.Mode.LOCAL, CandidateExecution.currentMode());
                return id;
            });
            assertEquals(2, next);
            assertEquals(Status.COMPARED, reports.poll(5, TimeUnit.SECONDS).status());
            assertTrue(reports.isEmpty());
        }
    }
}
