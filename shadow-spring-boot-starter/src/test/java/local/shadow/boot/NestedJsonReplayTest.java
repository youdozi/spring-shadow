package local.shadow.boot;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.ExternalReplay;
import local.shadow.ExternalReplay.ResponseSnapshot;
import local.shadow.HtmlValidationReport;
import local.shadow.Mode;
import local.shadow.Report;
import local.shadow.Report.Status;
import local.shadow.Shadow;
import local.shadow.TestExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.json.BasicJsonParser;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static local.shadow.ExternalReplay.utf8;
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

class NestedJsonReplayTest {
    private static final String QUOTE = "order-quote";
    private static final String BATCH = "order-batch";
    private static final RemoteContract CONTRACT = new RemoteContract("json-order", 1, Set.of("id", "scenario"), Set.of());
    private static final ExternalJsonSchema QUOTE_SCHEMA = quoteSchema(1, 4);
    private static final ExternalJsonSchema BATCH_SCHEMA = ExternalJsonSchema.array(1, array(item(), 4));
    private static final int CONCURRENT = 12;
    private static final long FALLBACK = -1;
    private static final int MAX_BODY = 16_384;

    @TempDir Path output;

    @Test
    void localOrdersMatchTheLoopbackLedger() throws Exception {
        try (var ledger = new Ledger()) {
            summarize("LOCAL", orders(ledger.origin(), "LOCAL", 0), ledger);
        }
    }

    @Test
    void separateSourceAndTargetJvmsMatchTheLedgerAndDenyDifferentContracts() throws Exception {
        verifyRemoteOrders(testClasspath(), testClasspath());
    }

    void verifyRemoteOrders(String sourceClasspath, String targetClasspath) throws Exception {
        try (var ledger = new Ledger()) {
            String token = UUID.randomUUID().toString().replace("-", "");
            Path targetLog = output.resolve("target.log");
            Process target = fork(targetClasspath, NestedJsonReplayTest.class, targetLog, token,
                    "TARGET", ledger.origin().toString(), "0");
            try {
                int port = awaitTarget(target, targetLog);
                Path sourceLog = output.resolve("source.log");
                Process source = fork(sourceClasspath, NestedJsonReplayTest.class, sourceLog, token, "SOURCE", ledger.origin().toString(),
                        Integer.toString(port));
                try {
                    assertThat(source.waitFor(40, TimeUnit.SECONDS)).isTrue();
                    assertThat(source.exitValue()).withFailMessage(() -> failureSummary(sourceLog)).isZero();
                    summarize("REMOTE", readResults(sourceLog), ledger);
                } finally {
                    stop(source);
                }
            } finally {
                stop(target);
            }
        }
    }

    @Test
    void priorTargetGetsNoStructuredPost() throws Exception {
        String baseline = System.getProperty("shadow.replay.baseline.classpath");
        org.junit.jupiter.api.Assumptions.assumeTrue(baseline != null);
        try (var ledger = new Ledger()) {
            String token = System.getenv().getOrDefault("EXTERNAL_REPLAY_TEST_TOKEN", "synthetic-test-token-only-for-loopback");
            Path targetLog = output.resolve("prior-target.log");
            Process target = fork(baseline, ExternalJsonReplayTest.class, targetLog, token,
                    "TARGET", ledger.origin().toString(), "0");
            try {
                int port = awaitTarget(target, targetLog);
                Result result = denied(ledger.origin(), port, Scenario.LEGACY, QUOTE_SCHEMA, 4096);
                ledger.verify(List.of(result));
                System.out.println("NESTED LEGACY orders=1 originalDeliveries=1 candidateDeliveries=0 remotePosts=0");
            } finally {
                stop(target);
            }
        }
    }

    @Test
    void oldTargetStillAcceptsExistingVersionThreeRecords() throws Exception {
        String baseline = System.getProperty("shadow.replay.baseline.classpath");
        org.junit.jupiter.api.Assumptions.assumeTrue(baseline != null);
        try (var ledger = new Ledger()) {
            String token = System.getenv().getOrDefault("EXTERNAL_REPLAY_TEST_TOKEN", "synthetic-test-token-only-for-loopback");
            Path targetLog = output.resolve("prior-nested-target.log");
            Process target = fork(baseline, NestedJsonReplayTest.class, targetLog, token,
                    "TARGET", ledger.origin().toString(), "0");
            try {
                List<Result> results = orders(ledger.origin(), "SOURCE", awaitTarget(target, targetLog));
                ledger.verify(results);
                long posts = results.stream().mapToInt(Result::remotePosts).sum();
                assertThat(posts).isPositive();
                System.out.printf("NESTED PRIOR_V3 orders=%d originalDeliveries=%d candidateDeliveries=0 remotePosts=%d%n",
                        results.size(), ledger.deliveries.size(), posts);
            } finally {
                stop(target);
            }
        }
    }

