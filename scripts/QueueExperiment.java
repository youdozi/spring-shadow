import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntToLongFunction;
import local.shadow.AdaptiveSampling;
import local.shadow.CandidateExecution;
import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.Report;
import local.shadow.Shadow;
import local.shadow.ShadowSettings;
import local.shadow.ValueComparator;

/** Offers the same synthetic load at the same time to several engine configurations and counts valid comparisons. */
class QueueExperiment {
    private static final long MS = 1_000_000L;
    private static final Random RANDOM = new Random(42);

    record Variant(String name, int queue, boolean adaptive) {
    }

    private static final String BUILD = System.getProperty("build");
    private static final List<Variant> VARIANTS = List.of(new Variant(BUILD + "-fixed", 32, false),
            new Variant(BUILD + "-adaptive", 32, true));

    static final class Lane {
        final Variant variant;
        final Shadow shadow;
        final LongAdder[] status = new LongAdder[Report.Status.values().length];
        final LongAdder[] validBySecond;
        final long[] original;
        volatile boolean counting;
        volatile long start;

        Lane(Variant variant, int deadline, int calls, int seconds) {
            this.variant = variant;
            original = new long[calls];
            Arrays.setAll(status, index -> new LongAdder());
            validBySecond = new LongAdder[seconds + 2];
            Arrays.setAll(validBySecond, index -> new LongAdder());
            var settings = new ShadowSettings(true, 1, Duration.ofMillis(deadline), 2, variant.queue, 4,
                    new Policy(Mode.VALUE, Duration.ZERO, 0), Map.of());
            shadow = variant.adaptive
                    ? new Shadow(settings, ValueComparator.DEEP_EQUALS, this::collect, true, null,
                            new AdaptiveSampling(true, 1), null, Set.of(), null, false, Map.of(),
                            new AdaptiveSampling.Feedback(0.01, 1.0, 0.01))
                    : new Shadow(settings, ValueComparator.DEEP_EQUALS, this::collect);
        }

        void collect(Report report) {
            if (counting) {
                status[report.status().ordinal()].increment();
                if (report.status() == Report.Status.COMPARED) {
                    validBySecond[(int) Math.min(validBySecond.length - 1, (System.nanoTime() - start) / 1_000_000_000L)]
                            .increment();
                }
            }
        }

