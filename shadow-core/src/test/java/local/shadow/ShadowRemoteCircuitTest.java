package local.shadow;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import local.shadow.RemoteTrace.Health;
import local.shadow.Report.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShadowRemoteCircuitTest {
    private static final Policy POLICY = new Policy(Mode.VALUE, Duration.ZERO, 0);
    private static final RemoteTrace.Projection PROJECTION = new RemoteTrace.Projection() {
        @Override
        public void checkStep(Report.Key key) {
        }

        @Override
        public Long value(Report.Key key, Object value) {
            return (Long) value;
        }
    };

    private final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Health> health = new LinkedBlockingQueue<>();
    private final AtomicBoolean open = new AtomicBoolean();
    private final AtomicInteger sends = new AtomicInteger();
    private final RemoteTrace.Circuit circuit = new RemoteTrace.Circuit() {
        @Override
        public boolean rejectAdmission() {
            return open.get();
        }

        @Override
        public RemoteTrace.Attempt acquire() {
            if (open.get()) {
                return null;
            }
            sends.incrementAndGet();
            return result -> {
                health.add(result);
                if (result == Health.FAILURE) {
                    open.set(true);
                }
            };
        }
    };

    @Test
    void queuedWorkRechecksCircuitAtSendAndSaturationIsNeutral() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var source = source(Duration.ofSeconds(3), System::nanoTime)) {
            RemoteTrace.TransportExchange<Long> exchange = (id, value, transmission) -> {
                if (transmission.begin(() -> true) != null) {
                    entered.countDown();
                    assertTrue(release.await(2, TimeUnit.SECONDS));
                }
                return new RemoteTrace.Reply(null, Status.REMOTE_TRANSPORT_FAILED, null);
            };
            assertEquals(1L, compare(source, 1L, exchange));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertEquals(2L, compare(source, 2L, exchange));
            assertEquals(3L, compare(source, 3L, exchange));
            assertEquals(Status.SATURATED, takeReport().status());
            release.countDown();
            assertEquals(Status.REMOTE_TRANSPORT_FAILED, takeReport().status());
            Report queued = takeReport();
            assertEquals(Status.REMOTE_CIRCUIT_OPEN, queued.status());
            assertNotNull(queued.queueNanos());
            assertFalse(queued.candidateStarted());
            assertEquals(4L, compare(source, 4L, exchange));
            assertNull(takeReport().queueNanos());
            assertEquals(1, sends.get());
            assertEquals(Health.FAILURE, health.remove());
            assertTrue(health.isEmpty());
            assertEquals(2, source.outcomeCount(Status.REMOTE_CIRCUIT_OPEN));
        } finally {
            release.countDown();
        }
    }

    @Test
    void deadlineBeforeSendIsNeutralEvenAfterCandidateStarts() throws Exception {
        var clock = new AtomicLong();
        try (var source = source(Duration.ofSeconds(3), clock::get)) {
            assertEquals(1L, compare(source, 1, (id, value, transmission) -> {
                clock.addAndGet(Duration.ofSeconds(3).toNanos());
                transmission.begin(() -> true);
                return new RemoteTrace.Reply(null, Status.CLOSED, null);
            }));
            Report expired = takeReport();
            assertEquals(Status.TIMED_OUT, expired.status());
            assertTrue(expired.candidateStarted());
            assertEquals(0, sends.get());
            assertTrue(health.isEmpty());
        }
    }

    @Test
    void cancellationAndLateCompletionSettleOneInFlightTimeout() throws Exception {
        var entered = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var transmittedId = new AtomicReference<UUID>();
        try (var source = source(Duration.ofMillis(500), System::nanoTime)) {
            assertEquals(1L, compare(source, 1, (id, value, transmission) -> {
                assertEquals(true, transmission.begin(() -> true));
                transmittedId.set(id);
                entered.countDown();
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException expected) {
                    cancelled.countDown();
                    release.await(3, TimeUnit.SECONDS);
                }
                completed.countDown();
                var trace = new RemoteTrace(new RemoteTrace.Sample(POLICY, 1, value, null, true), Map.of());
                return new RemoteTrace.Reply(trace, null, 1L);
            }));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            Report timedOut = takeReport();
            assertEquals(Status.TIMED_OUT, timedOut.status());
            assertEquals(transmittedId.get(), timedOut.comparisonId());
            assertTrue(cancelled.await(2, TimeUnit.SECONDS));
            release.countDown();
            assertTrue(completed.await(2, TimeUnit.SECONDS));
            assertEquals(Health.FAILURE, health.remove());
            assertTrue(health.isEmpty());
            assertNull(reports.poll(100, TimeUnit.MILLISECONDS));
            assertEquals(1, source.outcomeCount(Status.TIMED_OUT));
            assertEquals(0, source.outcomeCount(Status.REMOTE_TRANSPORT_FAILED));
            assertEquals(1, source.samplingDecisionCount(Shadow.SamplingDecision.SELECTED));
            assertEquals(0, source.reportRejectionCount());
            assertEquals(0, source.collectorFailureCount());
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(8)
    void reportCapacitySkipLeavesTheRemoteAttemptAvailableAfterRecovery() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var settings = new ShadowSettings(true, 1, Duration.ofSeconds(2), 1, 1, 4, POLICY, Map.of(),
                1, Duration.ofSeconds(1));
        open.set(true);
        try (var source = new Shadow(settings, ValueComparator.DEEP_EQUALS, report -> {
            if (report.status() == Status.REMOTE_CIRCUIT_OPEN) {
                entered.countDown();
                assertTrue(resume.await(4, TimeUnit.SECONDS));
            }
            reports.add(report);
        })) {
            RemoteTrace.TransportExchange<Long> exchange = (id, value, transmission) -> {
                assertEquals(true, transmission.begin(() -> true));
                var reply = new RemoteTrace(new RemoteTrace.Sample(POLICY, 1, value + 1, null, true), Map.of());
                return new RemoteTrace.Reply(reply, null, 1L);
            };
            try {
                assertEquals(1L, compare(source, 1, exchange));
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                open.set(false);
                var observed = new LinkedBlockingQueue<Shadow.SamplingObservation>();
                long response = source.compareRemote("orders", 2L, new Shadow.Sampling(null, observed::add),
                        (input, trace) -> input, exchange, PROJECTION, null, circuit);
                assertEquals(2L, response);
                assertEquals(Shadow.Admission.REPORT_CAPACITY_SKIP, observed.remove().admission());
                assertEquals(0, sends.get());
            } finally {
                resume.countDown();
            }
            Report blocked = takeReport();
            assertEquals(Status.REMOTE_CIRCUIT_OPEN, blocked.status());
            while (source.outstandingReportCount() != 0) {
                Thread.sleep(1);
            }
            assertEquals(3L, compare(source, 3, exchange));
            Report compared = takeReport();
            assertEquals(Status.COMPARED, compared.status());
            assertEquals(Report.Verdict.MISMATCH, compared.finalCheck().value());
            assertNotNull(compared.comparisonId());
            assertNotEquals(blocked.comparisonId(), compared.comparisonId());
            assertEquals(1, sends.get());
            assertEquals(Health.SUCCESS, health.remove());
        }
    }

    @Test
    @Timeout(8)
    void circuitCompletionErrorDoesNotStrandATerminalReportOrItsReservation() throws Exception {
        var sent = new CountDownLatch(1);
        var callbacks = new AtomicInteger();
        var brokenCircuit = new RemoteTrace.Circuit() {
            @Override
            public boolean rejectAdmission() {
                return false;
            }

            @Override
            public RemoteTrace.Attempt acquire() {
                return health -> {
                    callbacks.incrementAndGet();
                    throw new IllegalStateException("circuit");
                };
            }
        };
        var settings = new ShadowSettings(true, 1, Duration.ofSeconds(3), 1, 1, 4, POLICY, Map.of(),
                1, Duration.ofSeconds(1));
        try (var source = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add)) {
            long response = source.compareRemote("orders", 1L, (input, trace) -> input, (id, value, transmission) -> {
                assertEquals(true, transmission.begin(() -> true));
                sent.countDown();
                new CountDownLatch(1).await();
                throw new AssertionError("Candidate should be cancelled");
            }, PROJECTION, null, brokenCircuit);
            assertEquals(1L, response);
            assertTrue(sent.await(2, TimeUnit.SECONDS));
            source.close();
            assertEquals(Status.CLOSED, takeReport().status());
            assertEquals(1, callbacks.get());
            assertEquals(1, source.reportDeliveryCount());
            assertEquals(0, source.outstandingReportCount());
            assertNull(reports.poll());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(10)
    void circuitAdmissionErrorPreservesBaselineAndDeliversOnceAfterCollectorRecovers(boolean atSampling) throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var broken = new AtomicBoolean(true);
        var baselineCalls = new AtomicInteger();
        var exchangeCalls = new AtomicInteger();
        var exchangedId = new AtomicReference<UUID>();
        var error = new IllegalStateException("circuit callback");
        var callback = new RemoteTrace.Circuit() {
            @Override
            public boolean bypassAdaptiveSampling() {
                if (atSampling && broken.get()) {
                    throw error;
                }
                return false;
            }

            @Override
            public boolean rejectAdmission() {
                if (!atSampling && broken.get()) {
                    throw error;
                }
                return false;
            }

            @Override
            public RemoteTrace.Attempt acquire() {
                return circuit.acquire();
            }
        };
        var settings = new ShadowSettings(true, 1, Duration.ofSeconds(3), 1, 1, 4, POLICY, Map.of(),
                2, Duration.ofSeconds(1));
        RemoteTrace.TransportExchange<Long> exchange = (id, value, transmission) -> {
            exchangeCalls.incrementAndGet();
            exchangedId.set(id);
            assertEquals(true, transmission.begin(() -> true));
            var trace = new RemoteTrace(new RemoteTrace.Sample(POLICY, 1, value, null, true), Map.of());
            return new RemoteTrace.Reply(trace, null, 1L);
        };
        var observation = new LinkedBlockingQueue<Shadow.SamplingObservation>();
        var sampling = new Shadow.Sampling(1.0, observation::add);
        var upstreamFailure = new IOException("AS-IS exception");
        Long expected = Long.valueOf(1000L);
        try (var source = new Shadow(settings, ValueComparator.DEEP_EQUALS, report -> {
            entered.countDown();
            assertTrue(resume.await(4, TimeUnit.SECONDS));
            reports.add(report);
        }, true, new AdaptiveSampling(true, 1))) {
            try {
                for (int i = 0; i < 3; i++) {
                    assertSame(upstreamFailure, assertThrows(IOException.class, () ->
                            source.compareRemote("throwing baseline", expected, sampling, (input, trace) -> {
                                baselineCalls.incrementAndGet();
                                throw upstreamFailure;
                            }, exchange, PROJECTION, null, callback)));
                    assertEquals(Shadow.Admission.SELECTED, observation.remove().admission());
                }
                assertEquals(0, source.outstandingReportCount());
                assertEquals(3, source.sampledBaselineFailureCount());
                for (int i = 0; i < 2; i++) {
                    Long response = source.compareRemote("failed-" + i, expected, sampling, (input, trace) -> {
                        baselineCalls.incrementAndGet();
                        return input;
                    }, exchange, PROJECTION, null, callback);
                    assertSame(expected, response);
                    assertEquals(Shadow.Admission.SELECTED, observation.remove().admission());
                    assertTrue(entered.await(2, TimeUnit.SECONDS));
                }
                assertEquals(5, baselineCalls.get());
                assertEquals(2, source.outstandingReportCount());
                assertEquals(1, source.reportQueueDepth());
                assertEquals(0, source.candidateSubmissionCount());
                assertEquals(0, exchangeCalls.get());
                assertEquals(0, sends.get());
                assertTrue(reports.isEmpty());
            } finally {
                resume.countDown();
            }
            Report first = takeReport();
            Report second = takeReport();
            assertEquals("failed-0", first.operation());
            assertEquals("failed-1", second.operation());
            for (Report report : new Report[] {first, second}) {
                assertEquals(Status.REMOTE_CIRCUIT_FAILED, report.status());
                assertFalse(report.candidateStarted());
                assertNull(report.queueNanos());
                assertNull(report.httpNanos());
                assertNotNull(report.comparisonId());
            }
            assertNotEquals(first.comparisonId(), second.comparisonId());
            while (source.outstandingReportCount() != 0) {
                Thread.sleep(1);
            }
            broken.set(false);
            Long response = source.compareRemote("recovered", expected, sampling, (input, trace) -> {
                baselineCalls.incrementAndGet();
                return input;
            }, exchange, PROJECTION, null, callback);
            assertSame(expected, response);
            assertEquals(Shadow.Admission.SELECTED, observation.remove().admission());
            Report recovered = takeReport();
            assertEquals(Status.COMPARED, recovered.status());
            assertEquals(exchangedId.get(), recovered.comparisonId());
            source.close();
            assertEquals(6, baselineCalls.get());
            assertEquals(1, exchangeCalls.get());
            assertEquals(1, sends.get());
            assertEquals(3, source.reportDeliveryCount());
            assertEquals(2, source.outcomeCount(Status.REMOTE_CIRCUIT_FAILED));
            assertEquals(0, source.outcomeCount(Status.REMOTE_CIRCUIT_OPEN));
            assertEquals(0, source.collectionFailureCount());
            assertEquals(0, source.samplingDecisionCount(Shadow.SamplingDecision.ADAPTIVE_SKIP));
            assertEquals(0, source.samplingDecisionCount(Shadow.SamplingDecision.REPORT_CAPACITY_SKIP));
            assertEquals(0, source.outstandingReportCount());
            assertNull(reports.poll());
        }
    }

    private Shadow source(Duration timeout, java.util.function.LongSupplier clock) {
        var settings = new ShadowSettings(true, 1, timeout, 1, 1, 4, POLICY, Map.of());
        return new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, clock, () -> 0);
    }

    private long compare(Shadow source, long value, RemoteTrace.TransportExchange<Long> exchange) {
        return source.compareRemote("orders", value, (input, trace) -> input, exchange, PROJECTION, null, circuit);
    }

    private Report takeReport() throws InterruptedException {
        Report report = reports.poll(3, TimeUnit.SECONDS);
        assertNotNull(report);
        return report;
    }
}
