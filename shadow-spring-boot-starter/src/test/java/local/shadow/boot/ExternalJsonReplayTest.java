package local.shadow.boot;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.ExternalReplay;
import local.shadow.ExternalReplay.ResponseSnapshot;
import local.shadow.Report;
import local.shadow.Report.Status;
import local.shadow.Shadow;
import local.shadow.TestExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static local.shadow.boot.ExternalReplayIntegrationTest.awaitTarget;
import static local.shadow.boot.ExternalReplayIntegrationTest.failureSummary;
import static local.shadow.boot.ExternalReplayIntegrationTest.fork;
import static local.shadow.boot.ExternalReplayIntegrationTest.next;
import static local.shadow.boot.ExternalReplayIntegrationTest.runner;
import static local.shadow.boot.ExternalReplayIntegrationTest.stop;
import static local.shadow.boot.ExternalReplayIntegrationTest.testClasspath;
import static local.shadow.boot.ExternalReplayIntegrationTest.verify;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExternalJsonReplayTest {
    private static final String ENDPOINT = "order-quote";
    private static final RemoteContract CONTRACT = new RemoteContract("json-order", 1, Set.of("id", "scenario"), Set.of());
    private static final ExternalJsonSchema SCHEMA = schema(1, List.of("KRW", "USD"));
    private static final int CONCURRENT = 12;
    private static final long FALLBACK = -1;

    @TempDir Path output;

    @Test
    void localJsonOrdersUseOneOriginalDeliveryAndKeepConcurrentReplaysSeparate() throws Exception {
        try (var ledger = new Ledger()) {
            List<Payable> results = orders(ledger.origin(), "LOCAL", 0, false, false);
            ledger.verify(results, Scenario.examples().size() + CONCURRENT);
            System.out.printf("EXTERNAL JSONLOCAL orders=%d originalDeliveries=%d candidateDeliveries=0 concurrent=%d%n",
                    results.size(), ledger.deliveries.size(), CONCURRENT);
        }
    }

    @Test
    void separateRemoteJvmsReplayRegisteredJsonAndRejectIncompatibleSchemas() throws Exception {
        String baseline = System.getProperty("shadow.replay.baseline.classpath");
        verifyRemoteOrders(testClasspath(), baseline == null ? testClasspath() : baseline, baseline != null);
    }

    void verifyRemoteOrders(String sourceClasspath, String targetClasspath, boolean baselineTarget) throws Exception {
        try (var ledger = new Ledger()) {
            String token = UUID.randomUUID().toString().replace("-", "");
            Path targetLog = output.resolve("object-target.log");
            Process target = fork(targetClasspath, ExternalJsonReplayTest.class, targetLog, token,
                    "TARGET", ledger.origin().toString(), "0");
            try {
                int port = awaitTarget(target, targetLog);
                Path sourceLog = output.resolve("object-source.log");
                Process source = fork(sourceClasspath, ExternalJsonReplayTest.class, sourceLog, token, "SOURCE",
                        ledger.origin().toString(), Integer.toString(port));
                try {
                    assertThat(source.waitFor(40, TimeUnit.SECONDS)).isTrue();
                    assertThat(source.exitValue()).withFailMessage(() -> failureSummary(sourceLog)).isZero();
                    List<Payable> results = Files.readAllLines(sourceLog).stream()
                            .filter(line -> line.startsWith("QUOTE_RESULT "))
                            .map(line -> {
                                String[] fields = line.split(" ");
                                return new Payable(new Order(Integer.parseInt(fields[1]), Scenario.valueOf(fields[2])),
                                        Long.parseLong(fields[3]));
                            }).toList();
                    ledger.verify(results, Scenario.examples().size() + CONCURRENT + 2);
                    System.out.printf("EXTERNAL JSONREMOTE orders=%d originalDeliveries=%d candidateDeliveries=0 concurrent=%d"
                                    + " incompatibleSchemas=2 distinctJvms=2 baselineTarget=%d%n",
                            results.size(), ledger.deliveries.size(), CONCURRENT, baselineTarget ? 1 : 0);
                } finally {
                    stop(source);
                }
            } finally {
                stop(target);
            }
        }
    }

    @Test
    void schemaRejectsUnregisteredAndIllTypedDocumentsWithoutCapturingRawContent() {
        var snapshot = SCHEMA.decode(utf8(" { \"currency\":\"USD\", \"applied\":true, \"amount\":1200 } "));
        assertThat(snapshot).isEqualTo(new ResponseSnapshot(1, List.of(1200L, 1L, 1L)));
        assertThat(new String(SCHEMA.encode(snapshot), StandardCharsets.UTF_8))
                .isEqualTo("{\"amount\":1200,\"applied\":true,\"currency\":\"USD\"}");
        for (String bad : List.of(
                "12", "[]", "{\"amount\":1,\"applied\":true}", "{\"amount\":1,\"applied\":null,\"currency\":\"KRW\"}",
                "{\"amount\":1,\"applied\":1,\"currency\":\"KRW\"}", "{\"amount\":1.0,\"applied\":true,\"currency\":\"KRW\"}",
                "{\"amount\":9223372036854775808,\"applied\":true,\"currency\":\"KRW\"}",
                "{\"amount\":1,\"applied\":true,\"currency\":\"JPY\"}", "{\"amount\":1,\"applied\":true,\"currency\":{}}",
                "{\"amount\":1,\"amount\":2,\"applied\":true,\"currency\":\"KRW\"}",
                "{\"amount\":1,\"applied\":true,\"currency\":\"KRW\",\"authorization\":\"synthetic-sensitive\"}",
                "{\"amount\":1,\"applied\":true,\"currency\":\"KRW\"}{}",
                " ".repeat(16_385))) {
            assertThrows(RuntimeException.class, () -> SCHEMA.decode(utf8(bad)));
        }
        assertThrows(RuntimeException.class, () -> SCHEMA.decode(
                "{\"amount\":1,\"applied\":true,\"currency\":\"KRW\"}".getBytes(StandardCharsets.UTF_16)));
        assertThrows(IllegalArgumentException.class, () -> new ExternalJsonSchema(1,
                List.of(new ExternalJsonSchema.BooleanField("applied"), new ExternalJsonSchema.BooleanField("applied"))));
    }

    @Test
    void mixedWireChargesObjectFieldsAndValidatesSnapshotsAgainstRegisteredVersion() throws Exception {
        var header = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
        var key = new ExternalReplay.Digest(1, 2, 3, 4);
        var scalar = new ExternalReplay.Entry("quote", key, key, 123);
        var object = new ExternalReplay.Entry(ENDPOINT, new ExternalReplay.Digest(5, 6, 7, 8), key,
                new ResponseSnapshot(1, List.of(456L, 1L, 0L)));
        var payload = new ExternalReplay.Payload(UUID.randomUUID(), List.of(scalar, object));
        byte[] frame = RemoteWire.request(header, Map.of("id", 1L, "scenario", 0L), 4096, payload);
        int bytes = 20 + scalar.bytes() + Integer.BYTES + object.bytes();
        var settings = new ExternalReplay.Settings(2, bytes, true, Duration.ofSeconds(30));
        assertThat(RemoteWire.readRequest(frame, settings).externalReplay()).isEqualTo(payload);
        var smaller = new ExternalReplay.Settings(2, bytes - 1, true, Duration.ofSeconds(30));
        assertThrows(IOException.class, () -> RemoteWire.readRequest(frame, smaller));
        assertThrows(IOException.class, () -> RemoteWire.readRequest(java.util.Arrays.copyOf(frame, frame.length - 1), settings));
        assertThat(new String(frame, StandardCharsets.ISO_8859_1)).doesNotContain("amount", "currency", "applied", "KRW");

        var rule = new ExternalHttp.Registration(ENDPOINT, URI.create("http://127.0.0.1:19990"),
                Duration.ofSeconds(1), SCHEMA, true);
        try (var http = new ExternalHttp(settings, List.of(rule))) {
            assertThat(http.permits(object)).isTrue();
            assertThat(http.permits(scalar)).isFalse();
            assertThat(http.permits(new ExternalReplay.Entry(ENDPOINT, key, key,
                    new ResponseSnapshot(2, List.of(456L, 1L, 0L))))).isFalse();
            assertThat(http.permits(new ExternalReplay.Entry(ENDPOINT, key, key,
                    new ResponseSnapshot(1, List.of(456L, 2L, 0L))))).isFalse();
            assertThat(http.permits(new ExternalReplay.Entry(ENDPOINT, key, key,
                    new ResponseSnapshot(1, List.of(456L, 1L, 2L))))).isFalse();
        }
    }

    @Test
    void objectSnapshotUsesTheExistingRecordingByteLimit() throws Exception {
        try (var ledger = new Ledger()) {
            var reports = new LinkedBlockingQueue<Report>();
            objectRunner(ledger.origin(), reports, "LOCAL", 0, SCHEMA)
                    .withPropertyValues("shadow.external-replay.max-bytes=110").run(context -> {
                        var endpoint = context.getBean(ExternalHttp.class).endpoint(ENDPOINT);
                        var order = new Order(991, Scenario.MATCH);
                        long value = context.getBean(Shadow.class).compare(CONTRACT.operation(), order,
                                (input, trace) -> original(endpoint, input),
                                (input, trace) -> { throw new AssertionError("oversized snapshot reached candidate"); });
                        verify(next(reports), Status.REPLAY_LIMIT_EXCEEDED, false, false);
                        ledger.verify(List.of(new Payable(order, value)), 1);
                    });
        }
    }

    public static void main(String[] args) throws Exception {
        URI origin = URI.create(args[1]);
        int port = Integer.parseInt(args[2]);
        if ("TARGET".equals(args[0])) {
            objectRunner(origin, new LinkedBlockingQueue<>(), "TARGET", port, SCHEMA)
                    .withUserConfiguration(TargetOperation.class).run(context -> {
                        System.out.println("READY " + context.getBean(RemoteTarget.class).port());
                        System.out.flush();
                        System.in.read();
                    });
        } else {
            List<Payable> results = new ArrayList<>(orders(origin, "SOURCE", port, false, false));
            results.addAll(orders(origin, "SOURCE", port, true, false));
            results.addAll(orders(origin, "SOURCE", port, false, true));
            for (Payable result : results) {
                System.out.printf("QUOTE_RESULT %d %s %d%n", result.order().id(), result.order().scenario(), result.value());
            }
        }
    }

    private static ExternalJsonSchema schema(int version, List<String> currencies) {
        return new ExternalJsonSchema(version, List.of(new ExternalJsonSchema.EnumField("currency", currencies),
                new ExternalJsonSchema.IntegerField("amount", 1, 900_000), new ExternalJsonSchema.BooleanField("applied")));
    }

    private static ApplicationContextRunner objectRunner(URI origin, LinkedBlockingQueue<Report> reports, String role,
                                                          int port, ExternalJsonSchema schema) {
        return runner(origin, reports, role, port, true, 16, 4096)
                .withPropertyValues("shadow.timeout=2s", "shadow.workers=2")
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean("objectQuote", ExternalHttp.Registration.class,
                        () -> new ExternalHttp.Registration(ENDPOINT, origin, Duration.ofSeconds(2), schema, true));
    }

    @Configuration(proxyBeanMethods = false)
    static class TargetOperation {
        @Bean
        RemoteTargetOperation<Order, Long> objectOrder(ExternalHttp client) {
            var endpoint = client.endpoint(ENDPOINT);
            return new RemoteTargetOperation<>(CONTRACT, fields -> new Order(Math.toIntExact(fields.get("id")),
                    Scenario.values()[Math.toIntExact(fields.get("scenario"))]),
                    (order, trace) -> candidate(endpoint, order));
        }
    }

    private static List<Payable> orders(URI origin, String role, int port, boolean changedVersion, boolean changedFields) {
        var reports = new LinkedBlockingQueue<Report>();
        var results = new ArrayList<Payable>();
        var schema = changedVersion ? schema(2, List.of("KRW", "USD"))
                : changedFields ? schema(1, List.of("USD", "KRW")) : SCHEMA;
        objectRunner(origin, reports, role, port, schema).run(context -> {
            var endpoint = context.getBean(ExternalHttp.class).endpoint(ENDPOINT);
            Calculation calculation;
            if ("LOCAL".equals(role)) {
                var shadow = context.getBean(Shadow.class);
                calculation = order -> shadow.compare(CONTRACT.operation(), order,
                        (input, trace) -> original(endpoint, input), (input, trace) -> candidate(endpoint, input));
            } else {
                calculation = context.getBean(RemoteSource.class).register(CONTRACT,
                        (Order order) -> Map.of("id", (long) order.id(), "scenario", (long) order.scenario().ordinal()),
                        (order, trace) -> original(endpoint, order))::compare;
            }
            if (changedVersion || changedFields) {
                var order = new Order(changedVersion ? 510 : 511, changedVersion ? Scenario.SCHEMA_VERSION : Scenario.SCHEMA_FIELDS);
                results.add(new Payable(order, calculation.compare(order)));
                verify(next(reports), Status.REMOTE_CONTRACT_MISMATCH, true, false);
                assertThat(context.getBean(MeterRegistry.class).get("shadow.remote.http.attempts")
                        .tag("operation", CONTRACT.operation()).functionCounter().count()).isZero();
                return;
            }
            for (Scenario scenario : Scenario.examples()) {
                Order order = new Order(100 + scenario.ordinal(), scenario);
                results.add(new Payable(order, calculation.compare(order)));
                checkReport(next(reports), scenario);
            }
            try (var pool = TestExecutor.fixed(6)) {
                var pending = new ArrayList<Future<Payable>>();
                for (int index = 0; index < CONCURRENT; index++) {
                    Order order = new Order(200 + index, Scenario.MATCH);
                    pending.add(pool.submit(() -> new Payable(order, calculation.compare(order))));
                }
                for (Future<Payable> task : pending) {
                    results.add(task.get(10, TimeUnit.SECONDS));
                    checkReport(next(reports), Scenario.MATCH);
                }
            }
            assertThat(reports).isEmpty();
        });
        return results;
    }

    private static void checkReport(Report report, Scenario scenario) {
        boolean replayed = scenario == Scenario.MATCH || scenario == Scenario.MISMATCH;
        boolean candidateStarted = replayed || scenario == Scenario.CHANGED_REQUEST;
        verify(report, scenario.status(), candidateStarted, replayed);
        if (replayed) {
            assertThat(report.finalCheck().value()).isEqualTo(
                    scenario == Scenario.MATCH ? Report.Verdict.MATCH : Report.Verdict.MISMATCH);
        }
    }

    private static long original(ExternalHttp.Endpoint endpoint, Order order) throws Exception {
        byte[] body = response(endpoint, order, "");
        if (order.scenario().unsupported()) {
            assertThat(new String(body, StandardCharsets.UTF_8)).isNotEmpty();
            return FALLBACK;
        }
        Quote quote = quote(body);
        return quote.amount() * ("USD".equals(quote.currency()) ? 2 : 1) - (quote.applied() ? 17 : 0);
    }

    private static long candidate(ExternalHttp.Endpoint endpoint, Order order) throws Exception {
        if (order.scenario().unsupported() || order.scenario().contractError()) {
            throw new AssertionError("Invalid quote reached the candidate");
        }
        try {
            Quote quote = quote(response(endpoint, order, order.scenario() == Scenario.CHANGED_REQUEST ? "&changed=1" : ""));
            long converted = "KRW".equals(quote.currency()) ? quote.amount() : quote.amount() + quote.amount();
            long total = quote.applied() ? converted - 17 : converted;
            return order.scenario() == Scenario.MISMATCH ? total + 7 : total;
        } catch (ExternalReplay.Failure ignored) {
            return FALLBACK;
        }
    }

    private static byte[] response(ExternalHttp.Endpoint endpoint, Order order, String querySuffix) throws Exception {
        var response = endpoint.send("order-" + order.id(), "quote", "POST",
                "/quote/" + order.id() + "?case=" + order.scenario().name() + querySuffix,
                Map.of("Accept", "application/json"), new byte[0]);
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private static Quote quote(byte[] body) {
        var values = SCHEMA.decode(body).values();
        return new Quote(values.get(0), values.get(1) == 1, values.get(2) == 0 ? "KRW" : "USD");
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private record Quote(long amount, boolean applied, String currency) {
    }

    private record Order(int id, Scenario scenario) {
    }

    private record Payable(Order order, long value) {
    }

    @FunctionalInterface
    private interface Calculation {
        long compare(Order order) throws Exception;
    }

    private enum Scenario {
        MATCH, MISMATCH, CHANGED_REQUEST, EXTRA_FIELD, WRONG_TYPE, FORMATTING, DUPLICATE_FIELD,
        COOKIE_HEADER, SCHEMA_VERSION, SCHEMA_FIELDS;

        static List<Scenario> examples() {
            return List.of(MATCH, MISMATCH, CHANGED_REQUEST, EXTRA_FIELD, WRONG_TYPE, FORMATTING, DUPLICATE_FIELD, COOKIE_HEADER);
        }

        Status status() {
            return switch (this) {
                case MATCH, MISMATCH -> Status.COMPARED;
                case CHANGED_REQUEST -> Status.REPLAY_REQUEST_CHANGED;
                case SCHEMA_VERSION, SCHEMA_FIELDS -> Status.REMOTE_CONTRACT_MISMATCH;
                default -> Status.REPLAY_UNSUPPORTED_RESPONSE;
            };
        }

        boolean unsupported() {
            return status() == Status.REPLAY_UNSUPPORTED_RESPONSE;
        }

        boolean contractError() {
            return status() == Status.REMOTE_CONTRACT_MISMATCH;
        }
    }

    private record Delivery(int id, String method, String query, Quote quote) {
    }

    private static final class Ledger implements AutoCloseable {
        private final HttpServer server;
        private final java.util.concurrent.ExecutorService threads = TestExecutor.fixed(8);
        private final AtomicInteger sequence = new AtomicInteger(30_000);
        private final ConcurrentLinkedQueue<Delivery> deliveries = new ConcurrentLinkedQueue<>();

        Ledger() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            server.setExecutor(threads);
            server.createContext("/quote/", exchange -> {
                try (exchange) {
                    int id = Integer.parseInt(exchange.getRequestURI().getRawPath().substring("/quote/".length()));
                    String query = exchange.getRequestURI().getRawQuery();
                    Scenario scenario = Scenario.valueOf(query.split("[=&]")[1]);
                    long amount = sequence.incrementAndGet();
                    var quote = new Quote(amount, amount % 3 != 0, amount % 2 == 0 ? "KRW" : "USD");
                    deliveries.add(new Delivery(id, exchange.getRequestMethod(), query, quote));
                    String fields = " \"currency\":\"" + quote.currency() + "\", \"amount\":" + quote.amount()
                            + ", \"applied\":" + quote.applied();
                    String document = switch (scenario) {
                        case EXTRA_FIELD -> "{" + fields + ",\"authorization\":\"synthetic-sensitive\"}";
                        case WRONG_TYPE -> "{" + fields.replace("\"amount\":" + amount, "\"amount\":\"" + amount + "\"") + "}";
                        case FORMATTING -> "{" + fields;
                        case DUPLICATE_FIELD -> "{" + fields + ",\"amount\":1}";
                        default -> "{ " + fields + " }";
                    };
                    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
                    if (scenario == Scenario.COOKIE_HEADER) {
                        exchange.getResponseHeaders().set("Set-Cookie", "synthetic=excluded");
                    }
                    byte[] body = utf8(document);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        URI origin() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        void verify(List<Payable> results, int expectedCount) {
            assertThat(results).hasSize(expectedCount);
            assertThat(deliveries).hasSize(expectedCount);
            assertThat(deliveries.stream().map(delivery -> delivery.quote().amount()).distinct().count()).isEqualTo(expectedCount);
            for (Payable result : results) {
                List<Delivery> calls = deliveries.stream().filter(delivery -> delivery.id() == result.order().id()).toList();
                assertThat(calls).hasSize(1);
                Delivery call = calls.get(0);
                assertThat(call.method()).isEqualTo("POST");
                assertThat(call.query()).isEqualTo("case=" + result.order().scenario());
                Quote quote = call.quote();
                long expected = result.order().scenario().unsupported() ? FALLBACK
                        : quote.amount() * ("KRW".equals(quote.currency()) ? 1 : 2) - (quote.applied() ? 17 : 0);
                assertThat(result.value()).isEqualTo(expected);
            }
        }

        @Override
        public void close() {
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
