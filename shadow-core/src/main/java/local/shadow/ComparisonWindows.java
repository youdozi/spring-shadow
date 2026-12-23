package local.shadow;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Bounded in-memory evidence attributed to the time window in which each comparison was offered. */
@Internal
public final class ComparisonWindows {
    public static final String OTHER = "_other";
    public static final int SLICES = 4;

    @Internal
    public enum Count {
        OPPORTUNITIES, FIXED_SKIP, ADAPTIVE_RATE_SKIP, ADAPTIVE_QUEUE_SKIP, CAPACITY_SKIP, INVALID_RATE,
        BASELINE_ERROR, SKIPPED_BASELINE_ERROR, FAILED, BLOCKED, UNUSABLE, MATCH, MISMATCH, COLLECTOR_ERROR
    }

    @Internal
    public record Evidence(Map<Count, Long> counts, Map<Integer, Long> baseline, Map<Integer, Long> candidate,
                           List<Long> offeredBySlice, List<Long> validBySlice) {
        public Evidence {
            counts = Map.copyOf(counts);
            baseline = Map.copyOf(baseline);
            candidate = Map.copyOf(candidate);
            offeredBySlice = List.copyOf(offeredBySlice);
            validBySlice = List.copyOf(validBySlice);
        }
    }

    @Internal
    public record Window(long start, boolean complete, Map<String, Evidence> operations) {
        public Window {
            operations = Map.copyOf(operations);
        }
    }

    private final long width;
    private final long grace;
    private final Clock clock;
    private final long started;
    private final Set<String> operations;
    private final TreeMap<Long, Map<String, Accumulator>> windows = new TreeMap<>();
    private long frozenThrough = -1;

    public ComparisonWindows(Duration width, Duration grace, Clock clock, Set<String> operations) {
        this.width = width.toMillis();
        this.grace = grace.toMillis();
        if (this.width < 1000 || this.width > Duration.ofHours(1).toMillis()
                || this.grace < 0 || this.grace > this.width || operations.isEmpty() || operations.size() > 16
                || operations.stream().anyMatch(name -> !validOperation(name))) {
            throw new IllegalArgumentException("Invalid Shadow comparison window configuration");
        }
        this.clock = Objects.requireNonNull(clock);
        this.started = clock.millis();
        this.operations = Set.copyOf(operations);
    }

    /** Deployments and instances. They become directory names and Redis key parts. */
    public static boolean validName(String name) {
        return name != null && name.matches("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,79}");
    }

    /** Operation IDs also allow the default annotation ID, which is a class name, '#' and a method name. */
    public static boolean validOperation(String name) {
        return name != null && !OTHER.equals(name) && name.matches("[\\p{L}\\p{N}_$][\\p{L}\\p{N}_$.:#-]{0,255}");
    }

    synchronized Ticket open(String operation) {
        long now = clock.millis();
        long start = now - Math.floorMod(now, width);
        if (start <= frozenThrough) {
            return null;
        }
        windows.headMap(start - 3 * width, false).clear();
        var scopes = windows.computeIfAbsent(start, ignored -> new HashMap<>());
        String name = operation != null && operations.contains(operation) ? operation : OTHER;
        return new Ticket(scopes.computeIfAbsent(name, ignored -> new Accumulator()),
                (int) ((now - start) * SLICES / width), clock, start + width + grace);
    }

    public long latestClosedStart() {
        long settledThrough = clock.millis() - grace;
        return settledThrough - Math.floorMod(settledThrough, width) - width;
    }

    public boolean startedBefore(long windowStart) {
        return windowStart >= started;
    }

    /** Freezes one completed window. Pending observations at the deadline remain explicitly missing. */
    public Window freeze(long start) {
        Map<String, Accumulator> data;
        long latest = latestClosedStart();
        synchronized (this) {
            if (start > latest || start <= frozenThrough || start % width != 0) {
                throw new IllegalArgumentException("Comparison window is open or already frozen");
            }
            frozenThrough = start;
            data = windows.remove(start);
            windows.headMap(start).clear();
        }
        var scopes = new TreeMap<String, Evidence>();
        for (String name : operations) {
            scopes.put(name, evidence(data, name));
        }
        scopes.put(OTHER, evidence(data, OTHER));
        return new Window(start, startedBefore(start) && start >= latest - 3 * width, scopes);
    }

    private static Evidence evidence(Map<String, Accumulator> data, String name) {
        var scope = data == null ? null : data.get(name);
        return (scope == null ? new Accumulator() : scope).snapshot();
    }

    static final class Ticket {
        private final Accumulator data;
        private final int slice;
        private final Clock clock;
        private final long cutoff;

        Ticket(Accumulator data, int slice, Clock clock, long cutoff) {
            this.data = data;
            this.slice = slice;
            this.clock = clock;
            this.cutoff = cutoff;
            data.open(slice);
        }

        void end(Count count) {
            if (clock.millis() < cutoff) {
                data.increment(count);
            }
        }

        void report(Report report) {
            if (clock.millis() < cutoff) {
                data.report(report, slice);
            }
        }
    }

    private static final class Accumulator {
        private final Map<Count, Long> counts = new EnumMap<>(Count.class);
        private final Map<Integer, Long> baseline = new HashMap<>();
        private final Map<Integer, Long> candidate = new HashMap<>();
        private final long[] offered = new long[SLICES];
        private final long[] valid = new long[SLICES];

        synchronized void open(int slice) {
            increment(Count.OPPORTUNITIES);
            offered[slice]++;
        }

        synchronized void increment(Count count) {
            counts.merge(count, 1L, Long::sum);
        }

        synchronized void report(Report report, int slice) {
            if (report.status() != Report.Status.COMPARED) {
                increment(switch (report.status()) {
                    case SATURATED, REMOTE_CIRCUIT_OPEN, LOCAL_CIRCUIT_OPEN, CLOSED -> Count.BLOCKED;
                    default -> Count.FAILED;
                });
                return;
            }
            switch (CutoverReadiness.valueVerdict(report)) {
                case MATCH -> increment(Count.MATCH);
                case MISMATCH -> increment(Count.MISMATCH);
                default -> {
                    increment(Count.UNUSABLE);
                    return;
                }
            }
            valid[slice]++;
            var timing = report.finalCheck().timing();
            if (!report.externalReplay() && timing != null) {
                baseline.merge(TimingDistribution.bucket(timing.baselineNanos()), 1L, Long::sum);
                candidate.merge(TimingDistribution.bucket(timing.candidateNanos()), 1L, Long::sum);
            }
        }

        synchronized Evidence snapshot() {
            return new Evidence(counts, baseline, candidate, sliceList(offered), sliceList(valid));
        }
    }

    static List<Long> sliceList(long[] counts) {
        var values = new ArrayList<Long>(SLICES);
        for (long count : counts) {
            values.add(count);
        }
        return values;
    }
}
