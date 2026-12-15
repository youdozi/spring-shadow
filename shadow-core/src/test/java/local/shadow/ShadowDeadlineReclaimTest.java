package local.shadow;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShadowDeadlineReclaimTest {
    @Test
    void expiredQueuedJobIsReclaimedWhenTheDeadlineThreadCannotRun() throws Exception {
        var settings = new ShadowSettings(true, 1, Duration.ofSeconds(1), 1, 1, 10,
                new Policy(Mode.VALUE, Duration.ZERO, 0), Map.of());
        var clock = new AtomicLong(10);
        var reports = new LinkedBlockingQueue<Report>();
        var schedulerStarted = new CountDownLatch(1);
        var releaseScheduler = new CountDownLatch(1);
        var workerStarted = new CountDownLatch(1);
        var releaseWorker = new CountDownLatch(1);
        try (var shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, clock::get, () -> 0)) {
            var field = Shadow.class.getDeclaredField("deadlines");
            field.setAccessible(true);
            var scheduler = (ScheduledThreadPoolExecutor) field.get(shadow);
            scheduler.execute(() -> {
                schedulerStarted.countDown();
                await(releaseScheduler);
            });
            assertTrue(schedulerStarted.await(2, TimeUnit.SECONDS));
            try {
                shadow.compare("busy", 1L, (value, trace) -> value, (value, trace) -> {
                    workerStarted.countDown();
                    assertTrue(releaseWorker.await(5, TimeUnit.SECONDS));
                    return value;
                });
                assertTrue(workerStarted.await(2, TimeUnit.SECONDS));
                shadow.compare("expired", 1L, (value, trace) -> value, (value, trace) -> {
                    throw new AssertionError("An expired queued comparison ran");
                });
                clock.addAndGet(Duration.ofSeconds(1).toNanos());
                shadow.compare("fresh", 1L, (value, trace) -> value, (value, trace) -> value);

                Report expired = reports.poll(2, TimeUnit.SECONDS);
                assertNotNull(expired);
                assertEquals("expired", expired.operation());
                assertEquals(Report.Status.TIMED_OUT, expired.status());
                releaseWorker.countDown();
                Report busy = reports.poll(2, TimeUnit.SECONDS);
                Report fresh = reports.poll(2, TimeUnit.SECONDS);
                assertNotNull(busy);
                assertNotNull(fresh);
                assertEquals("busy", busy.operation());
                assertEquals(Report.Status.TIMED_OUT, busy.status());
                assertEquals("fresh", fresh.operation());
                assertEquals(Report.Status.COMPARED, fresh.status());
            } finally {
                releaseWorker.countDown();
                releaseScheduler.countDown();
            }
        }
    }

    private static void await(CountDownLatch release) {
        try {
            release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interruption) {
            Thread.currentThread().interrupt();
        }
    }
}
