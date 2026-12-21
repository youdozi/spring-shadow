import com.sun.net.httpserver.HttpServer;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongUnaryOperator;
import local.shadow.AdaptiveSampling;
import local.shadow.CandidateExecution;
import local.shadow.CutoverReadiness;
import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.RemoteTrace;
import local.shadow.Report;
import local.shadow.Shadow;
import local.shadow.ShadowSettings;
import local.shadow.ValueComparator;

/** Loopback-only soak of the core request path with synthetic data. */
class ShadowSoak {
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ZERO, 0);
    private static final Duration DEADLINE = Duration.ofMillis(100);
    private static final RemoteTrace.Projection LONGS = new RemoteTrace.Projection() {
        public void checkStep(Report.Key key) {
            throw new IllegalArgumentException("Unexpected step");
        }

        public Long value(Report.Key key, Object value) {
            return (Long) value;
        }
    };

    public static void main(String[] args) throws Exception {
        int seconds = args.length == 0 ? 3600 : Integer.parseInt(args[0]);
        int rate = args.length < 2 ? 100 : Integer.parseInt(args[1]);
        if (seconds < 1 || seconds > 86_400 || rate < 1 || rate > 1000) {
            throw new IllegalArgumentException("Use 1–86400 seconds and 1–1000 requests/s per variant");
        }
        if (args.length == 3 && args[2].equals("independent")) {
            String core = Shadow.class.getProtectionDomain().getCodeSource().getLocation().toString();
            String starter = "";
            if (Boolean.getBoolean("shadow.public.starter")) {
                Class<?> configuration = Class.forName("local.shadow.boot.ReadinessWindowAutoConfiguration", false,
                        ShadowSoak.class.getClassLoader());
                starter = configuration.getProtectionDomain().getCodeSource().getLocation().toString();
            }
            System.out.printf("{\"core_code_source\":\"%s\",\"starter_code_source\":\"%s\"}%n", core, starter);
            independentExercise(9, rate, false);
            System.gc();
            Thread.sleep(300);
            independentExercise(seconds, rate, true);
            return;
        }
        if (args.length == 3 && Set.of("adaptive", "capacity").contains(args[2])) {
            adaptiveExercise(seconds, rate, args[2].equals("capacity"));
            return;
        }
        if (args.length > 2) {
            throw new IllegalArgumentException("Unknown soak mode");
        }
        var pool = new ThreadPoolExecutor(2, 2, 0, TimeUnit.NANOSECONDS, new ArrayBlockingQueue<>(32));
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 32);
        server.setExecutor(pool);
        server.createContext("/compare", request -> {
            try (request) {
                int status = request.getRequestURI().getRawQuery().equals("fault") ? 503 : 204;
                request.sendResponseHeaders(status, -1);
            }
        });
        server.start();
        try {
            run(seconds, rate, server.getAddress().getPort());
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    private static void independentExercise(int seconds, int rate, boolean measured) throws Exception {
        var settings = new ShadowSettings(true, 1, DEADLINE, 2, 32, 4, new Policy(Mode.BOTH, Duration.ZERO, 0), Map.of());
        var guarded = Set.of(CandidateExecution.Boundary.DATABASE);
        var fixedTiming = new AtomicReference<PairedTiming>();
        var adaptiveTiming = new AtomicReference<PairedTiming>();
        long started = System.nanoTime();
        try (var fixed = new Shadow(settings, ValueComparator.DEEP_EQUALS, report -> fixedTiming.get().record(report),
                     true, null, AdaptiveSampling.DISABLED, null, guarded);
             var adaptive = new Shadow(settings, ValueComparator.DEEP_EQUALS, report -> adaptiveTiming.get().record(report),
                     true, null, new AdaptiveSampling(true, 3), null, guarded, null, false, Map.of(),
                     new AdaptiveSampling.Feedback(0.05, 1.0, 0.02))) {
            var phases = List.of("normal", "overload", "recovery");
            for (String phase : phases) {
                Shadow.Operation<Long, Long, RuntimeException> candidate = (value, trace) -> {
                    if (phase.equals("overload")) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                    }
                    return original(value);
                };
                var fixedBefore = new Counters(fixed);
                var adaptiveBefore = new Counters(adaptive);
                fixedTiming.set(new PairedTiming());
                adaptiveTiming.set(new PairedTiming());
                double rateBefore = adaptive.currentSampleRate();
                int length = seconds / 3 + (phase.equals("recovery") ? seconds % 3 : 0);
                var direct = new Lane("direct", length * rate, ShadowSoak::original);
                var fixedLane = new Lane("fixed", length * rate, input ->
                        fixed.compare("quote", input, (value, trace) -> original(value), candidate));
                var adaptiveLane = new Lane("adaptive", length * rate, input ->
                        adaptive.compare("quote", input, (value, trace) -> original(value), candidate));
                var lanes = List.of(direct, fixedLane, adaptiveLane);
                long start = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150);
                var meter = new Meter(phase, start, length, measured, fixed, adaptive);
                for (Lane lane : lanes) {
                    lane.start = start;
                    lane.rate = rate;
                    lane.worker.start();
                }
                meter.worker.start();
                long wall = System.currentTimeMillis() + TimeUnit.NANOSECONDS.toMillis(start - System.nanoTime());
                if (measured) {
                    System.out.printf("{\"window\":\"%s\",\"start_epoch_ms\":%d,\"start_monotonic_ns\":%d,\"seconds\":%d,\"rate\":%d}%n",
                            phase, wall, start, length, rate);
                }
                for (int i = 0; i < length * rate; i++) {
                    long due = tick(start, i, rate);
                    waitForOffer(due);
                    long next = tick(start, i + 1, rate);
                    for (int j = 0; j < lanes.size(); j++) {
                        Lane lane = lanes.get((i + j) % lanes.size());
                        if (System.nanoTime() >= next) {
                            lane.result[i] = 4;
                        } else if (!lane.mailbox.compareAndSet(0, i + 1)) {
                            lane.result[i] = 5;
                        } else {
                            LockSupport.unpark(lane.worker);
                        }
                    }
                }
                waitForOffer(tick(start, length * rate, rate));
                for (Lane lane : lanes) {
                    lane.done = true;
                    LockSupport.unpark(lane.worker);
                    lane.worker.join();
                }
                meter.worker.join();
                drain(fixed, adaptive);
                if (measured) {
                    var output = Path.of(System.getProperty("shadow.pacing.dir"));
                    for (Lane lane : lanes) {
                        lane.write(output.resolve(phase + "-" + lane.name + ".bin"));
                    }
                    meter.write(output.resolve(phase + "-telemetry.bin"));
                    fixedBefore.print("fixed", phase, length * rate, fixedLane.histogram, direct.histogram.p95(),
                            fixedTiming.get(), 1, fixed);
                    adaptiveBefore.print("adaptive", phase, length * rate, adaptiveLane.histogram, direct.histogram.p95(),
                            adaptiveTiming.get(), rateBefore, adaptive);
                }
            }
        }
        long closing = System.nanoTime();
        long deadline = closing + TimeUnit.SECONDS.toNanos(2);
        while (shadowThreads() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        if (shadowThreads() != 0) {
            throw new IllegalStateException("Engine threads did not exit");
        }
        if (measured) {
            System.out.printf("{\"shutdown_threads_wait_ns\":%d}%n", System.nanoTime() - closing);
            resources("closed", started);
        }
    }

    private static long tick(long start, int index, int rate) {
        return start + (long) index * 1_000_000_000L / rate;
    }

    private static void waitForOffer(long due) {
        for (long remaining; (remaining = due - System.nanoTime()) > 0;) {
            if (remaining > 2_500_000) {
                LockSupport.parkNanos(remaining - 2_500_000);
            } else {
                Thread.onSpinWait();
            }
        }
    }

    private static final class Lane {
        final String name;
        final LongUnaryOperator call;
        final long[] began;
        final long[] ended;
        final byte[] result;
        final Histogram histogram = new Histogram();
        final AtomicInteger mailbox = new AtomicInteger();
        final Thread worker;
        long start;
        int rate;
        volatile boolean done;

        Lane(String name, int count, LongUnaryOperator call) {
            this.name = name;
            this.call = call;
            began = new long[count];
            ended = new long[count];
            result = new byte[count];
            worker = new Thread(this::run, "original-" + name);
        }

        void run() {
            while (true) {
                int index = mailbox.getAndSet(0) - 1;
                if (index < 0) {
                    if (done && mailbox.get() == 0) {
                        return;
                    }
                    if (!done) {
                        LockSupport.park();
                    }
                    continue;
                }
                long before = System.nanoTime();
                if (before >= tick(start, index + 1, rate)) {
                    result[index] = 6;
                    continue;
                }
                began[index] = before - start;
                try {
                    long actual = call.applyAsLong(index + 1L);
                    result[index] = (byte) (actual == original(index + 1L) ? 1 : 3);
                } catch (RuntimeException error) {
                    result[index] = 2;
                } finally {
                    ended[index] = System.nanoTime() - start;
                    histogram.record(ended[index] - began[index]);
                }
            }
        }

        void write(Path path) throws IOException {
            try (var output = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path)))) {
                for (int i = 0; i < result.length; i++) {
                    output.writeLong(began[i]);
                    output.writeLong(ended[i]);
                    output.writeByte(result[i]);
                }
            }
            for (byte status : result) {
                if (status == 0) {
                    throw new IllegalStateException("Unaccounted tick: " + name);
                }
            }
        }
    }

    private static final class Meter {
        final long[] elapsed;
        final double[] rate;
        final long[] valid;
        final int[] fixedQueue;
        final int[] adaptiveQueue;
        final Thread worker;

        Meter(String phase, long start, int seconds, boolean measured, Shadow fixed, Shadow adaptive) {
            int count = seconds * 20;
            elapsed = new long[count];
            rate = new double[count];
            valid = new long[count];
            fixedQueue = new int[count];
            adaptiveQueue = new int[count];
            long initial = adaptive.deliveredValidComparisonCount();
            worker = new Thread(() -> {
                for (int i = 0; i < count; i++) {
                    long due = start + i * 50_000_000L;
                    for (long remaining; (remaining = due - System.nanoTime()) > 0;) {
                        LockSupport.parkNanos(remaining);
                    }
                    elapsed[i] = System.nanoTime() - start;
                    rate[i] = adaptive.currentSampleRate();
                    valid[i] = adaptive.deliveredValidComparisonCount() - initial;
                    fixedQueue[i] = fixed.candidateQueueDepth();
                    adaptiveQueue[i] = adaptive.candidateQueueDepth();
                    if (measured && i % 1200 == 0) {
                        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                        System.out.printf("{\"resource_phase\":\"%s\",\"elapsed_ns\":%d,\"heap_used_bytes\":%d,"
                                        + "\"heap_committed_bytes\":%d,\"threads\":%d}%n",
                                phase, elapsed[i], heap.getUsed(), heap.getCommitted(),
                                ManagementFactory.getThreadMXBean().getThreadCount());
                    }
                }
            }, "comparison-meter");
        }

        void write(Path path) throws IOException {
            try (var output = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path)))) {
                for (int i = 0; i < elapsed.length; i++) {
                    output.writeLong(elapsed[i]);
                    output.writeDouble(rate[i]);
                    output.writeLong(valid[i]);
                    output.writeInt(fixedQueue[i]);
                    output.writeInt(adaptiveQueue[i]);
                }
            }
        }
    }

    private static void adaptiveExercise(int seconds, int rate, boolean capacityOnly) throws InterruptedException {
        var phases = capacityOnly ? List.of("normal", "overload", "recovery")
                : List.of("normal", "overload", "recovery", "protected");
        if (seconds < phases.size()) {
            throw new IllegalArgumentException("Allow at least one second per phase");
        }
        var settings = new ShadowSettings(true, 1, DEADLINE, 2, 32, 4, new Policy(Mode.BOTH, Duration.ZERO, 0), Map.of());
        var guarded = Set.of(CandidateExecution.Boundary.DATABASE);
        var fixedTiming = new AtomicReference<PairedTiming>();
        var adaptiveTiming = new AtomicReference<PairedTiming>();
        long started = System.nanoTime();
        System.out.printf("{\"java\":\"%s\",\"arch\":\"%s\",\"rate_per_variant\":%d}%n",
                Runtime.version(), System.getProperty("os.arch"), rate);
        try (var fixed = new Shadow(settings, ValueComparator.DEEP_EQUALS, report -> fixedTiming.get().record(report),
                     true, null, AdaptiveSampling.DISABLED, null, guarded);
             var adaptive = new Shadow(settings, ValueComparator.DEEP_EQUALS, report -> adaptiveTiming.get().record(report),
                     true, null, new AdaptiveSampling(true, 3), null, guarded, null, false, Map.of(),
                     new AdaptiveSampling.Feedback(0.05, 1.0, 0.02))) {
            for (int phase = 0; phase < phases.size(); phase++) {
                var name = phases.get(phase);
                Shadow.Operation<Long, Long, RuntimeException> candidate = (value, trace) -> {
                    if (name.equals("overload")) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                        if (!capacityOnly && value % 17 == 0) {
                            throw new IllegalStateException("Synthetic candidate failure");
                        }
                    } else if (name.equals("protected")) {
                        CandidateExecution.check(CandidateExecution.Boundary.DATABASE);
                        throw new AssertionError("Protected dependency was reached");
                    }
                    return original(value);
                };
                var calls = List.<LongUnaryOperator>of(ShadowSoak::original,
                        input -> fixed.compare("quote", input, (value, trace) -> original(value), candidate),
                        input -> adaptive.compare("quote", input, (value, trace) -> original(value), candidate));
                var histograms = List.of(new Histogram(), new Histogram(), new Histogram());
                fixedTiming.set(new PairedTiming());
                adaptiveTiming.set(new PairedTiming());
                var fixedBefore = new Counters(fixed);
                var adaptiveBefore = new Counters(adaptive);
                double initialRate = adaptive.currentSampleRate();
                int length = seconds / phases.size() + (phase == phases.size() - 1 ? seconds % phases.size() : 0);
                var telemetry = capacityOnly ? new PhaseTelemetry(name, fixed, adaptive) : null;
                exercise(calls, histograms, length, TimeUnit.SECONDS.toNanos(1) / rate, telemetry);
                drain(fixed, adaptive);
                int expected = length * rate;
                long original = histograms.get(0).p95();
                fixedBefore.print("fixed", name, expected, histograms.get(1), original, fixedTiming.get(), 1, fixed);
                adaptiveBefore.print("adaptive", name, expected, histograms.get(2), original,
                        adaptiveTiming.get(), initialRate, adaptive);
            }
        }
        resources("closed", started);
        if (shadowThreads() != 0) {
            throw new IllegalStateException("Engine threads did not exit");
        }
    }

    private static final class PhaseTelemetry {
        private final String phase;
        private final Shadow fixed;
        private final Shadow adaptive;
        private final long initialValid;
        private long nextSample;
        private double previousRate = -1;
        private int fixedPeak;
        private int adaptivePeak;

        PhaseTelemetry(String phase, Shadow fixed, Shadow adaptive) {
            this.phase = phase;
            this.fixed = fixed;
            this.adaptive = adaptive;
            initialValid = adaptive.deliveredValidComparisonCount();
        }

        void sample(long elapsed) {
            fixedPeak = Math.max(fixedPeak, fixed.candidateQueueDepth());
            adaptivePeak = Math.max(adaptivePeak, adaptive.candidateQueueDepth());
            double rate = adaptive.currentSampleRate();
            if (elapsed >= nextSample || rate != previousRate) {
                System.out.printf("{\"phase_sample\":\"%s\",\"elapsed_ms\":%d,\"adaptive_rate\":%.6f,"
                                + "\"fixed_peak_queue\":%d,\"adaptive_peak_queue\":%d,\"adaptive_valid\":%d}%n",
                        phase, TimeUnit.NANOSECONDS.toMillis(elapsed), rate, fixedPeak, adaptivePeak,
                        adaptive.deliveredValidComparisonCount() - initialValid);
                if (elapsed >= nextSample) {
                    nextSample += TimeUnit.SECONDS.toNanos(1);
                }
                previousRate = rate;
            }
        }
    }

    private static final class PairedTiming {
        final Histogram baseline = new Histogram(1000);
        final Histogram candidate = new Histogram(1000);
        long matches;
        long incorrect;

        void record(Report report) {
            Report.Verdict verdict = CutoverReadiness.valueVerdict(report);
            if (verdict == Report.Verdict.MATCH) {
                matches++;
            } else if (verdict != Report.Verdict.EXCLUDED) {
                incorrect++;
            }
            if (verdict != Report.Verdict.EXCLUDED && report.finalCheck().timing() != null) {
                baseline.record(report.finalCheck().timing().baselineNanos());
                candidate.record(report.finalCheck().timing().candidateNanos());
            }
        }
    }

    private record Counters(long targets, long rateExclusions, long admissionLoss, long capacityLoss,
                            long baselineFailures, long collectorFailures, long decreases, long increases,
                            Map<Report.Status, Long> statuses) {
        Counters(Shadow engine) {
            this(engine.comparisonTargetCount(), engine.adaptiveRateExclusionCount(),
                    engine.samplingDecisionCount(Shadow.SamplingDecision.ADAPTIVE_SKIP),
                    engine.samplingDecisionCount(Shadow.SamplingDecision.REPORT_CAPACITY_SKIP),
                    engine.sampledBaselineFailureCount(), engine.collectorFailureCount(),
                    engine.samplingAdjustmentCount(false), engine.samplingAdjustmentCount(true), outcomes(engine));
        }

        void print(String variant, String phase, int expected, Histogram original, long controlP95,
                   PairedTiming timing, double initialRate, Shadow engine) {
            var current = new Counters(engine);
            long offered = current.targets - targets;
            long excluded = current.rateExclusions - rateExclusions;
            long queue = current.admissionLoss - admissionLoss - excluded;
            long capacity = current.capacityLoss - capacityLoss;
            long valid = current.statuses.get(Report.Status.COMPARED) - statuses.get(Report.Status.COMPARED);
            long errors = current.baselineFailures - baselineFailures;
            long deliveryErrors = current.collectorFailures - collectorFailures;
            long terminal = current.statuses.entrySet().stream()
                    .mapToLong(entry -> entry.getValue() - statuses.get(entry.getKey())).sum();
            if (offered != original.count || offered != excluded + queue + capacity + terminal + errors
                    || errors != 0 || deliveryErrors != 0 || timing.baseline.count != valid) {
                throw new IllegalStateException("Unreconciled soak evidence");
            }
            long protectedCount = current.statuses.get(Report.Status.CANDIDATE_SIDE_EFFECT_BLOCKED)
                    - statuses.get(Report.Status.CANDIDATE_SIDE_EFFECT_BLOCKED);
            if (phase.equals("protected") && (protectedCount == 0 || protectedCount != terminal)) {
                throw new IllegalStateException("The protected phase did not block every selected candidate");
            }
            System.out.printf("{\"phase\":\"%s\",\"variant\":\"%s\",\"offered\":%d,\"original_errors\":%d,"
                            + "\"unoffered\":%d,\"valid\":%d,\"matches\":%d,\"incorrect_comparisons\":%d,\"rate_exclusions\":%d,\"queue_skips\":%d,\"report_skips\":%d,"
                            + "\"original_control_p95_ns\":%d,\"original_p95_ns\":%d,\"start_rate\":%.4f,\"end_rate\":%.4f,"
                            + "\"timing_pairs\":%d,\"paired_baseline_p95_ns\":%s,\"paired_candidate_p95_ns\":%s,"
                            + "\"decreases\":%d,\"increases\":%d}%n",
                    phase, variant, offered, errors, Math.max(0, expected - offered), valid, timing.matches, timing.incorrect, excluded, queue, capacity,
                    controlP95, original.p95(), initialRate, engine.currentSampleRate(),
                    timing.baseline.count, timing.baseline.p95OrNull(), timing.candidate.p95OrNull(),
                    current.decreases - decreases, current.increases - increases);
            printOutcomes(phase + "/" + variant, statuses, engine);
        }
    }

    private static void run(int seconds, int rate, int port) throws InterruptedException {
        var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(DEADLINE).build();
        var normal = request(port, "normal");
        var fault = request(port, "fault");
        try (var disabled = engine(false); var local = engine(true); var remote = engine(true)) {
            List<LongUnaryOperator> calls = List.of(ShadowSoak::original,
                    input -> disabled.compare("quote", input, (value, trace) -> original(value),
                            (value, trace) -> original(value)),
                    input -> local.compare("quote", input, (value, trace) -> original(value),
                            (value, trace) -> {
                                if (value % 101 == 0) {
                                    throw new IllegalStateException("synthetic candidate error");
                                }
                                return original(value);
                            }),
                    input -> remote.compareRemoteDispatched("quote", input, null, (value, trace) -> original(value),
                            (id, value, transmission, complete) -> {
                                var send = transmission.beginAsync(() -> client.sendAsync(
                                        value % 101 == 0 ? fault : normal, HttpResponse.BodyHandlers.discarding()));
                                if (send == null) {
                                    complete.accept(null, new IllegalStateException("expired before dispatch"));
                                } else {
                                    send.whenComplete((reply, error) -> {
                                        if (error != null) {
                                            complete.accept(null, error);
                                        } else if (reply.statusCode() == 204) {
                                            complete.accept(new RemoteTrace.Reply(new RemoteTrace(
                                                    new RemoteTrace.Sample(VALUE, 1, original(value), null, true), Map.of()),
                                                    null, null), null);
                                        } else {
                                            complete.accept(new RemoteTrace.Reply(null,
                                                    Report.Status.REMOTE_TRANSPORT_FAILED, null), null);
                                        }
                                    });
                                }
                            }, LONGS, null, null));
            long period = TimeUnit.SECONDS.toNanos(1) / rate;
            exercise(calls, null, seconds >= 60 ? 30 : 1, period);
            drain(local, remote);
            var startLocal = outcomes(local);
            var startRemote = outcomes(remote);
            var histograms = List.of(new Histogram(), new Histogram(), new Histogram(), new Histogram());
            long started = System.nanoTime();
            System.out.printf("{\"java\":\"%s\",\"os\":\"%s\",\"processors\":%d,\"rate_per_variant\":%d}%n",
                    Runtime.version(), System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors(), rate);
            resources("start", started);
            exercise(calls, histograms, seconds, period);
            drain(local, remote);
            resources("settled", started);
            String[] names = {"original", "disabled", "local_async", "remote_async"};
            long baseline = histograms.get(0).p95();
            for (int i = 0; i < names.length; i++) {
                var histogram = histograms.get(i);
                long p95 = histogram.p95();
                System.out.printf("{\"variant\":\"%s\",\"samples\":%d,\"p95_ns\":%d,\"added_p95_ns\":%d}%n",
                        names[i], histogram.count, p95, p95 - baseline);
            }
            printOutcomes("local_async", startLocal, local);
            printOutcomes("remote_async", startRemote, remote);
            disabled.close();
            local.close();
            remote.close();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (shadowThreads() != 0 && System.nanoTime() < until) {
                Thread.sleep(10);
            }
            resources("closed", started);
            if (shadowThreads() != 0) {
                throw new IllegalStateException("Engine threads did not exit");
            }
        }
    }

    private static void exercise(List<LongUnaryOperator> calls, List<Histogram> histograms, int seconds, long period) {
        exercise(calls, histograms, seconds, period, null);
    }

    private static void exercise(List<LongUnaryOperator> calls, List<Histogram> histograms, int seconds, long period,
                                 PhaseTelemetry telemetry) {
        long started = System.nanoTime();
        long stop = started + TimeUnit.SECONDS.toNanos(seconds);
        long nextResource = started + TimeUnit.MINUTES.toNanos(1);
        for (long sample = 1; System.nanoTime() < stop; sample++) {
            long tick = System.nanoTime();
            for (int j = 0; j < calls.size(); j++) {
                int variant = (int) ((sample + j) % calls.size());
                long before = System.nanoTime();
                long result = calls.get(variant).applyAsLong(sample);
                long elapsed = System.nanoTime() - before;
                if (result != original(sample)) {
                    throw new IllegalStateException("Original result changed");
                }
                if (histograms != null) {
                    histograms.get(variant).record(elapsed);
                }
            }
            if (histograms != null && tick >= nextResource) {
                resources("running", started);
                nextResource += TimeUnit.MINUTES.toNanos(1);
            }
            if (telemetry != null) {
                telemetry.sample(tick - started);
            }
            long next = Math.min(tick + period, stop);
            for (long remaining; (remaining = next - System.nanoTime()) > 0;) {
                LockSupport.parkNanos(remaining);
            }
        }
    }

    private static HttpRequest request(int port, String scenario) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/compare?" + scenario))
                .timeout(DEADLINE).GET().build();
    }

    private static long original(long value) {
        return value * 7 + 3;
    }

    private static Shadow engine(boolean enabled) {
        return new Shadow(new ShadowSettings(enabled, 1, DEADLINE, 4, 32, 4, VALUE, Map.of()),
                ValueComparator.DEEP_EQUALS, report -> {});
    }

    private static void drain(Shadow local, Shadow remote) throws InterruptedException {
        long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (local.outstandingReportCount() + remote.outstandingReportCount() > 0) {
            if (System.nanoTime() >= stop) {
                throw new IllegalStateException("Comparison reports did not drain");
            }
            Thread.sleep(10);
        }
    }

    private static Map<Report.Status, Long> outcomes(Shadow engine) {
        var counts = new EnumMap<Report.Status, Long>(Report.Status.class);
        for (var status : Report.Status.values()) {
            counts.put(status, engine.outcomeCount(status));
        }
        return counts;
    }

    private static void printOutcomes(String variant, Map<Report.Status, Long> start, Shadow engine) {
        for (var status : Report.Status.values()) {
            long count = engine.outcomeCount(status) - start.get(status);
            if (count != 0) {
                System.out.printf("{\"variant\":\"%s\",\"outcome\":\"%s\",\"count\":%d}%n", variant, status, count);
            }
        }
    }

    private static long shadowThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(thread -> thread.getName().startsWith("shadow-")).count();
    }

    private static void resources(String phase, long started) {
        long collections = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(gc -> Math.max(gc.getCollectionCount(), 0)).sum();
        System.out.printf("{\"phase\":\"%s\",\"seconds\":%d,\"heap_used_bytes\":%d,\"threads\":%d,"
                        + "\"shadow_threads\":%d,\"gc_collections\":%d}%n", phase,
                TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started),
                ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(),
                ManagementFactory.getThreadMXBean().getThreadCount(), shadowThreads(), collections);
    }

    private static final class Histogram {
        private final long bucketNanos;
        private final long[] buckets = new long[100_001];
        private long count;
        private long maximum;

        Histogram() {
            this(100);
        }

        Histogram(long bucketNanos) {
            this.bucketNanos = bucketNanos;
        }

        void record(long nanos) {
            buckets[(int) Math.min(nanos / bucketNanos, buckets.length - 1)]++;
            count++;
            maximum = Math.max(maximum, nanos);
        }

        Long p95OrNull() {
            return count == 0 ? null : p95();
        }

        long p95() {
            long rank = (95 * count + 99) / 100;
            long total = 0;
            for (int i = 0; i < buckets.length; i++) {
                total += buckets[i];
                if (total >= rank) {
                    return i == buckets.length - 1 ? maximum : i * bucketNanos + bucketNanos - 1;
                }
            }
            throw new IllegalStateException("No latency samples");
        }
    }
}
