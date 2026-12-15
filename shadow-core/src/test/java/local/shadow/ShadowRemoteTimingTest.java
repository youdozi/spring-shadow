package local.shadow;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import local.shadow.Report.Key;
import local.shadow.Report.Status;
import local.shadow.Report.Timing;
import local.shadow.Report.Verdict;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ShadowRemoteTimingTest {
    @Test
    void usesIndependentMonotonicDurationsAndKeepsHttpTimeSeparate() throws Exception {
        Policy time = new Policy(Mode.TIME, Duration.ofNanos(10), 0.20);
        Policy both = new Policy(Mode.BOTH, Duration.ofNanos(10), 0.20);
        ShadowSettings settings = new ShadowSettings(true, 1, Duration.ofSeconds(1), 1, 2, 10, both,
                Map.of("fixed", time));
        AtomicLong sourceClock = new AtomicLong(1000);
        AtomicLong targetClock = new AtomicLong(987654321);
        var reports = new LinkedBlockingQueue<Report>();
        var projection = new RemoteTrace.Projection() {
            @Override
            public void checkStep(Key key) {
                assertEquals(new Key("fixed", "a"), key);
            }

            @Override
            public Long value(Key key, Object value) {
                assertNull(key);
                return (Long) value;
            }
        };
        try (var source = new Shadow(settings, ValueComparator.DEEP_EQUALS, reports::add, sourceClock::get, () -> 0);
             var target = new Shadow(settings, ValueComparator.DEEP_EQUALS, ignored -> { }, targetClock::get, () -> 0)) {
            for (long candidateTime : new long[] {110, 120, 121}) {
                long result = source.compareRemote("fixed", 1L,
                        (value, trace) -> calculate(value, trace, sourceClock, 100),
                        (id, value) -> new RemoteTrace.Reply(target.captureRemote(value,
                                (input, trace) -> calculate(input, trace, targetClock, candidateTime), projection),
                                null, 300L), projection);
                assertEquals(1L, result);
                Report report = reports.poll(2, TimeUnit.SECONDS);
                assertNotNull(report);
                assertEquals(Status.COMPARED, report.status());
                assertEquals(0L, report.queueNanos());
                assertEquals(300L, report.httpNanos());
                assertEquals(new Timing(100, candidateTime), report.finalCheck().timing());
                var step = report.steps().getFirst();
                assertEquals(new Timing(100, candidateTime), step.timing());
                assertEquals(Verdict.DISABLED, step.value());
                Verdict expected = candidateTime == 121 ? Verdict.REGRESSION : Verdict.WITHIN_TOLERANCE;
                assertEquals(expected, report.finalCheck().time());
                assertEquals(expected, step.time());
            }
        }
    }

    private static long calculate(long input, Trace trace, AtomicLong clock, long elapsed) {
        trace.step("fixed", "a", () -> clock.addAndGet(elapsed));
        return input;
    }
}
