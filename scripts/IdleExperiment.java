import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import local.shadow.AdaptiveSampling;
import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.Report;
import local.shadow.Shadow;
import local.shadow.ShadowSettings;
import local.shadow.ValueComparator;

/** Offers load below capacity: IdleExperiment SECONDS REPEATS CONDITION..., where CONDITION is deadline:candidate:period:burst.
 *  Adding :10@20 offers a second operation that takes 10 ms every 20 ms; its share is fast_percent.
 *  A candidate such as 300x60+10 takes 300 ms for 60% of the calls and 10 ms for the rest. Conditions run side by side. */
class IdleExperiment {
    record Condition(String text, int deadline, int slow, int percent, int fast, int period, int burst,
                     int otherMillis, int otherPeriod) {
        static Condition parse(String text) {
            String[] part = text.split(":");
            String[] mix = part[1].split("[x+]");
            String[] other = part.length > 4 ? part[4].split("@") : new String[] {"0", "0"};
            return new Condition(text, Integer.parseInt(part[0]), Integer.parseInt(mix[0]),
                    mix.length == 1 ? 100 : Integer.parseInt(mix[1]), mix.length == 1 ? 0 : Integer.parseInt(mix[2]),
                    Integer.parseInt(part[2]), Integer.parseInt(part[3]),
                    Integer.parseInt(other[0]), Integer.parseInt(other[1]));
        }
    }

    private static void sleep(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    private static void run(Condition condition, String sampler, int seconds, int run) throws Exception {
        var status = new LongAdder[Report.Status.values().length];
        java.util.Arrays.setAll(status, index -> new LongAdder());
        var unstarted = new LongAdder();
        var peak = new AtomicInteger();
        var settings = new ShadowSettings(true, 1, Duration.ofMillis(condition.deadline), 2, 32, 4,
                new Policy(Mode.VALUE, Duration.ZERO, 0), Map.of());
        var fast = new LongAdder();
        local.shadow.ReportCollector collector = report -> {
            if (report.operation().equals("fast")) {
                if (report.status() == Report.Status.COMPARED) {
                    fast.increment();
                }
                return;
            }
            status[report.status().ordinal()].increment();
            if (report.status() == Report.Status.TIMED_OUT && !report.candidateStarted()) {
                unstarted.increment();
            }
        };
        int calls = seconds * 1000 / condition.period * condition.burst;
        var random = new Random(7 + run);
        try (var shadow = sampler.equals("fixed") ? new Shadow(settings, ValueComparator.DEEP_EQUALS, collector)
                : new Shadow(settings, ValueComparator.DEEP_EQUALS, collector, true, null, new AdaptiveSampling(true, 1),
                        null, Set.of(), null, false, Map.of(), new AdaptiveSampling.Feedback(0.01, 1.0, 0.01))) {
            long start = System.nanoTime() + 20_000_000L;
            int others = condition.otherPeriod == 0 ? 0 : seconds * 1000 / condition.otherPeriod;
            var second = new Thread(() -> {
                for (int index = 0; index < others; index++) {
                    long due = start + (long) index * condition.otherPeriod * 1_000_000L;
                    for (long rest; (rest = due - System.nanoTime()) > 0; ) {
                        LockSupport.parkNanos(rest);
                    }
                    shadow.compare("fast", index, (input, trace) -> input * 3, (input, trace) -> {
                        sleep(condition.otherMillis);
                        return input * 3;
                    });
                }
            });
            second.start();
            for (int index = 0; index < calls; index++) {
                long due = start + (long) (index / condition.burst) * condition.period * 1_000_000L;
                for (long rest; (rest = due - System.nanoTime()) > 0; ) {
                    LockSupport.parkNanos(rest);
                }
                long millis = random.nextInt(100) < condition.percent ? condition.slow : condition.fast;
                    shadow.compare("quote", index, (input, trace) -> input * 3, (input, trace) -> {
                        sleep(millis);
                        return input * 3;
                    });
                peak.accumulateAndGet(shadow.candidateQueueDepth(), Math::max);
            }
            second.join();
            long limit = System.nanoTime() + 5_000_000_000L;
            while (shadow.outstandingReportCount() != 0 && System.nanoTime() < limit) {
                Thread.sleep(2);
            }
        }
        long valid = status[Report.Status.COMPARED.ordinal()].sum();
        System.out.printf("{\"build\":\"%s\",\"condition\":\"%s\",\"sampler\":\"%s\",\"run\":%d,\"calls\":%d,\"valid_percent\":%.2f,\"timed_out\":%d,\"unstarted\":%d,\"queue_peak\":%d,\"fast_percent\":%.2f}%n",
                System.getProperty("build"), condition.text, sampler, run, calls, 100.0 * valid / calls,
                status[Report.Status.TIMED_OUT.ordinal()].sum(), unstarted.sum(), peak.get(),
                condition.otherPeriod == 0 ? 100 : 100.0 * fast.sum() / (seconds * 1000 / condition.otherPeriod));
    }

    public static void main(String[] args) throws Exception {
        int seconds = Integer.parseInt(args[0]);
        int repeats = Integer.parseInt(args[1]);
        for (int run = 1; run <= repeats; run++) {
            List<Thread> threads = new ArrayList<>();
            for (int index = 2; index < args.length; index++) {
                var condition = Condition.parse(args[index]);
                for (String sampler : List.of("fixed", "adaptive")) {
                    int number = run;
                    var thread = new Thread(() -> {
                        try {
                            run(condition, sampler, seconds, number);
                        } catch (Exception failure) {
                            failure.printStackTrace();
                            System.exit(1);
                        }
                    });
                    threads.add(thread);
                    thread.start();
                }
            }
            for (Thread thread : threads) {
                thread.join();
            }
        }
    }
}
