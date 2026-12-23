package local.shadow;

import static local.shadow.Report.Status.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class ShadowExecutionTest {
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ZERO, 0);
    private final BlockingQueue<Report> reports = new LinkedBlockingQueue<>();

    @Test
    void runsBaselineOnceOnCallerAndReturnsItsObjectWhileCandidateIsBlocked() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger baselineCalls = new AtomicInteger();
        AtomicInteger candidateCalls = new AtomicInteger();
        InheritableThreadLocal<String> callerContext = new InheritableThreadLocal<>();
        callerContext.set("request-context");
        Thread caller = Thread.currentThread();
        record Input(int price) { }
        Input input = new Input(100);
        Object returnValue = new Object();
        try (Shadow shadow = shadow(1, 2, Duration.ofSeconds(5))) {
            Object result = shadow.compare("once", input, (received, trace) -> {
                assertSame(input, received);
                assertSame(caller, Thread.currentThread());
                baselineCalls.incrementAndGet();
                return returnValue;
            }, (received, trace) -> {
                assertSame(input, received);
                assertNotSame(caller, Thread.currentThread());
                assertNull(callerContext.get());
                candidateCalls.incrementAndGet();
                entered.countDown();
                assertTrue(release.await(4, TimeUnit.SECONDS));
                return returnValue;
            });
            assertSame(returnValue, result);
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            assertNull(reports.poll());
            assertEquals(1, baselineCalls.get());
            assertEquals(1, candidateCalls.get());
            release.countDown();
            assertEquals(COMPARED, next().status());
        } finally {
            callerContext.remove();
            release.countDown();
        }
    }

    @Test
    void preservesTheExactPrimaryExceptionAndError() throws Exception {
        IOException checked = new IOException("primary exception");
        AssertionError error = new AssertionError("primary error");
        try (Shadow shadow = shadow(1, 2, Duration.ofSeconds(5))) {
            assertSame(checked, assertThrows(IOException.class, () ->
                    shadow.compare("checked", 1, (input, trace) -> { throw checked; }, (input, trace) -> input)));
            assertSame(error, assertThrows(AssertionError.class, () ->
                    shadow.compare("error", 1, (input, trace) -> { throw error; }, (input, trace) -> input)));
            successfulCall(shadow, "marker");
            assertEquals("marker", next().operation());
            assertEquals(1, shadow.outcomeCount(COMPARED));
        }
    }

    @Test
    void disabledAndUnsampledCallsBypassTheCandidateAndStepCollection() {
        for (ShadowSettings settings : new ShadowSettings[] {
                settings(false, 1, 1, 1, Duration.ofSeconds(20), 1),
                settings(true, 0, 1, 1, Duration.ofSeconds(20), 1),
                settings(true, 0.5, 1, 1, Duration.ofSeconds(20), 1)
        }) {
            try (Shadow shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, System::nanoTime,
                    () -> 0.5)) {
                assertEquals(123, shadow.<Integer, Integer, RuntimeException>compare("unsampled", 123,
                        (input, trace) -> trace.step("step", "", () -> input),
                        (input, trace) -> { throw new AssertionError("candidate ran"); }));
                for (Report.Status status : Report.Status.values()) {
                    assertEquals(0, shadow.outcomeCount(status));
                }
            }
        }
    }

    @Test
    void samplingUsesTheConfiguredExclusiveUpperBound() throws Exception {
        AtomicInteger draw = new AtomicInteger();
        ShadowSettings settings = settings(true, 0.5, 1, 2, Duration.ofSeconds(5), 100);
        try (Shadow shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, System::nanoTime,
                () -> draw.getAndIncrement() == 0 ? 0.50 : 0.49)) {
            successfulCall(shadow, "equal to sample rate");
            successfulCall(shadow, "below sample rate");
            assertEquals("below sample rate", next().operation());
            assertEquals(1, shadow.outcomeCount(COMPARED));
        }
    }

    @Test
    void candidateAndTraceCollectionFailuresHaveDistinctOutcomes() throws Exception {
        ShadowSettings settings = settings(true, 1, 1, 1, Duration.ofSeconds(5), 1);
        try (Shadow shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add)) {
            assertEquals(1, shadow.<Integer, Integer, RuntimeException>compare("candidate failure", 1, (input, trace) -> input,
                    (input, trace) -> { throw new IOException("candidate secret"); }));
            Report failed = next();
            assertEquals(CANDIDATE_FAILED, failed.status());
            assertFalse(failed.toString().contains("candidate secret"));

            assertEquals(2, shadow.<Integer, Integer, RuntimeException>compare("baseline capture failure", 2, (input, trace) -> {
                trace.step("step", "one", () -> input);
                return trace.step("step", "two", () -> input);
            }, (input, trace) -> { throw new AssertionError("candidate ran"); }));
            Report baselineFailure = next();
            assertEquals(COLLECTION_FAILED, baselineFailure.status());
            assertFalse(baselineFailure.candidateStarted());

            assertEquals(3, shadow.<Integer, Integer, RuntimeException>compare("candidate capture failure", 3, (input, trace) -> input,
                    (input, trace) -> trace.step("step", "", () -> input)));
            Report candidateFailure = next();
            assertEquals(COLLECTION_FAILED, candidateFailure.status());
            assertTrue(candidateFailure.candidateStarted());
        }
    }

    @Test
    void collectorFailureIsCountedAndDoesNotChangeTerminalOutcomeOrStopLaterReports() throws Exception {
        try (Shadow shadow = new Shadow(settings(true, 1, 1, 2, Duration.ofSeconds(5), 100),
                ValueComparator.DEEP_EQUALS, report -> {
                    if (report.operation().equals("first")) {
                        throw new IOException("collector secret");
                    }
                    reports.add(report);
                })) {
            successfulCall(shadow, "first");
            successfulCall(shadow, "second");
            assertEquals("second", next().operation());
            assertEquals(2, shadow.outcomeCount(COMPARED));
            assertEquals(1, shadow.collectionFailureCount());
            assertEquals(0, shadow.reportRejectionCount());
            assertEquals(1, shadow.collectorFailureCount());
            shadow.close();
            assertEquals(1, shadow.reportDelivery().lostReports());
            assertEquals(1, shadow.reportDelivery().timedDeliveries());
            assertTrue(shadow.reportDelivery().maxDeliveryNanos() > 0);
        }
    }

    @Test
    void blockedCollectorHasBoundedBacklogAndDoesNotBlockPrimaryResponses() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Shadow shadow = new Shadow(reportSettings(17, Duration.ofSeconds(2)),
                ValueComparator.DEEP_EQUALS, report -> {
                    entered.countDown();
                    assertTrue(release.await(4, TimeUnit.SECONDS));
                    reports.add(report);
                })) {
            try {
                assertEquals(3, invalidCapture(shadow, 0));
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                try (var callers = TestExecutor.cached()) {
                    var calls = java.util.stream.IntStream.rangeClosed(1, 20)
                            .mapToObj(request -> callers.submit(() -> invalidCapture(shadow, request))).toList();
                    for (var call : calls) {
                        assertEquals(3, call.get(2, TimeUnit.SECONDS));
                    }
                }
                assertEquals(17, shadow.outcomeCount(COLLECTION_FAILED));
                assertEquals(17, shadow.outstandingReportCount());
                assertEquals(16, shadow.reportQueueDepth());
                assertEquals(4, shadow.samplingDecisionCount(Shadow.SamplingDecision.REPORT_CAPACITY_SKIP));
                assertEquals(0, shadow.collectionFailureCount());
            } finally {
                release.countDown();
            }
            var unique = new HashSet<String>();
            for (int i = 0; i < 17; i++) {
                assertTrue(unique.add(next().operation()));
            }
            shadow.close();
            assertEquals(0, shadow.outstandingReportCount());
            assertEquals(17, shadow.reportDeliveryCount());
            assertEquals(4, shadow.reportDelivery().lostReports());
            assertNull(reports.poll());
        }
    }

    @Test
    void closeDrainsARequestAdmittedBeforeItsBaselineReturned() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Shadow shadow = new Shadow(reportSettings(1, Duration.ofSeconds(2)),
                ValueComparator.DEEP_EQUALS, reports::add);
             var callers = TestExecutor.cached()) {
            var call = callers.submit(() -> shadow.compare("admitted", 7, (input, trace) -> {
                entered.countDown();
                assertTrue(release.await(4, TimeUnit.SECONDS));
                return input;
            }, (input, trace) -> { throw new AssertionError("candidate ran"); }));
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                var close = callers.submit(shadow::close);
                while (shadow.currentSampleRate() != 0) {
                    Thread.sleep(1);
                }
                assertFalse(close.isDone());
                release.countDown();
                assertEquals(7, call.get(2, TimeUnit.SECONDS));
                close.get(2, TimeUnit.SECONDS);
                assertEquals(CLOSED, next().status());
                assertEquals(1, shadow.reportDeliveryCount());
                assertEquals(0, shadow.reportDrainTimeoutCount());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void drainDeadlineStopsTheReportWorkerAndCountsEveryUndeliveredReport() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        try (Shadow shadow = new Shadow(reportSettings(2, Duration.ofMillis(20)), ValueComparator.DEEP_EQUALS, report -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            assertTrue(release.await(4, TimeUnit.SECONDS));
            reports.add(report);
        })) {
            try {
                invalidCapture(shadow, 1);
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                invalidCapture(shadow, 2);
                shadow.close();
                assertEquals(1, shadow.reportDrainTimeoutCount());
                assertEquals(0, shadow.outstandingReportCount());
                assertEquals(2, shadow.reportDelivery().undeliveredAtShutdown());
                assertEquals(0, shadow.reportDelivery().lostReports());
                assertEquals(0, shadow.collectorFailureCount());
                assertEquals(0, shadow.reportDeliveryCount());
                worker.get().join(2_000);
                assertFalse(worker.get().isAlive());
            } finally {
                release.countDown();
            }
            assertNull(reports.poll());
        }
    }

    @Test
    void closeReturnsWhenTheCollectorIgnoresInterruption() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        try (Shadow shadow = new Shadow(reportSettings(3, Duration.ofMillis(20)), ValueComparator.DEEP_EQUALS, report -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException ignored) {
                    // Simulates a collector that never honors interruption.
                }
            }
            reports.add(report);
        })) {
            try {
                invalidCapture(shadow, 1);
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                invalidCapture(shadow, 2);
                invalidCapture(shadow, 3);
                assertTimeoutPreemptively(Duration.ofSeconds(3), shadow::close);
                assertTrue(worker.get().isAlive());
                assertTrue(worker.get().isDaemon());
                assertEquals(1, shadow.outstandingReportCount());
                assertEquals(3, shadow.reportDelivery().undeliveredAtShutdown());
            } finally {
                release.countDown();
            }
            assertEquals("invalid-1", next().operation());
            worker.get().join(2_000);
            assertFalse(worker.get().isAlive());
            assertNull(reports.poll());
            assertEquals(0, shadow.outstandingReportCount());
            assertEquals(1, shadow.reportDeliveryCount());
            assertEquals(3, shadow.reportDelivery().undeliveredAtShutdown());
        }
    }

    @Test
    void baselineReturningAfterTheDrainDeadlineKeepsItsResultAndReleasesItsReservation() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (Shadow shadow = new Shadow(reportSettings(1, Duration.ofMillis(20)), ValueComparator.DEEP_EQUALS, reports::add);
             var callers = TestExecutor.cached()) {
            var call = callers.submit(() -> shadow.compare("late", 7, (input, trace) -> {
                entered.countDown();
                assertTrue(release.await(4, TimeUnit.SECONDS));
                return input;
            }, (input, trace) -> { throw new AssertionError("candidate ran"); }));
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                shadow.close();
                assertEquals(1, shadow.reportDelivery().undeliveredAtShutdown());
            } finally {
                release.countDown();
            }
            assertEquals(7, call.get(2, TimeUnit.SECONDS));
            assertEquals(0, shadow.outstandingReportCount());
            assertEquals(0, shadow.reportDeliveryCount());
            assertEquals(1, shadow.reportDelivery().undeliveredAtShutdown());
            assertNull(reports.poll());
        }
    }

    @Test
    void everyReportIsCountedOnceWhenTheDrainDeadlineRacesWithDelivery() throws Exception {
        for (int round = 0; round < 40; round++) {
            var delivered = new AtomicInteger();
            var shadow = new Shadow(reportSettings(16, Duration.ofMillis(round % 8)), ValueComparator.DEEP_EQUALS,
                    report -> {
                        Thread.sleep(1);
                        delivered.incrementAndGet();
                    });
            for (int i = 0; i < 12; i++) {
                invalidCapture(shadow, i);
            }
            shadow.close();
            assertEquals(12, shadow.reportDeliveryCount() + shadow.collectorFailureCount()
                    + shadow.reportDelivery().undeliveredAtShutdown());
            assertEquals(delivered.get(), shadow.reportDeliveryCount());
            assertEquals(0, shadow.outstandingReportCount());
        }
    }

    @Test
    void interruptedCloseStopsTheReportWorkerAndKeepsTheInterrupt() throws Exception {
        var entered = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        try (Shadow shadow = new Shadow(reportSettings(2, Duration.ofSeconds(30)), ValueComparator.DEEP_EQUALS, report -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            new CountDownLatch(1).await();
        })) {
            invalidCapture(shadow, 1);
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            invalidCapture(shadow, 2);
            Thread.currentThread().interrupt();
            shadow.close();
            assertTrue(Thread.interrupted());
            assertEquals(2, shadow.reportDelivery().undeliveredAtShutdown());
            assertEquals(0, shadow.reportDrainTimeoutCount());
            worker.get().join(2_000);
            assertFalse(worker.get().isAlive());
        }
    }

    @Test
    void failingBaselineAndCollectorBothReturnTheirReservation() throws Exception {
        var baselineFailure = new IOException("baseline");
        try (Shadow shadow = new Shadow(reportSettings(1, Duration.ofSeconds(2)), ValueComparator.DEEP_EQUALS, report -> {
            if (report.operation().equals("collector failure")) {
                throw new IOException("collector");
            }
            reports.add(report);
        })) {
            assertSame(baselineFailure, assertThrows(IOException.class, () -> shadow.compare("baseline failure", 3,
                    (input, trace) -> { throw baselineFailure; }, (input, trace) -> input)));
            assertEquals(0, shadow.outstandingReportCount());
            assertEquals(1, shadow.sampledBaselineFailureCount());
            successfulCall(shadow, "collector failure");
            while (shadow.outstandingReportCount() != 0) {
                Thread.sleep(1);
            }
            assertEquals(1, shadow.collectorFailureCount());
            successfulCall(shadow, "recovered");
            assertEquals("recovered", next().operation());
            assertEquals(0, shadow.samplingDecisionCount(Shadow.SamplingDecision.REPORT_CAPACITY_SKIP));
        }
    }

    @Test
    void blockedCollectorKeepsComparedMismatchTimeoutAndSaturationReports() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var time = new AtomicLong();
        var settings = reportSettings(8, Duration.ofSeconds(2));
        try (var shadow = new Shadow(settings, ValueComparator.DEEP_EQUALS, report -> {
            entered.countDown();
            assertTrue(resume.await(4, TimeUnit.SECONDS));
            reports.add(report);
        }, time::get, () -> 0)) {
            try {
                successfulCall(shadow, "match");
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                int mismatch = shadow.compare("mismatch", 1, (input, trace) -> input, (input, trace) -> 2);
                assertEquals(1, mismatch);
                while (shadow.outcomeCount(COMPARED) != 2) {
                    Thread.sleep(1);
                }
                int timed = shadow.compare("running", 1, (input, trace) -> input, (input, trace) -> {
                    running.countDown();
                    assertTrue(release.await(4, TimeUnit.SECONDS));
                    return input;
                });
                assertEquals(1, timed);
                assertTrue(running.await(2, TimeUnit.SECONDS));
                successfulCall(shadow, "queued");
                successfulCall(shadow, "saturated");
                assertEquals(1, shadow.outcomeCount(SATURATED));
                time.set(settings.timeout().toNanos());
                release.countDown();
                while (shadow.reportQueueDepth() != 4) {
                    Thread.sleep(1);
                }
                assertEquals(2, shadow.outcomeCount(TIMED_OUT));
                assertEquals(5, shadow.outstandingReportCount());
                assertEquals(4, shadow.reportQueueDepth());
            } finally {
                release.countDown();
                resume.countDown();
            }
            var actual = new HashMap<String, Report>();
            for (int i = 0; i < 5; i++) {
                Report report = next();
                assertNull(actual.put(report.operation(), report));
            }
            assertEquals(Report.Verdict.MATCH, actual.get("match").finalCheck().value());
            assertEquals(Report.Verdict.MISMATCH, actual.get("mismatch").finalCheck().value());
            assertEquals(SATURATED, actual.get("saturated").status());
            assertEquals(TIMED_OUT, actual.get("running").status());
            assertEquals(TIMED_OUT, actual.get("queued").status());
            shadow.close();
            assertEquals(5, shadow.reportDeliveryCount());
            assertEquals(0, shadow.outstandingReportCount());
        }
    }

    private static ShadowSettings reportSettings(int capacity, Duration drainTimeout) {
        return new ShadowSettings(true, 1, Duration.ofSeconds(5), 1, 1, 1, VALUE, Map.of("step", VALUE),
                capacity, drainTimeout);
    }

    private static int invalidCapture(Shadow shadow, int id) {
        return shadow.compare("invalid-" + id, 3, (input, trace) -> trace.step("step", "", () -> input),
                (input, trace) -> { throw new AssertionError("candidate ran"); });
    }

    @Test
    void expiredQueuedBodyDoesNotStartEvenBeforeDeadlineThreadRuns() throws Exception {
        AtomicLong time = new AtomicLong();
        AtomicBoolean queuedRan = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Duration timeout = Duration.ofSeconds(20);
        try (Shadow shadow = new Shadow(settings(true, 1, 1, 1, timeout, 100),
                ValueComparator.DEEP_EQUALS, reports::add, time::get, () -> 0)) {
            blockedCall(shadow, "running", entered, release, new CountDownLatch(1));
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            shadow.compare("queued", 1, (input, trace) -> input, (input, trace) -> {
                queuedRan.set(true);
                return input;
            });
            time.set(timeout.toNanos());
            release.countDown();
            Report running = next();
            Report queued = next();
            assertEquals("running", running.operation());
            assertTrue(running.candidateStarted());
            assertEquals("queued", queued.operation());
            assertFalse(queued.candidateStarted());
            assertEquals(timeout.toNanos(), queued.queueNanos());
            assertEquals(TIMED_OUT, running.status());
            assertEquals(TIMED_OUT, queued.status());
            assertFalse(queuedRan.get());
            assertEquals(2, shadow.outcomeCount(TIMED_OUT));
            assertEquals(0, shadow.outcomeCount(COMPARED));
        } finally {
            release.countDown();
        }
    }

    @Test
    void timeoutInterruptsRunningBodyAndLateCompletionCannotFreeItsSlotOrReportAgain() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicInteger queuedRuns = new AtomicInteger();
        try (Shadow shadow = shadow(1, 1, Duration.ofSeconds(1))) {
            blockedCall(shadow, "running", entered, release, interrupted);
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            shadow.compare("queued", 1, (input, trace) -> input,
                    (input, trace) -> queuedRuns.incrementAndGet());
            successfulCall(shadow, "first overflow");
            assertEquals(SATURATED, next().status());

            Report running = next();
            Report queued = next();
            assertEquals("running", running.operation());
            assertEquals(TIMED_OUT, running.status());
            assertTrue(running.candidateStarted());
            assertEquals("queued", queued.operation());
            assertEquals(TIMED_OUT, queued.status());
            assertFalse(queued.candidateStarted());
            assertTrue(interrupted.await(4, TimeUnit.SECONDS));
            assertEquals(0, queuedRuns.get());

            successfulCall(shadow, "marker");
            successfulCall(shadow, "second overflow");
            assertEquals("second overflow", next().operation());
            assertEquals(2, shadow.outcomeCount(SATURATED));
            assertEquals(0, shadow.outcomeCount(COMPARED));
            release.countDown();
            assertEquals("marker", next().operation());
            assertEquals(1, shadow.outcomeCount(COMPARED));
            assertEquals(2, shadow.outcomeCount(TIMED_OUT));
            assertNull(reports.poll());
        } finally {
            release.countDown();
        }
    }

    @Test
    void completedComparisonAlarmDoesNotExpireTheNextComparisonEarly() throws Exception {
        Duration timeout = Duration.ofMillis(400);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        try (Shadow shadow = shadow(1, 1, timeout)) {
            successfulCall(shadow, "completed");
            assertEquals(COMPARED, next().status());
            Thread.sleep(150);

            long submitted = System.nanoTime();
            blockedCall(shadow, "later", entered, release, interrupted);
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            Report expired = next();
            assertEquals("later", expired.operation());
            assertEquals(TIMED_OUT, expired.status());
            assertTrue(System.nanoTime() - submitted >= timeout.toNanos());
            assertTrue(interrupted.await(4, TimeUnit.SECONDS));
            assertNull(reports.poll());
        } finally {
            release.countDown();
        }
    }

    @Test
    void concurrentRequestsHaveTheirOwnStepResultsAndCandidateWorkerLimit() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch candidatesEntered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try (Shadow shadow = shadow(2, 2, Duration.ofSeconds(5));
             var callers = TestExecutor.cached()) {
            var alpha = callers.submit(() -> isolatedCall(shadow, "alpha", active, peak, candidatesEntered, release));
            var beta = callers.submit(() -> isolatedCall(shadow, "beta", active, peak, candidatesEntered, release));
            try {
                assertEquals("alpha", alpha.get(4, TimeUnit.SECONDS));
                assertEquals("beta", beta.get(4, TimeUnit.SECONDS));
                assertTrue(candidatesEntered.await(4, TimeUnit.SECONDS));
                assertEquals(2, peak.get());
            } finally {
                release.countDown();
            }
            Report first = next();
            Report second = next();
            assertNotEquals(first.operation(), second.operation());
            for (Report report : new Report[] {first, second}) {
                assertEquals(COMPARED, report.status());
                assertEquals(Report.Verdict.MATCH, report.finalCheck().value());
                assertEquals(Report.Verdict.MATCH, report.steps().get(0).value());
                assertEquals("same-key", report.steps().get(0).key().repeatKey());
            }
        }
    }

    @Test
    void closeCancelsRunningAndQueuedCandidatesAndStillAllowsPrimaryCalls() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        try (Shadow shadow = shadow(1, 1, Duration.ofSeconds(5))) {
            blockedCall(shadow, "running", entered, release, interrupted);
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            successfulCall(shadow, "queued");
            shadow.close();
            assertTrue(interrupted.await(4, TimeUnit.SECONDS));
            assertEquals(CLOSED, next().status());
            assertEquals(CLOSED, next().status());
            assertEquals(1, shadow.<Integer, Integer, RuntimeException>compare("after close", 1, (input, trace) -> input,
                    (input, trace) -> { throw new AssertionError("candidate ran"); }));
            assertEquals(0, shadow.outcomeCount(COMPARED));
        } finally {
            release.countDown();
        }
    }

    private static String isolatedCall(Shadow shadow, String request, AtomicInteger active, AtomicInteger peak,
                                       CountDownLatch entered, CountDownLatch release) throws Exception {
        return shadow.compare(request, request, (input, trace) -> trace.step("step", "same-key", () -> input),
                (input, trace) -> {
                    peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                    entered.countDown();
                    try {
                        assertTrue(release.await(4, TimeUnit.SECONDS));
                        return trace.step("step", "same-key", () -> input);
                    } finally {
                        active.decrementAndGet();
                    }
                });
    }

    private static void blockedCall(Shadow shadow, String name, CountDownLatch entered, CountDownLatch release,
                                    CountDownLatch interrupted) {
        assertEquals(1, shadow.<Integer, Integer, RuntimeException>compare(name, 1, (input, trace) -> input, (input, trace) -> {
            entered.countDown();
            for (;;) {
                try {
                    release.await();
                    return input;
                } catch (InterruptedException ignored) {
                    interrupted.countDown();
                }
            }
        }));
    }

    private static void successfulCall(Shadow shadow, String name) {
        assertEquals(1, shadow.<Integer, Integer, RuntimeException>compare(name, 1, (input, trace) -> input, (input, trace) -> input));
    }

    private Shadow shadow(int workers, int queue, Duration timeout) {
        return new Shadow(settings(true, 1, workers, queue, timeout, 100), ValueComparator.DEEP_EQUALS, reports::add);
    }

    private static ShadowSettings settings(boolean enabled, double rate, int workers, int queue, Duration timeout,
                                           int maxSteps) {
        return new ShadowSettings(enabled, rate, timeout, workers, queue, maxSteps, VALUE, Map.of("step", VALUE));
    }

    private Report next() throws InterruptedException {
        Report report = reports.poll(5, TimeUnit.SECONDS);
        assertNotNull(report);
        return report;
    }
}