    @Test
    void localTapeAcceptsTheExactStructuredSizeAndRejectsOneByteLess() throws Exception {
        var key = new ExternalReplay.Digest(1, 2, 3, 4);
        int exact = 20 + new ExternalReplay.Entry(BATCH, key, key, BATCH_SCHEMA.decode(utf8("[]"))).bytes();
        try (var ledger = new Ledger()) {
            var results = new ArrayList<Result>();
            for (int bytes : List.of(exact, exact - 1)) {
                var reports = new LinkedBlockingQueue<Report>();
                var order = new Order(300 + bytes, Scenario.ROOT_EMPTY);
                configured(ledger.origin(), reports, "LOCAL", 0, QUOTE_SCHEMA, bytes).run(context -> {
                    var shadow = context.getBean(Shadow.class);
                    var http = context.getBean(ExternalHttp.class);
                    var lengths = new ConcurrentHashMap<Integer, Integer>();
                    long value = shadow.compare(CONTRACT.operation(), order,
                            (input, trace) -> original(http, input, lengths), (input, trace) -> candidate(http, input));
                    boolean fits = bytes == exact;
                    var report = next(reports);
                    verify(report, fits ? Status.COMPARED : Status.REPLAY_LIMIT_EXCEEDED, fits, fits);
                    results.add(new Result(order, value, report.status(), fits ? "MATCH" : "NONE", lengths.get(order.id()), 0));
                });
            }
            ledger.verify(results);
            System.out.printf("NESTED TAPE exactBytes=%d rejectedBytes=%d orders=2 originalDeliveries=2 candidateDeliveries=0%n",
                    exact, exact - 1);
        }
    }

    @Test
    void schemaRejectsExcessDepthAndExpandedSizeAndPreservesTypedArrays() {
        var primitives = ExternalJsonSchema.array(1, array(array(new ExternalJsonSchema.BooleanValue(), 2), 3));
        assertThat(new String(primitives.encode(primitives.decode(utf8("[[],[true,false],[true,true]]"))),
                StandardCharsets.UTF_8)).isEqualTo("[[],[true,false],[true,true]]");
        assertThrows(IllegalArgumentException.class, () -> primitives.decode(utf8("[[],[true,null]]")));
        assertThrows(IllegalArgumentException.class, () -> primitives.decode(utf8("[[],[true,true,true]]")));
        assertThrows(IllegalArgumentException.class, () -> primitives.decode(new byte[] {'[', (byte) 0xc0, ']'}));
        var enums = ExternalJsonSchema.array(1, array(new ExternalJsonSchema.EnumValue(List.of("A", "B")), 3));
        assertThat(new String(enums.encode(enums.decode(utf8("[\"B\",\"A\",\"B\"]"))), StandardCharsets.UTF_8))
                .isEqualTo("[\"B\",\"A\",\"B\"]");
        var fullRange = ExternalJsonSchema.array(1, array(new ExternalJsonSchema.IntegerValue(Long.MIN_VALUE, Long.MAX_VALUE), 2));
        assertThat(fullRange.decode(utf8("[-9223372036854775808,9223372036854775807]")).values())
                .containsExactly(2L, Long.MIN_VALUE, Long.MAX_VALUE);
        assertThrows(IllegalArgumentException.class, () -> fullRange.decode(utf8("[9223372036854775808]")));
        assertThrows(IllegalArgumentException.class, () -> array(item(), -1));
        assertThrows(IllegalArgumentException.class, () -> array(item(), 257));
        assertThrows(IllegalArgumentException.class, () -> object(member("same", item()), member("same", item())));
        ExternalJsonSchema.ArrayValue depth = array(new ExternalJsonSchema.BooleanValue(), 1);
        for (int index = 1; index < 7; index++) {
            depth = array(depth, 1);
        }
        assertThat(ExternalJsonSchema.array(1, depth).decode(utf8("[".repeat(7) + "true" + "]".repeat(7))).structured())
                .isTrue();
        var tooDeep = array(depth, 1);
        assertThrows(IllegalArgumentException.class, () -> ExternalJsonSchema.array(1, tooDeep));
        assertThat(ExternalJsonSchema.array(1, array(array(new ExternalJsonSchema.BooleanValue(), 32), 31))
                .decode(utf8("[]")).values()).containsExactly(0L);
        assertThrows(IllegalArgumentException.class, () -> ExternalJsonSchema.array(1,
                array(array(new ExternalJsonSchema.BooleanValue(), 32), 32)));
        assertThrows(IllegalArgumentException.class, () -> ExternalJsonSchema.array(1, array(array(item(), 32), 32)));
        assertThrows(IllegalArgumentException.class, () -> ExternalJsonSchema.array(1,
                array(array(new ExternalJsonSchema.EnumValue(List.of("A".repeat(32))), 20), 30)));
    }

