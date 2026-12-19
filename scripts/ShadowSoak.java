import com.sun.net.httpserver.HttpServer;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongUnaryOperator;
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
        if (seconds < 1 || seconds > 86_400 || rate < 1 || rate > 250) {
            throw new IllegalArgumentException("Use 1–86400 seconds and 1–250 requests/s per variant");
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
        private static final long BUCKET_NS = 100;
        private final long[] buckets = new long[100_001];
        private long count;
        private long maximum;

        void record(long nanos) {
            buckets[(int) Math.min(nanos / BUCKET_NS, buckets.length - 1)]++;
            count++;
            maximum = Math.max(maximum, nanos);
        }

        long p95() {
            long rank = (95 * count + 99) / 100;
            long total = 0;
            for (int i = 0; i < buckets.length; i++) {
                total += buckets[i];
                if (total >= rank) {
                    return i == buckets.length - 1 ? maximum : i * BUCKET_NS + BUCKET_NS - 1;
                }
            }
            throw new IllegalStateException("No latency samples");
        }
    }
}
