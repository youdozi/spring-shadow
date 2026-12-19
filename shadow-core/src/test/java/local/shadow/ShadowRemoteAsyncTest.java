package local.shadow;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShadowRemoteAsyncTest {
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ZERO, 0);
    private static final RemoteTrace.Projection PROJECTION = new RemoteTrace.Projection() {
        @Override
        public void checkStep(Report.Key key) {
            throw new AssertionError("Unexpected step " + key);
        }

        @Override
        public Long value(Report.Key key, Object value) {
            return (Long) value;
        }
    };
    private final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final AtomicLong clock = new AtomicLong();
    private final ShadowSettings settings = new ShadowSettings(true, 1, Duration.ofSeconds(2), 1, 1,
            10, VALUE, Map.of());

    @Test
    void pendingNetworkDoesNotOccupyTheCandidateWorkerAndKeepsTheQueueBounded() throws Exception {
        var active = new CompletableFuture<RemoteTrace.Reply>();
        var started = new CountDownLatch(1);
        try (var shadow = shadow()) {
            assertEquals(1L, compare(shadow, "active", (id, input, transmission) ->
                    transmission.beginAsync(() -> {
                        started.countDown();
                        return active;
                    })));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            long original = shadow.compare("local", 2L, (input, trace) -> input, (input, trace) -> input);
            assertEquals(2L, original);
            assertEquals("local", next().operation());
            compare(shadow, "queued", (id, input, transmission) -> CompletableFuture.completedFuture(reply()));
            compare(shadow, "overflow", (id, input, transmission) -> {
                throw new AssertionError("Overflow was dispatched");
            });
            assertEquals(Report.Status.SATURATED, next().status());
            active.complete(reply());
            assertEquals("active", next().operation());
            Report queued = next();
            assertEquals("queued", queued.operation());
            assertEquals(Report.Status.COMPARED, queued.status());
            assertNull(reports.poll());
        }
    }

    @Test
    void remoteDispatchDoesNotBlockReportReservationAndBaselineRecording() throws Exception {
        var dispatchStarted = new CountDownLatch(1);
        var releaseDispatch = new CompletableFuture<Void>();
        var baselineStarted = new CountDownLatch(1);
        var transport = new CompletableFuture<RemoteTrace.Reply>();
        var replay = new ExternalReplay.Settings(4, 4096, true, Duration.ofSeconds(30));
        try (var shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, true, null,
                AdaptiveSampling.DISABLED, null, Set.of(), replay);
             var callers = TestExecutor.cached()) {
            compare(shadow, "remote", (id, input, transmission) -> transmission.beginAsync(() -> {
                dispatchStarted.countDown();
                releaseDispatch.join();
                return transport;
            }));
            try {
                assertTrue(dispatchStarted.await(2, TimeUnit.SECONDS));
                var original = callers.submit(() -> shadow.compare("local", 2L, (input, trace) -> {
                    assertNotNull(ExternalReplay.recording());
                    baselineStarted.countDown();
                    return input;
                }, (input, trace) -> input));
                assertTrue(baselineStarted.await(2, TimeUnit.SECONDS));
                releaseDispatch.complete(null);
                assertEquals(2L, original.get(2, TimeUnit.SECONDS));
                transport.complete(reply());
                assertEquals(Set.of("local", "remote"), Set.of(next().operation(), next().operation()));
                assertNull(reports.poll());
            } finally {
                releaseDispatch.complete(null);
            }
        }
    }

    @Test
    void adaptiveSamplingAndMetricsSeeTheAsyncWaitingQueue() throws Exception {
        var active = new CompletableFuture<RemoteTrace.Reply>();
        var started = new CountDownLatch(1);
        try (var shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add,
                clock::get, () -> 0, new AdaptiveSampling(true, 1))) {
            compare(shadow, "active", (id, input, transmission) -> transmission.beginAsync(() -> {
                started.countDown();
                return active;
            }));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            compare(shadow, "queued", (id, input, transmission) -> CompletableFuture.completedFuture(reply()));
            assertEquals(1, shadow.activeCandidateCount());
            assertEquals(1, shadow.candidateQueueDepth());

            assertEquals(1L, compare(shadow, "thinned", (id, input, transmission) -> {
                throw new AssertionError("Thinned comparison was dispatched");
            }));
            assertEquals(1L, shadow.samplingDecisionCount(Shadow.SamplingDecision.ADAPTIVE_SKIP));
            active.complete(reply());
            assertEquals("active", next().operation());
            assertEquals("queued", next().operation());
            assertNull(reports.poll());
        }
    }

    @Test
    void deadlineGatePreventsPostAfterLateHeadWithDeadlineThreadStalled() throws Exception {
        var head = new CompletableFuture<Boolean>();
        var started = new CountDownLatch(1);
        var schedulerStarted = new CountDownLatch(1);
        var releaseScheduler = new CountDownLatch(1);
        var posts = new AtomicInteger();
        try (var shadow = shadow()) {
            var field = Shadow.class.getDeclaredField("deadlines");
            field.setAccessible(true);
            ((ScheduledThreadPoolExecutor) field.get(shadow)).execute(() -> {
                schedulerStarted.countDown();
                try {
                    releaseScheduler.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interruption) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(schedulerStarted.await(2, TimeUnit.SECONDS));
            try {
                compare(shadow, "late-head", (id, input, transmission) ->
                        transmission.beginAsync(() -> {
                            started.countDown();
                            return head;
                        }).thenApply(consent -> transmission.beginAsync(() -> {
                            posts.incrementAndGet();
                            return CompletableFuture.completedFuture(reply());
                        })).thenApply(post -> post == null ? new RemoteTrace.Reply(null, Report.Status.CLOSED, null) : reply()));
                assertTrue(started.await(2, TimeUnit.SECONDS));
                clock.set(settings.timeout().toNanos());
                head.complete(true);
                assertEquals(Report.Status.TIMED_OUT, next().status());
                assertEquals(0, posts.get());
                assertNull(reports.poll());
            } finally {
                releaseScheduler.countDown();
            }
        }
    }

    @Test
    void synchronousTransportDoesNotStartWhenCircuitAdmissionConsumesTheDeadline() throws Exception {
        var dispatches = new AtomicInteger();
        var completed = new LinkedBlockingQueue<RemoteTrace.Health>();
        var circuit = new RemoteTrace.Circuit() {
            @Override
            public boolean rejectAdmission() {
                return false;
            }

            @Override
            public RemoteTrace.Attempt acquire() {
                clock.set(settings.timeout().toNanos());
                return completed::add;
            }
        };
        try (var shadow = shadow()) {
            long original = shadow.compareRemote("late-circuit", 1L, (input, trace) -> input,
                    (id, input, transmission) -> transmission.begin(() -> {
                        dispatches.incrementAndGet();
                        return reply();
                    }), PROJECTION, null, circuit);
            assertEquals(1L, original);
            assertEquals(Report.Status.TIMED_OUT, next().status());
            assertEquals(0, dispatches.get());
            assertEquals(RemoteTrace.Health.FAILURE, completed.poll());
            assertNull(reports.poll());
        }
    }

    @Test
    void timeoutPreservesTheSlotUntilTheUncancellableExchangeSettles() throws Exception {
        var active = new CompletableFuture<RemoteTrace.Reply>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }
        };
        var started = new CountDownLatch(1);
        var queued = new CountDownLatch(1);
        var shortTimeout = new ShadowSettings(true, 1, Duration.ofMillis(750), 1, 1, 10, VALUE, Map.of());
        try (var shadow = new Shadow(shortTimeout, ValueComparator.DEEP_EQUALS, reports::add)) {
            assertEquals(1L, compare(shadow, "active", (id, input, transmission) ->
                    transmission.beginAsync(() -> {
                        started.countDown();
                        return active;
                    })));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertEquals(Report.Status.TIMED_OUT, next().status());
            assertEquals(1L, compare(shadow, "queued", (id, input, transmission) -> {
                queued.countDown();
                return CompletableFuture.completedFuture(reply());
            }));
            assertEquals(1L, compare(shadow, "overflow", (id, input, transmission) -> {
                throw new AssertionError("Overflow was dispatched");
            }));
            assertEquals(Report.Status.SATURATED, next().status());
            assertEquals(1, queued.getCount());
            active.complete(reply());
            assertEquals("queued", next().operation());
            assertEquals(0, queued.getCount());
            assertNull(reports.poll());
        }
    }

    @Test
    void shutdownCancelsActiveLegAndPublishesOnceForActiveAndQueuedJobs() throws Exception {
        var head = new CompletableFuture<RemoteTrace.Reply>();
        var started = new CountDownLatch(1);
        try (var shadow = shadow()) {
            compare(shadow, "active", (id, input, transmission) ->
                    transmission.beginAsync(() -> {
                        started.countDown();
                        return head;
                    }));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            compare(shadow, "queued", (id, input, transmission) -> {
                throw new AssertionError("Queued work ran during shutdown");
            });
            shadow.close();
            assertTrue(head.isCancelled());
            Report active = next();
            Report queued = next();
            assertEquals("active", active.operation());
            assertEquals("queued", queued.operation());
            assertEquals(Report.Status.CLOSED, active.status());
            assertEquals(Report.Status.CLOSED, queued.status());
            assertNull(reports.poll());
        }
    }

    private Shadow shadow() {
        return new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, clock::get, () -> 0);
    }

    private static long compare(Shadow shadow, String operation, RemoteTrace.AsyncTransportExchange<Long> exchange) {
        return shadow.compareRemoteAsync(operation, 1L, null, (input, trace) -> input, exchange,
                PROJECTION, null, null);
    }

    private static RemoteTrace.Reply reply() {
        return new RemoteTrace.Reply(new RemoteTrace(new RemoteTrace.Sample(VALUE, 1, 1L, null, true), Map.of()), null, 1L);
    }

    private Report next() throws InterruptedException {
        Report report = reports.poll(2, TimeUnit.SECONDS);
        assertNotNull(report);
        return report;
    }
}