        void drain() throws InterruptedException {
            long limit = System.nanoTime() + 5_000 * MS;
            while (shadow.outstandingReportCount() != 0 && System.nanoTime() < limit) {
                Thread.sleep(2);
            }
            if (shadow.outstandingReportCount() != 0) {
                throw new IllegalStateException("Reports did not drain");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        int seconds = Integer.parseInt(args[1]);
        int repeat = Integer.parseInt(args[2]);
        var variants = VARIANTS;
        if (mode.equals("matrix")) {
            for (int deadline : ints("deadlines", "100,250")) {
                for (int candidate : ints("candidates", "10,20,30,40")) {
                    for (int burst : ints("bursts", "1,12,24,30")) {
                        for (int run = 1; run <= repeat; run++) {
                            exercise("matrix", variants, deadline, Integer.getInteger("rate", 120), burst, seconds, run,
                                    second -> candidate * MS, candidate);
                        }
                    }
                }
            }
        } else if (mode.equals("stale")) {
            // Every candidate outlives the deadline for the first half, then becomes fast again.
            for (int deadline : ints("deadlines", "100,250")) {
                for (int run = 1; run <= repeat; run++) {
                    exercise("stale", variants, deadline, 120, 1, seconds, run,
                            second -> (second < seconds / 2 ? 2L * deadline : 10) * MS, 10);
                }
            }
        } else {
            // Run times vary by a factor of ten around the same mean.
            for (int deadline : ints("deadlines", "100,250")) {
                for (int candidate : ints("candidates", "10,20")) {
                    for (int burst : ints("bursts", "1,24")) {
                        for (int run = 1; run <= repeat; run++) {
                            exercise("varied", variants, deadline, 120, burst, seconds, run,
                                    second -> (long) (candidate * MS * (RANDOM.nextInt(5) == 0 ? 3.4 : 0.4)),
                                    candidate);
                        }
                    }
                }
            }
        }
    }

    private static int[] ints(String name, String fallback) {
        return Arrays.stream(System.getProperty(name, fallback).split(",")).mapToInt(Integer::parseInt).toArray();
    }

    private static void exercise(String mode, List<Variant> variants, int deadline, int rate, int burst, int seconds,
                                 int run, IntToLongFunction service, int candidate) throws Exception {
        var lanes = new ArrayList<Lane>();
        int calls = seconds * rate / burst * burst;
        for (Variant variant : variants) {
            lanes.add(new Lane(variant, deadline, calls, seconds));
        }
        int warmup = 2 * rate / burst * burst;
        for (Lane lane : lanes) {
            lane.start = System.nanoTime();
        }
        offer(lanes, warmup, rate, burst, () -> service.applyAsLong(seconds), false);
        for (Lane lane : lanes) {
            lane.drain();
        }
        long start = System.nanoTime() + 20 * MS;
        for (Lane lane : lanes) {
            lane.start = start;
            lane.counting = true;
        }
        long late = offer(lanes, calls, rate, burst,
                () -> service.applyAsLong((int) ((System.nanoTime() - start) / 1_000_000_000L)), true);
        for (Lane lane : lanes) {
            lane.drain();
            var line = new StringBuilder("{\"mode\":\"%s\",\"variant\":\"%s\",\"deadline_ms\":%d,\"candidate_ms\":%d,\"rate\":%d,\"burst\":%d,\"run\":%d,\"calls\":%d"
                    .formatted(mode, lane.variant.name, deadline, candidate, rate, burst, run, calls));
            long valid = lane.status[Report.Status.COMPARED.ordinal()].sum();
            line.append(",\"valid\":%d,\"valid_percent\":%.2f".formatted(valid, 100.0 * valid / calls));
            for (var status : Report.Status.values()) {
                long count = lane.status[status.ordinal()].sum();
                if (count != 0 && status != Report.Status.COMPARED) {
                    line.append(",\"%s\":%d".formatted(status, count));
                }
            }
            Arrays.sort(lane.original);
            line.append(",\"original_p50_ns\":%d,\"original_p95_ns\":%d,\"late_offers\":%d,\"valid_by_second\":%s}"
                    .formatted(lane.original[calls / 2], lane.original[calls * 95 / 100], late,
                            Arrays.stream(lane.validBySecond).map(item -> Long.toString(item.sum())).toList()));
            System.out.println(line);
            lane.shadow.close();
        }
    }

    interface Service {
        long nanos();
    }

    private static long offer(List<Lane> lanes, int calls, int rate, int burst, Service service, boolean measured) {
        long start = lanes.get(0).start;
        long late = 0;
        for (int index = 0; index < calls; index++) {
            long due = start + index / burst * (1_000_000_000L * burst / rate);
            for (long remaining; (remaining = due - System.nanoTime()) > 0; ) {
                if (remaining > 2 * MS) {
                    LockSupport.parkNanos(remaining - 2 * MS);
                } else {
                    Thread.onSpinWait();
                }
            }
            if (index % burst == 0 && System.nanoTime() - due > 5 * MS) {
                late++;
            }
            long nanos = service.nanos();
            for (int offset = 0; offset < lanes.size(); offset++) {
                Lane lane = lanes.get((index + offset) % lanes.size());
                long input = index;
                long before = System.nanoTime();
                lane.shadow.compare("quote", input, (value, trace) -> value * 3, (value, trace) -> {
                    long until = System.nanoTime() + nanos;
                    for (long rest; (rest = until - System.nanoTime()) > 0 && !Thread.currentThread().isInterrupted(); ) {
                        LockSupport.parkNanos(rest);
                    }
                    return value * 3;
                });
                if (measured) {
                    lane.original[index] = System.nanoTime() - before;
                }
            }
        }
        return late;
    }
}
