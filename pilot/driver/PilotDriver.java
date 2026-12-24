import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Sends paced requests and compares every response, byte for byte, with the answer of the application without Spring
 * Shadow. Reads one command per line and prints one JSON line per command. One process serves all applications, so
 * every application meets the same warmed-up client.
 */
public class PilotDriver {
    private static final int CUSTOMERS = 2000;
    private static final int UNKNOWN = 100;
    /** Requests sent this shortly before a stop signal may not have reached the application yet. */
    private static final long STOP_GRACE_NANOS = 100_000_000;

    private record Answer(int status, Map<String, List<String>> headers, String body) {
    }

    private static final Map<String, Answer> GOLDEN = new ConcurrentHashMap<>();
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).executor(Executors.newVirtualThreadPerTaskExecutor()).build();

    public static void main(String[] args) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in));
        try (var commands = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String line; (line = input.readLine()) != null; ) {
                var options = new HashMap<String, String>();
                for (String word : line.trim().split(" ")) {
                    options.put(word.substring(0, word.indexOf('=')), word.substring(word.indexOf('=') + 1));
                }
                commands.submit(() -> {
                    String result;
                    try {
                        result = options.get("do").equals("golden") ? golden(options) : run(options);
                    } catch (Throwable failure) {
                        result = "\"failure\":" + quote(failure.toString());
                    }
                    synchronized (System.out) {
                        System.out.println("{\"id\":" + quote(options.get("id")) + "," + result + "}");
                    }
                });
            }
        }
    }

    private static Answer send(HttpRequest request) throws Exception {
        HttpResponse<String> response;
        var pending = CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            // The timeout of a request ends with its headers. This one covers a body that never completes.
            response = pending.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            throw failure.getCause() instanceof Exception cause ? cause : failure;
        } catch (TimeoutException failure) {
            pending.cancel(true);
            throw failure;
        }
        var headers = new TreeMap<String, List<String>>();
        response.headers().map().forEach((name, values) -> {
            // These describe the connection and the clock, not the answer.
            if (!List.of("date", "connection", "keep-alive").contains(name.toLowerCase())) {
                headers.put(name.toLowerCase(), values);
            }
        });
        return new Answer(response.statusCode(), headers, response.body());
    }

    private static HttpRequest get(String url, String path) {
        return HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofSeconds(10)).build();
    }

    /** Records the answer of the application without Spring Shadow, or checks that it did not change. */
    private static String golden(Map<String, String> options) throws Exception {
        var changed = new LongAdder();
        var failed = new LongAdder();
        var slots = new Semaphore(8);
        boolean verify = !GOLDEN.isEmpty();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int id = 1; id <= CUSTOMERS + UNKNOWN; id++) {
                for (String kind : List.of("summary", "total")) {
                    String path = "/customers/" + id + "/" + kind;
                    int expected = id <= CUSTOMERS ? 200 : 404;
                    slots.acquire();
                    pool.submit(() -> {
                        try {
                            Answer answer = send(get(options.get("url"), path));
                            if (answer.status() != expected) {
                                failed.increment();
                            } else if (!verify) {
                                GOLDEN.put(path, answer);
                            } else if (!answer.equals(GOLDEN.get(path))) {
                                changed.increment();
                            }
                        } catch (Exception failure) {
                            failed.increment();
                        } finally {
                            slots.release();
                        }
                    });
                }
            }
        }
        return "\"answers\":" + GOLDEN.size() + ",\"changed\":" + changed + ",\"failed\":" + failed;
    }

    private static String run(Map<String, String> options) throws Exception {
        String url = options.get("url");
        String name = options.get("id");
        double rate = Double.parseDouble(options.get("rate"));
        int burst = Integer.parseInt(options.getOrDefault("burst", "1"));
        int total = (int) (Double.parseDouble(options.get("seconds")) * rate);
        var random = new SplittableRandom(Long.parseLong(options.getOrDefault("seed", "1")));
        var kinds = new ArrayList<String>();
        for (String part : options.getOrDefault("mix", "summary:40,total:40,quote:15,unknown:5").split(",")) {
            for (int i = 0; i < Integer.parseInt(part.split(":")[1]); i++) {
                kinds.add(part.split(":")[0]);
            }
        }
        long stopPid = Long.parseLong(options.getOrDefault("stop_pid", "0"));
        boolean force = options.getOrDefault("stop_signal", "TERM").equals("KILL");
        double stopAfter = Double.parseDouble(options.getOrDefault("stop_after", "0"));
        var stoppedAt = new AtomicLong(Long.MAX_VALUE);

        var latency = new AtomicIntegerArray(total);
        var service = new AtomicIntegerArray(total);
        var outcomes = new ConcurrentHashMap<String, LongAdder>();
        var samples = new ArrayList<String>();
        var quotesOk = new LongAdder();
        var inFlight = new Semaphore(4000);
        long worstLag = 0;
        int lateStarts = 0;
        long start = System.nanoTime() + 50_000_000;
        if (stopPid > 0) {
            Thread.ofVirtual().start(() -> {
                sleepUntil(start + (long) (stopAfter * 1e9));
                stoppedAt.set(System.nanoTime());
                ProcessHandle.of(stopPid).ifPresent(process -> {
                    if (force) {
                        process.destroyForcibly();
                    } else {
                        process.destroy();
                    }
                });
            });
        }
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int index = 0; index < total; index++) {
                int slot = index;
                long due = start + (long) (index / burst * (burst * 1e9 / rate));
                String kind = kinds.get(random.nextInt(kinds.size()));
                int customer = 1 + random.nextInt(CUSTOMERS);
                int unit = 1 + random.nextInt(40_000);
                int quantity = 1 + random.nextInt(9);
                boolean member = random.nextBoolean();
                sleepUntil(due);
                long lag = System.nanoTime() - due;
                worstLag = Math.max(worstLag, lag);
                if (lag > 5_000_000) {
                    lateStarts++;
                }
                if (!inFlight.tryAcquire()) {
                    count(outcomes, "driver_busy");
                    continue;
                }
                pool.submit(() -> {
                    long sent = System.nanoTime();
                    String outcome;
                    String detail = null;
                    try {
                        HttpRequest request;
                        Answer expected;
                        if (kind.equals("quote")) {
                            String id = name + "-" + slot;
                            request = HttpRequest.newBuilder(URI.create(url + "/quotes/" + id + "?unitPrice=" + unit
                                            + "&quantity=" + quantity + "&member=" + member))
                                    .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody()).build();
                            // Worked out here, independently of both applications.
                            long subtotal = (long) unit * quantity;
                            long payable = subtotal - (member ? subtotal / 10 : 0) + (subtotal >= 50_000 ? 0 : 3000);
                            String body = "{\"requestId\":\"" + id + "\",\"payable\":" + payable + "}";
                            expected = new Answer(200, Map.of("content-type", List.of("text/plain;charset=UTF-8"),
                                    "content-length", List.of(Integer.toString(body.length()))), body);
                        } else {
                            String path = kind.equals("unknown")
                                    ? "/customers/" + (CUSTOMERS + 1 + customer % UNKNOWN) + "/summary"
                                    : "/customers/" + customer + "/" + kind;
                            request = get(url, path);
                            expected = GOLDEN.get(path);
                        }
                        Answer actual = send(request);
                        if (actual.equals(expected)) {
                            outcome = "ok";
                            if (kind.equals("quote")) {
                                quotesOk.increment();
                            }
                        } else {
                            outcome = actual.status() != expected.status() ? "status_" + actual.status()
                                    : !actual.body().equals(expected.body()) ? "body" : "headers";
                            detail = request.uri().getPath() + " expected " + expected + " but got " + actual;
                        }
                    } catch (Exception failure) {
                        boolean stopped = sent > stoppedAt.get() - STOP_GRACE_NANOS
                                || force && System.nanoTime() > stoppedAt.get();
                        outcome = stopped ? "unavailable_after_stop"
                                : failure instanceof ConnectException ? "connect" : "broken";
                        detail = stopped ? null : failure.toString();
                    }
                    long end = System.nanoTime();
                    latency.set(slot, (int) Math.min(Integer.MAX_VALUE, (end - due) / 1000));
                    service.set(slot, (int) Math.min(Integer.MAX_VALUE, (end - sent) / 1000));
                    count(outcomes, outcome);
                    if (detail != null) {
                        synchronized (samples) {
                            if (samples.size() < 5) {
                                samples.add(quote(detail.length() > 600 ? detail.substring(0, 600) : detail));
                            }
                        }
                    }
                    inFlight.release();
                });
            }
        }
        var counted = new ArrayList<String>();
        new TreeMap<>(outcomes).forEach((key, value) -> counted.add(quote(key) + ":" + value));
        return "\"planned\":" + total + ",\"outcomes\":{" + String.join(",", counted) + "},\"quotes_ok\":" + quotesOk
                + ",\"latency_us\":" + percentiles(latency) + ",\"service_us\":" + percentiles(service)
                + ",\"late_starts\":" + lateStarts + ",\"worst_lag_us\":" + worstLag / 1000
                + ",\"samples\":[" + String.join(",", samples) + "]";
    }

    private static void sleepUntil(long due) {
        for (long left; (left = due - System.nanoTime()) > 0; ) {
            LockSupport.parkNanos(left);
        }
    }

    private static void count(Map<String, LongAdder> outcomes, String outcome) {
        outcomes.computeIfAbsent(outcome, key -> new LongAdder()).increment();
    }

    private static String percentiles(AtomicIntegerArray values) {
        int[] sorted = new int[values.length()];
        int used = 0;
        for (int i = 0; i < values.length(); i++) {
            if (values.get(i) > 0) {
                sorted[used++] = values.get(i);
            }
        }
        if (used == 0) {
            return "null";
        }
        Arrays.sort(sorted, 0, used);
        return "{\"p50\":" + rank(sorted, used, 50) + ",\"p95\":" + rank(sorted, used, 95) + ",\"p99\":"
                + rank(sorted, used, 99) + ",\"max\":" + sorted[used - 1] + "}";
    }

    private static int rank(int[] sorted, int used, int percent) {
        return sorted[(int) (((long) used * percent + 99) / 100) - 1];
    }

    private static String quote(String text) {
        var out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < ' ') {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.append('"').toString();
    }
}