    @Test
    void targetRejectsMalformedWireAndOutOfSchemaValuesBeforeAdmission() throws Exception {
        try (var ledger = new Ledger()) {
            configured(ledger.origin(), new LinkedBlockingQueue<>(), "TARGET", 0, QUOTE_SCHEMA, 4096)
                    .withUserConfiguration(TargetOperation.class).run(context -> {
                        var external = context.getBean(ExternalHttp.class);
                        int port = context.getBean(RemoteTarget.class).port();
                        String token = System.getenv().getOrDefault("EXTERNAL_REPLAY_TEST_TOKEN",
                                "synthetic-test-token-only-for-loopback");
                        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + RemoteWire.EXTERNAL_PATH))
                                .timeout(Duration.ofSeconds(2)).header("Authorization", "Bearer " + token)
                                .header("Content-Type", RemoteWire.CONTENT_TYPE)
                                .header(RemoteWire.EXTERNAL_CONTRACT, external.remoteIdentity())
                                .header(RemoteWire.EXTERNAL_OPERATION, CONTRACT.operation())
                                .header(RemoteWire.EXTERNAL_OPERATION_CONTRACT, CONTRACT.externalIdentity());
                        var key = new ExternalReplay.Digest(1, 2, 3, 4);
                        var entry = new ExternalReplay.Entry(BATCH, key, key, new ResponseSnapshot(1, List.of(5L), true));
                        var payload = new ExternalReplay.Payload(UUID.randomUUID(), List.of(entry));
                        var header = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
                        byte[] frame = RemoteWire.request(header, Map.of("id", 1L, "scenario", 0L), 4096, payload);
                        byte[] oversized = frame.clone();
                        ByteBuffer.wrap(oversized).putShort(oversized.length - Long.BYTES - Short.BYTES, (short) 1025);
                        var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                        try (var socket = new Socket("127.0.0.1", port)) {
                            socket.setSoTimeout(2000);
                            String headers = "Host: 127.0.0.1:" + port + "\r\n"
                                    + "Authorization: Bearer " + token + "\r\n"
                                    + "Content-Type: " + RemoteWire.CONTENT_TYPE + "\r\n"
                                    + RemoteWire.EXTERNAL_CONTRACT + ": " + external.remoteIdentity() + "\r\n"
                                    + RemoteWire.EXTERNAL_OPERATION + ": " + CONTRACT.operation() + "\r\n"
                                    + RemoteWire.EXTERNAL_OPERATION_CONTRACT + ": " + CONTRACT.externalIdentity() + "\r\n";
                            var wire = socket.getOutputStream();
                            wire.write(utf8("HEAD " + RemoteWire.EXTERNAL_PATH + " HTTP/1.1\r\n" + headers + "\r\n"));
                            wire.flush();
                            var response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                            assertThat(response.readLine()).startsWith("HTTP/1.1 204 ");
                            String line;
                            do {
                                line = response.readLine();
                                assertThat(line).isNotNull();
                            } while (!line.isEmpty());
                            wire.write(utf8("POST " + RemoteWire.EXTERNAL_PATH + " HTTP/1.1\r\n" + headers
                                    + "Content-Length: " + frame.length + "\r\n\r\n"));
                            wire.write(frame);
                            wire.flush();
                            assertThat(response.readLine()).as("POST response on the consent connection")
                                    .startsWith("HTTP/1.1 412 ");
                        }
                        assertThat(client.send(request.copy().method("HEAD", HttpRequest.BodyPublishers.ofByteArray(frame)).build(),
                                HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(400);
                        assertThat(client.send(request.copy().POST(HttpRequest.BodyPublishers.ofByteArray(oversized)).build(),
                                HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(400);
                        assertThat(context.getBean(MeterRegistry.class).get("shadow.remote.target.replay.peak").gauge().value())
                                .isZero();
                        assertThat(ledger.deliveries).isEmpty();
                        System.out.println("NESTED REJECT outOfSchema=412 oversizedFrame=400 targetAdmissions=0 deliveries=0");
                    });
        }
    }

    @Test
    void remoteWireChecksSizesBeforeSnapshotAllocationAndChecksSchemaBeforeCandidate() throws Exception {
        var header = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
        var key = new ExternalReplay.Digest(1, 2, 3, 4);
        var secondKey = new ExternalReplay.Digest(4, 3, 2, 1);
        var scalar = new ExternalReplay.Entry("quote", key, key, 3);
        var flat = new ExternalReplay.Entry("flat", new ExternalReplay.Digest(9, 0, 0, 0), key,
                new ResponseSnapshot(1, List.of(5L)));
        var array = new ExternalReplay.Entry(BATCH, secondKey, key, BATCH_SCHEMA.decode(utf8("[{\"sku\":\"A\",\"price\":5}]")));
        var payload = new ExternalReplay.Payload(UUID.randomUUID(), List.of(scalar, flat, array));
        int maxBytes = 20 + scalar.bytes() + Integer.BYTES + flat.bytes() + array.bytes();
        var settings = new ExternalReplay.Settings(3, maxBytes, true, Duration.ofSeconds(30));
        byte[] frame = RemoteWire.request(header, Map.of("id", 1L, "scenario", 1L), 4096, payload);
        assertThat(RemoteWire.readRequest(frame, settings).externalReplay()).isEqualTo(payload);
        assertThat(new String(frame, StandardCharsets.ISO_8859_1)).doesNotContain("price", "sku", "{\"");
        assertThrows(IOException.class, () -> RemoteWire.readRequest(frame,
                new ExternalReplay.Settings(3, maxBytes - 1, true, Duration.ofSeconds(30))));
        assertThrows(IOException.class, () -> RemoteWire.readRequest(Arrays.copyOf(frame, frame.length - 1), settings));
        byte[] oversized = frame.clone();
        ByteBuffer.wrap(oversized).putShort(oversized.length - 3 * Long.BYTES - Short.BYTES, (short) 1025);
        assertThrows(IOException.class, () -> RemoteWire.readRequest(oversized, settings));

        var rule = new ExternalHttp.Registration(BATCH, URI.create("http://127.0.0.1:19990"),
                Duration.ofSeconds(1), BATCH_SCHEMA, true);
        try (var http = new ExternalHttp(settings, List.of(rule))) {
            assertThat(http.permits(array)).isTrue();
            for (ResponseSnapshot invalid : List.of(new ResponseSnapshot(2, List.of(0L), true),
                    new ResponseSnapshot(1, List.of(0L)), new ResponseSnapshot(1, List.of(5L), true),
                    new ResponseSnapshot(1, List.of(-1L), true), new ResponseSnapshot(1, List.of(0L, 1L), true),
                    new ResponseSnapshot(1, List.of(1L, 0L, 10L), true), new ResponseSnapshot(1, List.of(1L, 5L), true))) {
                assertThat(http.permits(new ExternalReplay.Entry(BATCH, secondKey, key, invalid))).isFalse();
            }
        }
        var emptySchema = new ExternalJsonSchema(1, List.of(member("empty", object())));
        var empty = new ExternalReplay.Entry("x", key, key, emptySchema.decode(utf8("{\"empty\":{}}")));
        var emptyPayload = new ExternalReplay.Payload(payload.salt(), List.of(empty));
        assertThat(RemoteWire.readRequest(RemoteWire.request(header, Map.of(), 4096, emptyPayload), settings).externalReplay())
                .isEqualTo(emptyPayload);
    }

    public static void main(String[] args) throws Exception {
        URI origin = URI.create(args[1]);
        int port = Integer.parseInt(args[2]);
        if ("TARGET".equals(args[0])) {
            configured(origin, new LinkedBlockingQueue<>(), "TARGET", port, QUOTE_SCHEMA, 4096)
                    .withUserConfiguration(TargetOperation.class).run(context -> {
                        System.out.println("READY " + context.getBean(RemoteTarget.class).port());
                        System.out.flush();
                        System.in.read();
                    });
        } else {
            var results = new ArrayList<>(orders(origin, "SOURCE", port));
            results.add(denied(origin, port, Scenario.VERSION, quoteSchema(2, 4), 4096));
            results.add(denied(origin, port, Scenario.STRUCTURE, quoteSchema(1, 5), 4096));
            results.add(denied(origin, port, Scenario.LIMIT, QUOTE_SCHEMA, 8192));
            for (Result result : results) {
                System.out.printf("RESULT %d %s %d %s %s %d %d%n", result.order().id(), result.order().scenario(),
                        result.value(), result.status(), result.verdict(), result.bodyBytes(), result.remotePosts());
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TargetOperation {
        @Bean
        RemoteTargetOperation<Order, Long> nestedOrder(ExternalHttp http) {
            return new RemoteTargetOperation<>(CONTRACT, fields -> new Order(Math.toIntExact(fields.get("id")),
                    Scenario.values()[Math.toIntExact(fields.get("scenario"))]), (order, trace) -> candidate(http, order));
        }
    }

    private static ApplicationContextRunner configured(URI origin, LinkedBlockingQueue<Report> reports, String role,
                                                       int port, ExternalJsonSchema quoteSchema, int bytes) {
        return runner(origin, reports, role, port, true, 16, bytes)
                .withPropertyValues("shadow.timeout=4s", "shadow.workers=4")
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean("nestedQuote", ExternalHttp.Registration.class,
                        () -> new ExternalHttp.Registration(QUOTE, origin, Duration.ofSeconds(2), quoteSchema, true))
                .withBean("nestedBatch", ExternalHttp.Registration.class,
                        () -> new ExternalHttp.Registration(BATCH, origin, Duration.ofSeconds(2), BATCH_SCHEMA, true));
    }

    private static List<Result> orders(URI origin, String role, int port) {
        var reports = new LinkedBlockingQueue<Report>();
        List<Result> results = new ArrayList<>();
        configured(origin, reports, role, port, QUOTE_SCHEMA, 4096).run(context -> {
            var http = context.getBean(ExternalHttp.class);
            var shadow = context.getBean(Shadow.class);
            boolean local = "LOCAL".equals(role);
            var receivedLengths = new ConcurrentHashMap<Integer, Integer>();
            var source = local ? null : context.getBean(RemoteSource.class).register(CONTRACT,
                    (Order order) -> Map.of("id", (long) order.id(), "scenario", (long) order.scenario().ordinal()),
                    (order, trace) -> original(http, order, receivedLengths));
            Calculation calculation = local ? order -> shadow.compare(CONTRACT.operation(), order,
                    (input, trace) -> original(http, input, receivedLengths), (input, trace) -> candidate(http, input))
                    : source::compare;
            var meters = context.getBean(MeterRegistry.class);
            var html = new HtmlValidationReport("합성 주문 JSON 재생", "원본", "후보", local ? "LOCAL" : "REMOTE",
                    new HtmlValidationReport.Criteria(1, 0, 100, 0), 64, Mode.BOTH, Map.of());
            for (Scenario scenario : Scenario.examples()) {
                var order = new Order(100 + scenario.ordinal(), scenario);
                int before = local ? 0 : posts(meters);
                long value = calculation.compare(order);
                Report report = next(reports);
                html.collect(report);
                int remotePosts = local ? 0 : posts(meters) - before;
                assertThat(remotePosts).isEqualTo(!local && !scenario.invalid() ? 1 : 0);
                results.add(checked(order, value, report, receivedLengths.get(order.id()), remotePosts));
            }
            int before = local ? 0 : posts(meters);
            try (var pool = TestExecutor.fixed(6)) {
                var pending = new ArrayList<Future<Long>>();
                for (int index = 0; index < CONCURRENT; index++) {
                    var order = new Order(200 + index, Scenario.MATCH);
                    pending.add(pool.submit(() -> calculation.compare(order)));
                }
                for (int index = 0; index < CONCURRENT; index++) {
                    var order = new Order(200 + index, Scenario.MATCH);
                    Report report = next(reports);
                    html.collect(report);
                    results.add(checked(order, pending.get(index).get(10, TimeUnit.SECONDS), report,
                            receivedLengths.get(order.id()), local ? 0 : 1));
                }
            }
            assertThat(reports).isEmpty();
            if (!local) {
                assertThat(posts(meters) - before).isEqualTo(CONCURRENT);
            }
            String samples = System.getenv("SHADOW_NESTED_SAMPLE_DIR");
            if (samples != null) {
                Path file = Path.of(samples, local ? "local.html" : "remote.html");
                assertThat(html.write(file, shadow)).isEqualTo(HtmlValidationReport.Decision.HOLD);
                assertThat(Files.readString(file)).contains("최종 / 시간 제외 또는 비교 오류");
            }
        });
        return results;
    }

    private static Result denied(URI origin, int port, Scenario scenario, ExternalJsonSchema schema, int bytes) {
        var reports = new LinkedBlockingQueue<Report>();
        var order = new Order(500 + scenario.ordinal(), scenario);
        var results = new ArrayList<Result>();
        configured(origin, reports, "SOURCE", port, schema, bytes).run(context -> {
            var http = context.getBean(ExternalHttp.class);
            var lengths = new ConcurrentHashMap<Integer, Integer>();
            var comparison = context.getBean(RemoteSource.class).register(CONTRACT,
                    (Order input) -> Map.of("id", (long) input.id(), "scenario", (long) input.scenario().ordinal()),
                    (input, trace) -> original(http, input, lengths));
            long value = comparison.compare(order);
            Report report = next(reports);
            verify(report, Status.REMOTE_CONTRACT_MISMATCH, true, false);
            int remotePosts = posts(context.getBean(MeterRegistry.class));
            assertThat(remotePosts).isZero();
            results.add(new Result(order, value, report.status(), "NONE", lengths.get(order.id()), remotePosts));
        });
        return results.get(0);
    }

    private static int posts(MeterRegistry meters) {
        return (int) meters.get("shadow.remote.http.attempts").tag("operation", CONTRACT.operation()).functionCounter().count();
    }

    private static Result checked(Order order, long value, Report report, int bodyBytes, int remotePosts) {
        Scenario scenario = order.scenario();
        boolean replayed = !scenario.invalid() && scenario != Scenario.CHANGED;
        Status status = scenario.invalid() ? Status.REPLAY_UNSUPPORTED_RESPONSE
                : replayed ? Status.COMPARED : Status.REPLAY_REQUEST_CHANGED;
        verify(report, status, !scenario.invalid(), replayed);
        if (replayed) {
            assertThat(report.finalCheck().value()).isEqualTo(
                    scenario == Scenario.DIFFERENCE ? Report.Verdict.MISMATCH : Report.Verdict.MATCH);
        }
        return new Result(order, value, status, replayed ? report.finalCheck().value().name() : "NONE", bodyBytes, remotePosts);
    }

    private static long original(ExternalHttp http, Order order, Map<Integer, Integer> lengths) throws Exception {
        byte[] body = response(http, order, "");
        lengths.put(order.id(), body.length);
        return order.scenario().invalid() ? FALLBACK : calculate(order, body);
    }

    private static long candidate(ExternalHttp http, Order order) throws Exception {
        if (order.scenario().invalid() || order.scenario().ordinal() >= Scenario.VERSION.ordinal()) {
            throw new AssertionError("Incompatible response reached candidate");
        }
        try {
            byte[] body = response(http, order, order.scenario() == Scenario.CHANGED ? "&changed=1" : "");
            return calculate(order, body) + (order.scenario() == Scenario.DIFFERENCE ? 7 : 0);
        } catch (ExternalReplay.Failure ignored) {
            return FALLBACK;
        }
    }

    private static byte[] response(ExternalHttp http, Order order, String suffix) throws Exception {
        return http.endpoint(order.scenario().batch() ? BATCH : QUOTE)
                .send("order-" + order.id(), "pricing", "POST", "/quote/" + order.id() + "?case=" + order.scenario() + suffix,
                        Map.of("Accept", "application/json"), new byte[0]).body();
    }

    private static long calculate(Order order, byte[] body) {
        String json = new String(body, StandardCharsets.UTF_8);
        var parser = new BasicJsonParser();
        if (order.scenario().batch()) {
            return subtotal(parser.parseList(json));
        }
        Map<?, ?> quote = parser.parseMap(json);
        Map<?, ?> price = (Map<?, ?>) quote.get("price");
        Map<?, ?> discount = (Map<?, ?>) quote.get("discount");
        long total = ((Number) price.get("base")).longValue() * ("KRW".equals(price.get("currency")) ? 1 : 2)
                + subtotal((List<?>) quote.get("items"));
        if (Boolean.parseBoolean(discount.get("applied").toString())) {
            total -= ((Number) discount.get("amount")).longValue();
        }
        var matrix = (List<?>) quote.get("fees");
        for (int row = 0; row < matrix.size(); row++) {
            var fees = (List<?>) matrix.get(row);
            for (int col = 0; col < fees.size(); col++) {
                total += (row + 1L) * (col + 1L) * ((Number) fees.get(col)).longValue();
            }
        }
        return total;
    }

    private static long subtotal(List<?> items) {
        long total = 0;
        for (int index = 0; index < items.size(); index++) {
            var item = (Map<?, ?>) items.get(index);
            long price = ((Number) item.get("price")).longValue();
            total += (index + 1L) * price * ("A".equals(item.get("sku")) ? 1 : 3);
        }
        return total;
    }

    private static ExternalJsonSchema quoteSchema(int version, int itemLimit) {
        return new ExternalJsonSchema(version, List.of(
                member("price", object(new ExternalJsonSchema.IntegerField("base", 1, 900_000),
                        new ExternalJsonSchema.EnumField("currency", List.of("KRW", "USD")))),
                member("discount", object(new ExternalJsonSchema.BooleanField("applied"),
                        new ExternalJsonSchema.IntegerField("amount", 0, 100))),
                member("items", array(item(), itemLimit)),
                member("fees", array(array(new ExternalJsonSchema.IntegerValue(-10, 10), 3), 3))));
    }

    private static ExternalJsonSchema.ObjectValue item() {
        return object(new ExternalJsonSchema.EnumField("sku", List.of("A", "B")),
                new ExternalJsonSchema.IntegerField("price", 1, 900_000));
    }

    private static ExternalJsonSchema.ObjectValue object(ExternalJsonSchema.Field... fields) {
        return new ExternalJsonSchema.ObjectValue(List.of(fields));
    }

    private static ExternalJsonSchema.Member member(String name, ExternalJsonSchema.Value value) {
        return new ExternalJsonSchema.Member(name, value);
    }

    private static ExternalJsonSchema.ArrayValue array(ExternalJsonSchema.Value value, int maxItems) {
        return new ExternalJsonSchema.ArrayValue(value, maxItems);
    }

    private static List<Result> readResults(Path log) throws IOException {
        try (var lines = Files.lines(log)) {
            return lines.filter(line -> line.startsWith("RESULT ")).map(line -> {
                String[] parts = line.split(" ");
                return new Result(new Order(Integer.parseInt(parts[1]), Scenario.valueOf(parts[2])),
                        Long.parseLong(parts[3]), Status.valueOf(parts[4]), parts[5],
                        Integer.parseInt(parts[6]), Integer.parseInt(parts[7]));
            }).toList();
        }
    }

    private static void summarize(String role, List<Result> results, Ledger ledger) {
        assertThat(results).hasSize(Scenario.examples().size() + CONCURRENT + ("REMOTE".equals(role) ? 3 : 0));
        ledger.verify(results);
        for (Result result : results) {
            System.out.printf("NESTED CASE %s %d %s %s %s %d %d %d%n", role, result.order().id(), result.order().scenario(),
                    result.status(), result.verdict(), result.value(), result.bodyBytes(), result.remotePosts());
        }
        System.out.printf("NESTED %s orders=%d originalDeliveries=%d candidateDeliveries=0 concurrent=%d remotePosts=%d%n",
                role, results.size(), ledger.deliveries.size(), CONCURRENT, results.stream().mapToInt(Result::remotePosts).sum());
    }

    @FunctionalInterface
    private interface Calculation {
        long compare(Order order) throws Exception;
    }

    private enum Scenario {
        MATCH, DIFFERENCE, EMPTY, ROOT, ROOT_EMPTY, MAX_ARRAY, MAX_BYTES, DUPLICATE, UNKNOWN, MISSING, WRONG_TYPE,
        ARRAY_EXCESS, BODY_EXCESS, CHANGED, VERSION, STRUCTURE, LIMIT, LEGACY;

        static List<Scenario> examples() {
            return List.of(values()).subList(0, VERSION.ordinal());
        }

        boolean invalid() { return ordinal() >= DUPLICATE.ordinal() && ordinal() <= BODY_EXCESS.ordinal(); }

        boolean batch() { return this == ROOT || this == ROOT_EMPTY; }
    }

    private record Order(int id, Scenario scenario) { }

    private record Result(Order order, long value, Status status, String verdict, int bodyBytes, int remotePosts) { }

    private record Item(long price, String sku) {
        String json() { return "{\"sku\":\"" + sku + "\",\"price\":" + price + "}"; }
    }

    private record Delivery(int id, String method, String query, long expected, int bodyBytes) { }

    private static final class Ledger implements AutoCloseable {
        private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        private final java.util.concurrent.ExecutorService threads = TestExecutor.cached();
        private final ConcurrentLinkedQueue<Delivery> deliveries = new ConcurrentLinkedQueue<>();

        Ledger() throws IOException {
            server.setExecutor(threads);
            server.createContext("/quote/", exchange -> {
                try (exchange) {
                    int id = Integer.parseInt(exchange.getRequestURI().getRawPath().substring("/quote/".length()));
                    String query = exchange.getRequestURI().getRawQuery();
                    Scenario scenario = Scenario.valueOf(query.split("[=&]")[1]);
                    long base = id * 11L;
                    boolean krw = id % 2 == 0;
                    boolean applied = id % 3 != 0;
                    var a = new Item(id + 17L, "A");
                    var b = new Item(id + 2L, "B");
                    List<Item> items = switch (scenario) {
                        case EMPTY, ROOT_EMPTY -> List.of();
                        case MAX_ARRAY -> List.of(a, b, b, a);
                        case ARRAY_EXCESS -> List.of(a, b, b, a, a);
                        default -> id % 2 == 0 ? List.of(a, b, b) : List.of(b, b, a);
                    };
                    String itemJson = "[" + String.join(",", items.stream().map(Item::json).toList()) + "]";
                    String price = switch (scenario) {
                        case DUPLICATE -> "\"base\":1,\"base\":" + base + ",";
                        case UNKNOWN -> "\"privateField\":\"synthetic-excluded\",\"base\":" + base + ",";
                        case MISSING -> "";
                        case WRONG_TYPE -> "\"base\":\"" + base + "\",";
                        default -> "\"base\":" + base + ",";
                    };
                    long fee = id % 7;
                    String fees = scenario == Scenario.EMPTY ? "[]" : "[[" + fee + "],[],[2,3,2]]";
                    String document = scenario.batch() ? itemJson : "{\"price\":{" + price + "\"currency\":\""
                            + (krw ? "KRW" : "USD") + "\"},\"items\":" + itemJson
                            + ",\"fees\":" + fees + ",\"discount\":{\"applied\":" + applied + ",\"amount\":17}}";
                    if (scenario == Scenario.MAX_BYTES || scenario == Scenario.BODY_EXCESS) {
                        int size = scenario == Scenario.MAX_BYTES ? MAX_BODY : MAX_BODY + 1;
                        document = " ".repeat(size - document.length()) + document;
                    }
                    long expected = 0;
                    for (int index = 0; index < items.size(); index++) {
                        Item item = items.get(index);
                        expected += (index + 1L) * item.price() * (item == a ? 1 : 3);
                    }
                    if (!scenario.batch()) {
                        expected += base * (krw ? 1 : 2) - (applied ? 17 : 0)
                                + (scenario == Scenario.EMPTY ? 0 : fee + 42);
                    }
                    byte[] body = utf8(document);
                    deliveries.add(new Delivery(id, exchange.getRequestMethod(), query,
                            scenario.invalid() ? FALLBACK : expected, body.length));
                    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        URI origin() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        void verify(List<Result> results) {
            assertThat(deliveries).hasSize(results.size());
            assertThat(results.stream().map(result -> result.order().id())).doesNotHaveDuplicates();
            for (Result result : results) {
                var calls = deliveries.stream().filter(delivery -> delivery.id() == result.order().id()).toList();
                assertThat(calls).hasSize(1);
                Delivery delivery = calls.get(0);
                assertThat(delivery.method()).isEqualTo("POST");
                assertThat(delivery.query()).isEqualTo("case=" + result.order().scenario());
                assertThat(result.value()).as("ledger result for %s", result.order()).isEqualTo(delivery.expected());
                assertThat(result.bodyBytes()).isEqualTo(delivery.bodyBytes());
            }
        }

        @Override
        public void close() {
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
