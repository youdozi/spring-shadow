package local.shadow;

import static local.shadow.Report.Status.COMPARED;
import static local.shadow.Report.Status.REMOTE_CIRCUIT_OPEN;
import static local.shadow.Report.Status.SATURATED;
import static local.shadow.Shadow.SamplingDecision.ADAPTIVE_SKIP;
import static local.shadow.Shadow.SamplingDecision.FIXED_SKIP;
import static local.shadow.Shadow.SamplingDecision.SELECTED;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class AdaptiveSamplingTest {
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ZERO, 0);
    private static final AdaptiveSampling OPTIONS = new AdaptiveSampling(true, 1);
    private final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final AtomicLong clock = new AtomicLong();
    private final AtomicReference<Double> draw = new AtomicReference<>(0.0);

    @Test
    void adjustsBoundedProbabilityAfterErrorsAndRecoversOnObservedHealthyWindows() {
        var sampler = new AdaptiveSampler(settings(true, 0.8, 4), OPTIONS, new AdaptiveSampling.Feedback(0.2, 0.6, 0.1));
        assertEquals(0.6, sampler.rate());
        sampler.observe(0, false, true, 0.8);
        for (int second = 1; second <= 5; second++) {
            sampler.observe(TimeUnit.SECONDS.toNanos(second), false, true, 0.8);
        }
        assertEquals(0.2, sampler.rate());
        assertFalse(sampler.reserve(3, 0));
        assertEquals(0.05, sampler.probability(0.05));
        sampler.observe(TimeUnit.SECONDS.toNanos(6), false, false, 0.8);
        sampler.observe(TimeUnit.SECONDS.toNanos(7), false, null, 0.8);
        sampler.observe(TimeUnit.SECONDS.toNanos(8), false, false, 0.8);
        sampler.observe(TimeUnit.SECONDS.toNanos(9), false, false, 0.8);
        sampler.observe(TimeUnit.SECONDS.toNanos(10), false, null, 0.8);
        assertEquals(0.2, sampler.rate());
        sampler.observe(TimeUnit.SECONDS.toNanos(11), false, false, 0.8);
        sampler.observe(TimeUnit.SECONDS.toNanos(12), false, false, 0.8);
        sampler.observe(TimeUnit.SECONDS.toNanos(13), false, false, 0.8);
        sampler.observe(TimeUnit.SECONDS.toNanos(14), false, false, 0.8);
        assertEquals(0.248, sampler.rate(), 0.000001);
        assertEquals(1, sampler.increases());
    }

    @Test
    void queueGrowthUsesCompletedThroughputBeforeTheReservationGateFills() {
        var sampler = new AdaptiveSampler(settings(true, 1, 33), OPTIONS, new AdaptiveSampling.Feedback(0.05, 1, .02));
        for (int i = 0; i < 20; i++) {
            long now = TimeUnit.MILLISECONDS.toNanos(i * 10L);
            sampler.offer(now, 0, 0, 1, 1, 1);
            if (i < 10) {
                sampler.observe(now, false, false, 1);
            }
        }
        sampler.offer(TimeUnit.MILLISECONDS.toNanos(200), 8, 0, 1, 1, 1);
        assertEquals(.475, sampler.rate(), 0.000001);
        assertTrue(sampler.reserve(8, 0));
        sampler.release();
        for (int i = 0; i < 8; i++) {
            long now = TimeUnit.MILLISECONDS.toNanos(201 + i);
            sampler.offer(now, 8, 0, 1, 1, sampler.rate());
        }
        assertEquals(1, sampler.decreases());
        assertEquals(0, sampler.increases());
    }

    @Test
    void shortWindowCongestionAfterResetRetainsRecentDemandCapacityInsteadOfBlindCut() {
        var settings = new ShadowSettings(true, 1, Duration.ofMillis(100), 2, 32, 4, VALUE, Map.of());
        var sampler = new AdaptiveSampler(settings, new AdaptiveSampling(true, 3),
                new AdaptiveSampling.Feedback(0.05, 1, 0.02));
        long service = TimeUnit.MILLISECONDS.toNanos(25);
        // Establish 120 req/s demand and 25 ms service time across a 250 ms window (theoretical capacity 80/120 = 2/3).
        for (int i = 0; i < 30; i++) {
            long now = i * 1_000_000_000L / 120;
            sampler.completed(now, service);
            sampler.offer(now, 0, 0, 1, 1, 1);
            sampler.observe(now, false, false, 1);
        }
        // First pressure at 250 ms establishes recent demand and clamps to capacity * 0.96 (~0.64).
        long tReset = TimeUnit.MILLISECONDS.toNanos(250);
        sampler.completed(tReset, service);
        sampler.offer(tReset, 4, 0, 1, 1, 1);
        double steady = sampler.rate();
        assertEquals(0.64, steady, 0.01);
        // Advance past PRESSURE_INTERVAL (250 ms) with low queue so hadPressure resets to false at t=500 ms.
        for (int i = 1; i <= 30; i++) {
            long now = tReset + i * 1_000_000_000L / 120;
            sampler.completed(now, service);
            sampler.offer(now, 1, 0, 1, 1, steady);
            sampler.observe(now, false, false, 1);
        }
        // Transient burst hits high watermark 50 ms after the window reset (< PRESSURE_INTERVAL / 2, hadPressure == false).
        long tBurst = TimeUnit.MILLISECONDS.toNanos(550);
        sampler.completed(tBurst, service);
        sampler.offer(tBurst, 4, 0, 1, 1, steady);
        // Must not slash by 0.75 (~0.48) when service time and recent demand still support ~0.64.
        assertEquals(steady, sampler.rate(), 0.01);
        assertTrue(sampler.rate() >= 0.62);
    }

    @Test
    void shortWindowDemandSpikeStillReducesAndStaleDemandFallsBackAfterThreeSeconds() {
        var settings = new ShadowSettings(true, 1, Duration.ofMillis(100), 2, 32, 4, VALUE, Map.of());
        var sampler = new AdaptiveSampler(settings, new AdaptiveSampling(true, 3),
                new AdaptiveSampling.Feedback(0.05, 1, 0.02));
        long service = TimeUnit.MILLISECONDS.toNanos(25);
        for (int i = 0; i < 30; i++) {
            long now = i * 1_000_000_000L / 120;
            sampler.completed(now, service);
            sampler.offer(now, 0, 0, 1, 1, 1);
            sampler.observe(now, false, false, 1);
        }
        long tReset = TimeUnit.MILLISECONDS.toNanos(250);
        sampler.completed(tReset, service);
        sampler.offer(tReset, 4, 0, 1, 1, 1);
        double steady = sampler.rate();
        // Advance past the 250 ms pressure window (t=500 ms) and one 1-second healthy window (t=1500 ms)
        // so windowStarted=1500 ms and hadPressure=false; then a 2x spike within 25 ms (6 offers in 25 ms = 240 req/s)
        // must immediately reduce below 0.40 (~0.32).
        long tHealthy = TimeUnit.MILLISECONDS.toNanos(1500);
        for (int i = 1; i <= 150; i++) {
            long now = tReset + i * 1_000_000_000L / 120;
            sampler.completed(now, service);
            sampler.offer(now, 1, 0, 1, 1, steady);
            sampler.observe(now, false, false, 1);
        }
        for (int i = 1; i <= 5; i++) {
            sampler.offer(tHealthy + TimeUnit.MILLISECONDS.toNanos(i * 4L), 1, 0, 1, 1, steady);
        }
        sampler.completed(tHealthy + TimeUnit.MILLISECONDS.toNanos(25), service);
        sampler.offer(tHealthy + TimeUnit.MILLISECONDS.toNanos(25), 4, 0, 1, 1, steady);
        assertTrue(sampler.rate() < 0.40, "Expected short-window spike to cut rate, got " + sampler.rate());
        // After >= 3 seconds without a full demand window, recentDemandPerNano expires and falls back to 0.75.
        long tStale = tHealthy + TimeUnit.MILLISECONDS.toNanos(3500);
        sampler.offer(tStale, 1, 0, 1, 1, sampler.rate());
        double beforeStale = sampler.rate();
        sampler.completed(tStale + TimeUnit.MILLISECONDS.toNanos(20), service);
        sampler.offer(tStale + TimeUnit.MILLISECONDS.toNanos(20), 4, 0, 1, 1, beforeStale);
        assertEquals(beforeStale * 0.75, sampler.rate(), 0.000001);
    }

    @Test
    void adaptiveRateExclusionsRemainDistinctFromFixedSamplingAndKeepOriginal() {
        var decisions = new AtomicReference<Shadow.SamplingObservation>();
        var comparison = new Shadow.Sampling(0.8, decisions::set);
        var feedback = new AdaptiveSampling.Feedback(0.1, 0.5, 0.02);
        try (var shadow = new Shadow(settings(true, 1, 4), ValueComparator.DEEP_EQUALS, reports::add,
                clock::get, draw::get, OPTIONS, feedback)) {
            draw.set(0.9);
            int fixed = shadow.compare("order", 1, comparison, (value, trace) -> value,
                    (value, trace) -> { throw new AssertionError("fixed skip"); });
            assertEquals(1, fixed);
            assertEquals(Shadow.Admission.FIXED_SKIP, decisions.get().admission());
            draw.set(0.6);
            int adaptive = shadow.compare("order", 2, comparison, (value, trace) -> value,
                    (value, trace) -> { throw new AssertionError("adaptive skip"); });
            assertEquals(2, adaptive);
            assertEquals(Shadow.Admission.ADAPTIVE_SKIP, decisions.get().admission());
            assertEquals(0.5, decisions.get().effectiveProbability());
            assertEquals(1, shadow.adaptiveRateExclusionCount());
            assertEquals(2, shadow.comparisonTargetCount());
            assertEquals(0, shadow.candidateSubmissionCount());
        }
    }

    @Test
    void admissionRecoversImmediatelyEvenWhenRecentRateIsZero() {
        var sampler = new AdaptiveSampler(settings(true, 1, 4), OPTIONS);
        assertEquals(1, sampler.rate());
        for (int request = 0; request < Long.SIZE; request++) {
            assertFalse(sampler.reserve(3, 0));
        }
        assertEquals(0, sampler.rate());
        assertEquals(Long.SIZE, sampler.decreases());
        assertTrue(sampler.reserve(2, 0));
        assertFalse(sampler.reserve(2, 0));
        sampler.release();
        assertTrue(sampler.reserve(2, 0));
        assertEquals(2, sampler.increases());
    }

    @Test
    void concurrentlyThinsAtQueueWatermarkAndPreservesBaselineAndWholeTrace() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var baselines = new AtomicInteger();
        try (var shadow = shadow(settings(true, 0.8, 1)); var callers = TestExecutor.fixed(4)) {
            shadow.compare("order", 1, (input, trace) -> trace.step("line", "item", () -> input), (input, trace) -> {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return trace.step("line", "item", () -> input + 1);
            });
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            shadow.compare("order", 2, (input, trace) -> input, (input, trace) -> input);
            draw.set(0.4);
            var skipped = callers.invokeAll(IntStream.range(0, 32).mapToObj(i -> (java.util.concurrent.Callable<Integer>) () -> {
                Thread caller = Thread.currentThread();
                return shadow.compare("order", i, (input, trace) -> {
                    assertSame(caller, Thread.currentThread());
                    baselines.incrementAndGet();
                    return trace.step("line", "item", () -> input);
                }, (input, trace) -> { throw new AssertionError("skipped candidate"); });
            }).toList());
            for (int i = 0; i < skipped.size(); i++) {
                assertEquals(i, skipped.get(i).get());
            }
            assertEquals(32, baselines.get());
            assertEquals(32, shadow.samplingDecisionCount(ADAPTIVE_SKIP));
            assertEquals(2, shadow.samplingDecisionCount(SELECTED));
            assertEquals(32, shadow.samplingAdjustmentCount(false));
            assertEquals(0, shadow.outcomeCount(SATURATED));
            draw.set(0.8);
            shadow.compare("order", 3, (input, trace) -> input, (input, trace) -> input);
            assertEquals(1, shadow.samplingDecisionCount(FIXED_SKIP));
            release.countDown();
            Report mismatch = takeReport();
            assertEquals(COMPARED, mismatch.status());
            assertEquals(Report.Verdict.MISMATCH, mismatch.finalCheck().value());
            assertEquals(Report.Verdict.MISMATCH, mismatch.steps().get(0).value());
            assertEquals(COMPARED, takeReport().status());
            assertEquals(0.4, shadow.currentSampleRate());
            var failure = new IOException("AS-IS");
            draw.set(0.0);
            assertSame(failure, assertThrows(IOException.class, () -> shadow.compare("order", 4,
                    (input, trace) -> { throw failure; }, (input, trace) -> input)));
            assertEquals(1, shadow.sampledBaselineFailureCount());
            assertEquals(3, shadow.samplingDecisionCount(SELECTED));
            shadow.compare("order", 5, (input, trace) -> input, (input, trace) -> input);
            assertEquals(COMPARED, takeReport().status());
            assertEquals(3, shadow.candidateSubmissionCount());
        } finally {
            release.countDown();
        }
    }

    @Test
    void ceilingZeroDisabledAndCeilingBelowFloorKeepLegacyBehaviour() {
        try (var off = shadow(settings(false, 1, 1)); var zero = shadow(settings(true, 0, 1))) {
            for (var shadow : new Shadow[]{off, zero}) {
                int result = shadow.compare("order", 1, (input, trace) -> input,
                        (input, trace) -> { throw new AssertionError("disabled candidate"); });
                assertEquals(1, result);
                assertEquals(0, shadow.currentSampleRate());
                assertEquals(0, shadow.samplingDecisionCount(SELECTED));
            }
            assertEquals(0, off.samplingDecisionCount(FIXED_SKIP));
            assertEquals(1, zero.samplingDecisionCount(FIXED_SKIP));
        }
        var sampler = new AdaptiveSampler(settings(true, 0.03, 1), new AdaptiveSampling(true, 10));
        assertTrue(sampler.reserve(0, 0));
        assertFalse(sampler.reserve(0, 0));
        assertTrue(sampler.rate() <= 0.03);
        assertThrows(IllegalArgumentException.class, () -> new AdaptiveSampling(true, 0));
    }

    @Test
    void circuitCanProbeDuringAReservationAndBlocksConcurrentRequest() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var probing = new AtomicBoolean();
        var sends = new AtomicInteger();
        RemoteTrace.Circuit circuit = new RemoteTrace.Circuit() {
            @Override public boolean bypassAdaptiveSampling() { return true; }
            @Override public boolean rejectAdmission() { return probing.get(); }
            @Override public RemoteTrace.Attempt acquire() {
                return probing.compareAndSet(false, true) ? health -> probing.set(false) : null;
            }
        };
        RemoteTrace.Projection projection = new RemoteTrace.Projection() {
            @Override public void checkStep(Report.Key key) { }
            @Override public Long value(Report.Key key, Object value) { return (Long) value; }
        };
        try (var shadow = shadow(settings(true, 1, 1)); var callers = TestExecutor.fixed(1)) {
            shadow.compare("order", 1, (input, trace) -> input, (input, trace) -> input);
            assertEquals(COMPARED, takeReport().status());
            var held = callers.submit(() -> shadow.compare("order", 2, (input, trace) -> {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return input;
            }, (input, trace) -> input));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            shadow.compare("order", 3, (input, trace) -> input, (input, trace) -> input);
            assertEquals(1, shadow.samplingDecisionCount(ADAPTIVE_SKIP));
            var probe = new CountDownLatch(1);
            var finishProbe = new CountDownLatch(1);
            RemoteTrace.TransportExchange<Long> exchange = (id, value, transmission) -> {
                transmission.begin(sends::incrementAndGet);
                probe.countDown();
                assertTrue(finishProbe.await(2, TimeUnit.SECONDS));
                var trace = new RemoteTrace(new RemoteTrace.Sample(VALUE, 1, value, null, true), Map.of());
                return new RemoteTrace.Reply(trace, null, 1L);
            };
            shadow.compareRemote("order", 4L, (input, trace) -> input, exchange, projection, null, circuit);
            assertTrue(probe.await(2, TimeUnit.SECONDS));
            shadow.compareRemote("order", 5L, (input, trace) -> input, exchange, projection, null, circuit);
            assertEquals(REMOTE_CIRCUIT_OPEN, takeReport().status());
            finishProbe.countDown();
            assertEquals(COMPARED, takeReport().status());
            assertEquals(1, sends.get());
            assertEquals(1, shadow.samplingDecisionCount(ADAPTIVE_SKIP));
            release.countDown();
            assertEquals(2, held.get());
            assertEquals(COMPARED, takeReport().status());
        } finally {
            release.countDown();
        }
    }

    private ShadowSettings settings(boolean enabled, double rate, int capacity) {
        return new ShadowSettings(enabled, rate, Duration.ofSeconds(20), 1, capacity, 4, VALUE,
                Map.of("line", VALUE));
    }

    private Shadow shadow(ShadowSettings settings) {
        return new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, clock::get, draw::get, OPTIONS);
    }

    private Report takeReport() throws InterruptedException {
        Report report = reports.poll(3, TimeUnit.SECONDS);
        assertNotNull(report);
        return report;
    }

}
