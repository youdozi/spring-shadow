package local.shadow;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class RequestSamplingTest {
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ZERO, 0);

    @Test
    void appliesOneDrawToFinalAndStepsWithExactBoundaryAndGlobalCap() throws Exception {
        verify(1, 0.0, 0, false, 0);
        verify(1, 0.1, Math.nextDown(0.1), true, 1);
        verify(1, 0.1, 0.1, false, 1);
        verify(1, 0.5, Math.nextDown(0.5), true, 1);
        verify(1, 0.5, 0.5, false, 1);
        verify(1, 1.0, 1, true, 0);
        verify(0.4, 1.0, 0.4, false, 1);
        verify(0.4, 0.8, Math.nextDown(0.4), true, 1);
        verify(0.4, null, 0.4, false, 1);
        verify(0, 1.0, 0, false, 0);
    }

    @Test
    void invalidRatesProtectAsIsAndNeverDrawOrRunCandidate() {
        AtomicInteger baselines = new AtomicInteger();
        var original = new IllegalArgumentException("synthetic");
        try (Shadow shadow = new Shadow(settings(1), ValueComparator.DEEP_EQUALS, report -> fail("unexpected report"),
                System::nanoTime, () -> fail("unexpected draw"))) {
            for (double invalid : new double[]{-0.1, 1.1, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY}) {
                var observed = new AtomicReference<Shadow.SamplingObservation>();
                var sampling = new Shadow.Sampling(invalid, observed::set);
                assertSame(original, assertThrows(IllegalArgumentException.class, () ->
                        shadow.compare("order", 7, sampling, (input, trace) -> {
                            baselines.incrementAndGet();
                            throw original;
                        }, (input, trace) -> fail("unexpected candidate"))));
                assertEquals(new Shadow.SamplingObservation(invalid, 0, Shadow.Admission.INVALID_RATE), observed.get());
            }
            assertEquals(5, baselines.get());
            assertEquals(5, shadow.samplingDecisionCount(Shadow.SamplingDecision.FIXED_SKIP));
        }
    }

    private static void verify(double ceiling, Double rate, double draw, boolean selected, int expectedDraws)
            throws Exception {
        for (boolean remote : new boolean[]{false, true}) {
            var reports = new LinkedBlockingQueue<Report>();
            var decisions = new LinkedBlockingQueue<Shadow.SamplingObservation>();
            var sampling = new Shadow.Sampling(rate, decisions::add);
            var draws = new AtomicInteger();
            var calls = new AtomicInteger();
            try (var shadow = new Shadow(settings(ceiling), ValueComparator.DEEP_EQUALS, reports::add,
                    System::nanoTime, () -> {
                        draws.incrementAndGet();
                        return draw;
                    });
                 var target = new Shadow(settings(0), ValueComparator.DEEP_EQUALS, report -> fail("unexpected target report"),
                         System::nanoTime, () -> fail("unexpected target draw"))) {
                Shadow.Operation<Integer, Integer, RuntimeException> source = (input, trace) ->
                        trace.step("line", "synthetic", () -> {
                            calls.incrementAndGet();
                            return input;
                        });
                RemoteTrace.Projection projection = new RemoteTrace.Projection() {
                    @Override
                    public void checkStep(Report.Key key) {}

                    @Override
                    public Long value(Report.Key key, Object value) {
                        return ((Integer) value).longValue();
                    }
                };
                int result = remote ? shadow.compareRemote("order", 7, sampling, source,
                        (id, input, transmission) -> new RemoteTrace.Reply(
                                target.captureRemote(input, source, projection), null, null), projection, null, null)
                        : shadow.compare("order", 7, sampling, source, source);
                assertEquals(7, result);
                var decision = decisions.remove();
                assertEquals(rate, decision.requestedRate());
                assertEquals(rate == null ? ceiling : Math.min(ceiling, rate), decision.effectiveProbability());
                assertEquals(selected, decision.selected());
                assertEquals(expectedDraws, draws.get());
                assertTrue(decisions.isEmpty());
                if (selected) {
                    Report report = reports.poll(3, TimeUnit.SECONDS);
                    assertNotNull(report);
                    assertEquals(Report.Status.COMPARED, report.status());
                    assertEquals(Report.Verdict.MATCH, report.finalCheck().value());
                    assertEquals(1, report.steps().size());
                    assertEquals(Report.Verdict.MATCH, report.steps().getFirst().value());
                } else {
                    assertEquals(0, shadow.candidateSubmissionCount());
                    assertTrue(reports.isEmpty());
                }
                assertEquals(selected ? 2 : 1, calls.get());
            }
        }
    }

    private static ShadowSettings settings(double rate) {
        return new ShadowSettings(true, rate, Duration.ofSeconds(2), 1, 4, 4, VALUE, Map.of("line", VALUE));
    }
}
