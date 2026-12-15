package local.shadow;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(12)
class ShadowReportCaptureTest {
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ZERO, 0);
    private static final ShadowSettings SETTINGS = new ShadowSettings(true, 1, Duration.ofSeconds(3),
            2, 4, 4, VALUE, Map.of(), 2, Duration.ofSeconds(1), 3);
    private static final RemoteTrace.Projection PROJECTION = new RemoteTrace.Projection() {
        @Override
        public void checkStep(Report.Key key) {}

        @Override
        public Long value(Report.Key key, Object value) {
            return (Long) value;
        }
    };

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void boundsCaptureAndDeliveryIndependentlyDuringABurstAndRecovers(boolean remote, boolean dynamic) throws Exception {
        var capturing = new CountDownLatch(3);
        var finishCapture = new CountDownLatch(1);
        var collecting = new CountDownLatch(1);
        var finishCollection = new CountDownLatch(1);
        var reports = new LinkedBlockingQueue<Report>();
        var baselines = new AtomicInteger();
        var decisions = new LinkedBlockingQueue<Shadow.Admission>();
        var sampling = new Shadow.Sampling(1.0, observation -> decisions.add(observation.admission()));
        try (var engine = new Shadow(settings(dynamic), ValueComparator.DEEP_EQUALS, report -> {
            collecting.countDown();
            assertTrue(finishCollection.await(5, TimeUnit.SECONDS));
            reports.add(report);
        }); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                assertEquals(0L, run(engine, remote, sampling, 0, (input, trace) -> input));
                assertTrue(collecting.await(2, TimeUnit.SECONDS));
                var slow = java.util.stream.LongStream.rangeClosed(1, 3).mapToObj(id -> callers.submit(
                        () -> run(engine, remote, sampling, id, (input, trace) -> {
                            baselines.incrementAndGet();
                            capturing.countDown();
                            assertTrue(finishCapture.await(4, TimeUnit.SECONDS));
                            return input;
                        }))).toList();
                assertTrue(capturing.await(2, TimeUnit.SECONDS));
                assertEquals(3, engine.reportPressure().baseline());
                assertEquals(1, engine.reportPressure().delivery());
                assertEquals(1, decisions.size());
                assertEquals(4L, run(engine, remote, sampling, 4, (input, trace) -> {
                    baselines.incrementAndGet();
                    return input;
                }));
                assertEquals(1, engine.reportPressure().captureCapacitySkips());
                finishCapture.countDown();
                for (int i = 0; i < slow.size(); i++) {
                    assertEquals(i + 1L, slow.get(i).get(2, TimeUnit.SECONDS));
                }
                assertEquals(2, engine.reportPressure().reportCapacitySkips());
                for (long id = 5; id < 25; id++) {
                    assertEquals(id, run(engine, remote, sampling, id, (input, trace) -> {
                        baselines.incrementAndGet();
                        return input;
                    }));
                }
                assertEquals(24, baselines.get());
                assertEquals(22, engine.reportPressure().reportCapacitySkips());
                assertEquals(2, engine.outstandingReportCount());
                assertEquals(2, engine.candidateSubmissionCount());
            } finally {
                finishCapture.countDown();
                finishCollection.countDown();
            }
            var first = reports.poll(2, TimeUnit.SECONDS);
            var second = reports.poll(2, TimeUnit.SECONDS);
            assertNotNull(first);
            assertNotNull(second);
            assertEquals(2, Set.of(first.operation(), second.operation()).size());
            assertEquals(Report.Status.COMPARED, first.status());
            assertEquals(Report.Status.COMPARED, second.status());
            while (engine.outstandingReportCount() != 0) {
                Thread.sleep(1);
            }
            assertEquals(25L, run(engine, remote, sampling, 25, (input, trace) -> input));
            var recovered = reports.poll(2, TimeUnit.SECONDS);
            assertNotNull(recovered);
            assertEquals("order-25", recovered.operation());
            assertEquals(Report.Status.COMPARED, recovered.status());
            assertEquals(3, decisions.stream().filter(Shadow.Admission.SELECTED::equals).count());
            assertEquals(23, decisions.stream().filter(Shadow.Admission.REPORT_CAPACITY_SKIP::equals).count());
            engine.close();
            assertEquals(3, engine.reportDeliveryCount());
            assertEquals(0, engine.outstandingReportCount());
            assertNull(reports.poll());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesPendingCaptureAndPreservesTheBaselineException(boolean dynamic) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reports = new LinkedBlockingQueue<Report>();
        var decisions = new LinkedBlockingQueue<Shadow.Admission>();
        var sampling = new Shadow.Sampling(1.0, observation -> decisions.add(observation.admission()));
        var failure = new IOException("baseline");
        try (var engine = new Shadow(settings(dynamic), ValueComparator.DEEP_EQUALS, reports::add);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            assertSame(failure, assertThrows(IOException.class, () ->
                    run(engine, false, sampling, 1, (input, trace) -> { throw failure; })));
            assertEquals(Shadow.Admission.SELECTED, decisions.remove());
            assertEquals(1, engine.sampledBaselineFailureCount());
            assertEquals(0, engine.outstandingReportCount());
            var call = callers.submit(() -> run(engine, true, sampling, 2, (input, trace) -> {
                entered.countDown();
                assertTrue(release.await(4, TimeUnit.SECONDS));
                return input;
            }));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                callers.submit(engine::close).get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertEquals(2L, call.get(2, TimeUnit.SECONDS));
            assertEquals(Shadow.Admission.DISABLED, decisions.remove());
            assertEquals(0, engine.outstandingReportCount());
            assertEquals(0, engine.candidateSubmissionCount());
            assertNull(reports.poll());
        }
    }

    @Test
    void collectorExceptionReleasesTheSlotOnTheReportExecutor() throws Exception {
        var invocations = new AtomicInteger();
        var threads = new LinkedBlockingQueue<Thread>();
        var caller = Thread.currentThread();
        try (var engine = new Shadow(settings(true), ValueComparator.DEEP_EQUALS, report -> {
            threads.add(Thread.currentThread());
            if (invocations.incrementAndGet() == 1) {
                throw new IllegalStateException("collector failed");
            }
        })) {
            var sampling = new Shadow.Sampling(1.0, observation -> {});
            assertEquals(1L, run(engine, false, sampling, 1, (input, trace) -> input));
            assertEquals(2L, run(engine, true, sampling, 2, (input, trace) -> input));
            engine.close();
            assertNotSame(caller, threads.remove());
            assertNotSame(caller, threads.remove());
            assertEquals(1, engine.collectorFailureCount());
            assertEquals(1, engine.reportDeliveryCount());
            assertEquals(0, engine.outstandingReportCount());
        }
    }

    private static ShadowSettings settings(boolean dynamic) {
        return new ShadowSettings(true, 1, SETTINGS.timeout(), 2, 4, 4, VALUE, Map.of(),
                2, Duration.ofSeconds(1), 3, dynamic);
    }

    private static <E extends Exception> long run(Shadow engine, boolean remote, Shadow.Sampling sampling, long id,
                                                   Shadow.Operation<Long, Long, E> baseline) throws E {
        String operation = "order-" + id;
        if (remote) {
            return engine.compareRemote(operation, id, sampling, baseline,
                    (comparison, input, transmission) -> new RemoteTrace.Reply(
                            engine.captureRemote(input, (value, trace) -> value, PROJECTION), null, null),
                    PROJECTION, null, null);
        }
        return engine.compare(operation, id, sampling, baseline, (input, trace) -> input);
    }
}
