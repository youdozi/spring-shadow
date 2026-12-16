package local.shadow.boot;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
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
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import local.shadow.ExternalReplay;
import local.shadow.ExternalReplay.ResponseSnapshot;
import local.shadow.HtmlValidationReport;
import local.shadow.Mode;
import local.shadow.Report;
import local.shadow.Report.Status;
import local.shadow.Report.Verdict;
import local.shadow.Shadow;
import local.shadow.TestExecutor;
import local.shadow.boot.ExternalJsonSchema.ArrayValue;
import local.shadow.boot.ExternalJsonSchema.DecimalValue;
import local.shadow.boot.ExternalJsonSchema.Member;
import local.shadow.boot.ExternalJsonSchema.NullableValue;
import local.shadow.boot.ExternalJsonSchema.ObjectValue;
import local.shadow.boot.ExternalJsonSchema.StringValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;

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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ExtendedJsonReplayTest {
    private static final String REGISTRATION = "extended-quote";
    private static final String VALUE_MARKER = "합성전용🧾";
    private static final RemoteContract CONTRACT = new RemoteContract(
            "extended-order", 1, Set.of("id", "scenario"), Set.of());
    private static final ExternalJsonSchema SCHEMA = schema(64);
    private static final JsonFactory PARSER = new JsonFactory();
    private static final int CONCURRENT = 12;

    @TempDir Path output;

    @Test
    void stringsUseStrictUnicodeAndUtf8ByteLimits() {
        var fourBytes = ExternalJsonSchema.root(1, new StringValue(4));
        for (String encoded : List.of("\"\"", "\"null\"", "\"한 \"", "\"\\uD83E\\uDDFE\"", "\"\\t\\n\\\\\\\"\"")) {
            var snapshot = fourBytes.decode(utf8(encoded));
            assertThat(fourBytes.accepts(snapshot)).isTrue();
        }
        assertThat(fourBytes.decode(utf8("\"\\uD83E\\uDDFE\"")).json()).isEqualTo("\"🧾\"");
        assertThat(fourBytes.decode(utf8("\"\\u0000\\r\\b\\t\"")).json()).isEqualTo("\"\\u0000\\r\\b\\t\"");
        for (String bad : List.of("\"한글\"", "\"🧾 \"", "\"\\uD800\"", "\"\\uDC00\"",
                "\"\\uD800x\"", "\"\\uDC00\\uD800\"", "\"\\uZZZZ\"", "\"\n\"", "null", "0", "{}")) {
            assertThrows(IllegalArgumentException.class, () -> fourBytes.decode(utf8(bad)));
        }
        assertThrows(IllegalArgumentException.class,
                () -> fourBytes.decode(new byte[] { '"', (byte) 0xC0, (byte) 0xAF, '"' }));
        var largest = ExternalJsonSchema.root(1, new StringValue(2048));
        String escaped = "\"" + "\\u0000".repeat(2048) + "\"";
        assertThat(largest.encode(largest.decode(utf8(escaped)))).isEqualTo(utf8(escaped));
        assertThrows(IllegalArgumentException.class,
                () -> largest.decode(utf8(" ".repeat(16_384) + "\"\"")));
        assertThrows(IllegalArgumentException.class, () -> new StringValue(2049));
        assertThat(ExternalJsonSchema.root(1, new StringValue(0)).decode(utf8("\"\"")).json()).isEqualTo("\"\"");
    }

    @Test
    void decimalsKeepTheBoundedOriginalTokenIncludingExponentAndSignedZero() {
        var decimal = ExternalJsonSchema.root(1, new DecimalValue());
        for (String number : List.of("0", "-0", "0.1", "-0.00", "1.2300e+02", "1E-128", "1e128",
                "0.12345678901234567890123456789012345678", "-99999999999999999999999999999999999999")) {
            assertThat(decimal.encode(decimal.decode(utf8(number)))).isEqualTo(utf8(number));
        }
        for (String bad : List.of("NaN", "Infinity", "-Infinity", "\"0.1\"", "1e129", "1E-129", "1.1e-128",
                "0e999999999999999999999", "123456789012345678901234567890123456789",
                "1e+" + "0".repeat(45) + "1", "null", "+1", "01", "1.", ".1", "1 2")) {
            var error = assertThrows(IllegalArgumentException.class, () -> decimal.decode(utf8(bad)));
            assertThat(error).hasNoCause().hasMessage("External JSON response does not match its registered schema");
        }
    }

    @Test
    void nullableValuesStayDistinctAndRequiredAndSchemaBudgetsApplyThroughWrappers() {
        var schema = ExternalJsonSchema.root(1, new NullableValue(new ArrayValue(new NullableValue(new StringValue(4)), 3)));
        for (String document : List.of("null", "[]", "[null,\"\",\"null\"]")) {
            assertThat(schema.encode(schema.decode(utf8(document)))).isEqualTo(utf8(document));
        }
        assertThrows(IllegalArgumentException.class, () -> SCHEMA.decode(utf8("{\"items\":[],\"quote\":{},\"memo\":null}")));
        assertThrows(IllegalArgumentException.class, () -> SCHEMA.decode(utf8(document(new Order(10, Scenario.MATCH), 1)
                .replace(", \"missingNote\":null", ""))));
        assertThrows(IllegalArgumentException.class, () -> new NullableValue(new NullableValue(new DecimalValue())));
        assertThrows(IllegalArgumentException.class, () -> ExternalJsonSchema.root(1,
                new ArrayValue(new StringValue(2048), 2)));
        assertThrows(IllegalArgumentException.class, () -> ExternalJsonSchema.root(1,
                new ArrayValue(new ArrayValue(new NullableValue(new StringValue(0)), 64), 16)));
        ExternalJsonSchema.Value nested = new NullableValue(new DecimalValue());
        for (int level = 0; level < 7; level++) {
            nested = new ArrayValue(nested, 1);
        }
        var valid = nested;
        assertThat(ExternalJsonSchema.root(1, valid).decode(utf8("[".repeat(7) + "null" + "]".repeat(7))).json())
                .isEqualTo("[".repeat(7) + "null" + "]".repeat(7));
        assertThrows(IllegalArgumentException.class, () -> ExternalJsonSchema.root(1, new ArrayValue(valid, 1)));
    }

    @Test
    void versionFourCanMixOlderSnapshotsAndAccountsForUtf8Bytes() throws Exception {
        var key = new ExternalReplay.Digest(1, 2, 3, 4);
        var string = ExternalJsonSchema.root(1, new StringValue(4));
        var extended = new ExternalReplay.Entry("text", key, key, string.decode(utf8("\"🧾\"")));
        var scalar = new ExternalReplay.Entry("number", new ExternalReplay.Digest(4, 3, 2, 1), key, 5);
        var object = new ExternalReplay.Entry("object", new ExternalReplay.Digest(1, 4, 2, 3), key,
                new ResponseSnapshot(1, List.of(7L)));
        var nested = new ExternalReplay.Entry("nested", new ExternalReplay.Digest(3, 1, 4, 2), key,
                new ResponseSnapshot(2, List.of(0L), true));
        var payload = new ExternalReplay.Payload(UUID.randomUUID(), List.of(scalar, object, nested, extended));
        var header = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
        byte[] request = RemoteWire.request(header, Map.of(), 4096, payload);
        var settings = new ExternalReplay.Settings(16, 4096, true, Duration.ofSeconds(1));
        assertThat(RemoteWire.readRequest(request, settings).externalReplay()).isEqualTo(payload);
        int replayOffset = RemoteWire.request(header, Map.of(), 4096).length;
        assertThat(ByteBuffer.wrap(request).getInt(replayOffset)).isEqualTo(4);
        assertThat(request.length - replayOffset).isEqualTo(Integer.BYTES + 20 + Integer.BYTES
                + payload.entries().stream().mapToInt(ExternalReplay.Entry::bytes).sum());
        assertThat(payload.toString()).doesNotContain("🧾");
        assertThat(extended.response().toString()).doesNotContain("🧾");
        assertThat(string.accepts(new ResponseSnapshot(1, "\"\\uD83E\\uDDFE\""))).isFalse();
        assertThrows(IllegalArgumentException.class, () -> string.encode(new ResponseSnapshot(1, "null")));
        byte[] downgraded = request.clone();
        ByteBuffer.wrap(downgraded).putInt(replayOffset, 3);
        assertThrows(IOException.class, () -> RemoteWire.readRequest(downgraded, settings));
    }

    @Test
    void localTapeLimitCountsUtf8BytesAndTheExtendedTag() throws Exception {
        try (var ledger = new Ledger()) {
            var order = new Order(45, Scenario.MATCH);
            var key = new ExternalReplay.Digest(1, 2, 3, 4);
            int exact = 20 + new ExternalReplay.Entry(REGISTRATION, key, key,
                    SCHEMA.decode(utf8(document(order, 1)))).bytes();
            for (int max : List.of(exact - 1, exact)) {
                var reports = new LinkedBlockingQueue<Report>();
                var input = new Order(max == exact ? 46 : 45, Scenario.MATCH);
                configured(ledger.origin(), "LOCAL", 0, reports, SCHEMA, max, true).run(context -> {
                    var http = context.getBean(ExternalHttp.class);
                    long value = context.getBean(Shadow.class).compare(CONTRACT.operation(), input,
                            (request, trace) -> baseline(http, request), (request, trace) -> candidate(http, request));
                    assertThat(value).isEqualTo(input.id());
                    boolean fits = max == exact;
                    verify(next(reports), fits ? Status.COMPARED : Status.REPLAY_LIMIT_EXCEEDED, fits, fits);
                });
            }
            ledger.verify(Set.of(45L, 46L));
        }
    }

    @Test
    void localOrdersAreRecomputedAgainstAnIndependentLedgerAndOtelIsRedacted() throws Exception {
        var spans = new ConcurrentLinkedQueue<SpanData>();
        var exporter = new SpanExporter() {
            @Override public CompletableResultCode export(Collection<SpanData> batch) {
                spans.addAll(batch);
                return CompletableResultCode.ofSuccess();
            }
            @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            @Override public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
        };
        var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        var telemetry = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
        try (provider; var ledger = new Ledger()) {
            var results = orders(ledger.origin(), "LOCAL", 0, telemetry);
            summarize("LOCAL", results, ledger);
            assertThat(spans).anySatisfy(span -> assertThat(span.getAttributes()
                    .get(AttributeKey.booleanKey("shadow.external.replay.comparison"))).isTrue());
            for (var span : spans) {
                assertThat(span.getAttributes().toString() + span.getEvents() + span.getName())
                        .doesNotContain(VALUE_MARKER, "missingNote");
            }
        }
    }

    @Test
    void separateSourceAndTargetJvmsRecomputeAndRejectAChangedConstraint() throws Exception {
        verifyRemoteOrders(testClasspath(), testClasspath());
    }

    void verifyRemoteOrders(String sourceClasspath, String targetClasspath) throws Exception {
        try (var ledger = new Ledger()) {
            String token = UUID.randomUUID().toString().replace("-", "");
            Path targetLog = output.resolve("target.log");
            Process target = fork(targetClasspath, ExtendedJsonReplayTest.class, targetLog, token,
                    "TARGET", ledger.origin().toString(), "0");
            try {
                int port = awaitTarget(target, targetLog);
                Path sourceLog = output.resolve("source.log");
                Process source = fork(sourceClasspath, ExtendedJsonReplayTest.class, sourceLog, token, "SOURCE", ledger.origin().toString(),
                        Integer.toString(port));
                try {
                    assertThat(source.waitFor(45, TimeUnit.SECONDS)).isTrue();
                    assertThat(source.exitValue()).withFailMessage(() -> failureSummary(sourceLog)).isZero();
                    List<Result> results;
                    try (var lines = Files.lines(sourceLog)) {
                        results = lines.filter(line -> line.startsWith("RESULT ")).map(Result::parse).toList();
                    }
                    summarize("REMOTE", results, ledger);
                    assertThat(Files.readString(sourceLog)).doesNotContain(VALUE_MARKER, token);
                    assertThat(Files.readString(targetLog)).doesNotContain(VALUE_MARKER, token);
                } finally {
                    stop(source);
                }
            } finally {
                stop(target);
            }
        }
    }

    @Test
    void targetChecksExtendedJsonBeforeAdmittingTheCandidate() throws Exception {
        try (var ledger = new Ledger()) {
            configured(ledger.origin(), "TARGET", 0, new LinkedBlockingQueue<>(), SCHEMA, 4096, true)
                    .withUserConfiguration(TargetOperation.class).run(context -> {
                        int port = context.getBean(RemoteTarget.class).port();
                        var http = context.getBean(ExternalHttp.class);
                        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + RemoteWire.EXTERNAL_PATH))
                                .timeout(Duration.ofSeconds(2))
                                .header("Authorization", "Bearer " + System.getenv().getOrDefault("EXTERNAL_REPLAY_TEST_TOKEN",
                                        "synthetic-test-token-only-for-loopback"))
                                .header("Content-Type", RemoteWire.CONTENT_TYPE)
                                .header(RemoteWire.EXTERNAL_CONTRACT, http.remoteIdentity())
                                .header(RemoteWire.EXTERNAL_OPERATION, CONTRACT.operation())
                                .header(RemoteWire.EXTERNAL_OPERATION_CONTRACT, CONTRACT.externalIdentity());
                        var key = new ExternalReplay.Digest(1, 2, 3, 4);
                        var header = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
                        var salt = UUID.randomUUID();
                        var fields = Map.of("id", 1L, "scenario", 0L);
                        var order = new Order(1, Scenario.MATCH);
                        var canonical = SCHEMA.decode(utf8(document(order, 1)));
                        var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                        for (String invalid : List.of(
                                canonical.json().replace("E+0", "E+129"),
                                canonical.json().replace("E+0", "E-128"),
                                canonical.json().replace(VALUE_MARKER, "x".repeat(65)),
                                canonical.json().replace(VALUE_MARKER, "\\uD800"),
                                canonical.json().replace("\"missingNote\":null,", ""),
                                "[".repeat(12) + "null" + "]".repeat(12),
                                canonical.json().replace("\"memo\":", "\"privateField\":\"unregistered\",\"memo\":"),
                                " " + canonical.json())) {
                            var entry = new ExternalReplay.Entry(REGISTRATION, key, key, new ResponseSnapshot(1, invalid));
                            assertThat(post(client, request, RemoteWire.request(header, fields, 4096,
                                    new ExternalReplay.Payload(salt, List.of(entry))))).isEqualTo(412);
                        }
                        var entry = new ExternalReplay.Entry(REGISTRATION, key, key, canonical);
                        byte[] valid = RemoteWire.request(header, fields, 4096,
                                new ExternalReplay.Payload(salt, List.of(entry)));
                        byte[] invalidUtf8 = valid.clone();
                        invalidUtf8[valid.length - 1] = (byte) 0xff;
                        byte[] oversized = valid.clone();
                        ByteBuffer.wrap(oversized).putShort(valid.length - utf8(canonical.json()).length - 2,
                                (short) 16_385);
                        byte[] unsupported = valid.clone();
                        ByteBuffer.wrap(unsupported).putInt(RemoteWire.request(header, fields, 4096).length, 5);
                        for (byte[] malformed : List.of(invalidUtf8, oversized, unsupported)) {
                            assertThat(post(client, request, malformed)).isEqualTo(400);
                        }
                        assertThat(context.getBean(MeterRegistry.class).get("shadow.remote.target.replay.peak").gauge().value())
                                .isZero();
                        ledger.verify(Set.of());
                        System.out.println("EXTENDED TARGET schemaRejected=8 malformedRejected=3 admissions=0");
                    });
        }
    }

    @Test
    void oldTargetRejectsNewContractsBeforeTheSourceSendsTheBody() throws Exception {
        String oldClasspath = System.getProperty("shadow.replay.baseline.classpath");
        assumeTrue(oldClasspath != null);
        try (var ledger = new Ledger()) {
            String token = System.getenv().getOrDefault("EXTERNAL_REPLAY_TEST_TOKEN", "synthetic-test-token-only-for-loopback");
            Path log = output.resolve("old-target.log");
            Process target = fork(oldClasspath, NestedJsonReplayTest.class, log, token, "TARGET", ledger.origin().toString(), "0");
            try {
                Result result = denied(ledger.origin(), awaitTarget(target, log), SCHEMA, Scenario.OLD_TARGET);
                ledger.verify(Set.of(result.order().id()));
                assertThat(Files.readString(log)).doesNotContain(VALUE_MARKER);
                System.out.println("EXTENDED OLD orders=1 originalDeliveries=1 candidateDeliveries=0 remotePosts=0");
            } finally {
                stop(target);
            }
        }
    }

    @Test
    void disabledReplayAndOriginalExceptionsKeepTheirBehavior() throws Exception {
        try (var ledger = new Ledger()) {
            for (boolean enabled : List.of(false, true)) {
                var reports = new LinkedBlockingQueue<Report>();
                configured(ledger.origin(), "LOCAL", 0, reports, SCHEMA, 4096, enabled).run(context -> {
                    var http = context.getBean(ExternalHttp.class);
                    var shadow = context.getBean(Shadow.class);
                    if (!enabled) {
                        var order = new Order(301, Scenario.MATCH);
                        long value = shadow.compare(CONTRACT.operation(), order, (input, trace) -> baseline(http, input),
                                (input, trace) -> candidate(http, input));
                        assertThat(value).isEqualTo(301);
                        verify(next(reports), Status.CANDIDATE_SIDE_EFFECT_BLOCKED, true, false);
                    }
                    var failure = new IOException("synthetic-original-exception");
                    var order = new Order(enabled ? 302 : 303, Scenario.MATCH);
                    assertThat(assertThrows(IOException.class, () -> shadow.compare(CONTRACT.operation(), order,
                            (input, trace) -> {
                                baseline(http, input);
                                throw failure;
                            }, (input, trace) -> candidate(http, input)))).isSameAs(failure);
                    assertThat(reports).isEmpty();
                });
            }
            ledger.verify(Set.of(301L, 302L, 303L));
        }
    }

    private static int post(HttpClient client, HttpRequest.Builder request, byte[] body) throws Exception {
        return client.send(request.copy().POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    public static void main(String[] args) throws Exception {
        URI origin = URI.create(args[1]);
        int port = Integer.parseInt(args[2]);
        if ("TARGET".equals(args[0])) {
            configured(origin, "TARGET", port, new LinkedBlockingQueue<>(), SCHEMA, 4096, true)
                    .withUserConfiguration(TargetOperation.class).run(context -> {
                        System.out.println("READY " + context.getBean(RemoteTarget.class).port());
                        System.out.flush();
                        System.in.read();
                    });
        } else {
            var results = new ArrayList<>(orders(origin, "SOURCE", port, null));
            results.add(denied(origin, port, schema(65), Scenario.CONTRACT));
            results.forEach(result -> System.out.println("RESULT " + result.row()));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TargetOperation {
        @Bean
        RemoteTargetOperation<Order, Long> extendedOrder(ExternalHttp http) {
            return new RemoteTargetOperation<>(CONTRACT, fields -> new Order(fields.get("id"),
                    Scenario.values()[Math.toIntExact(fields.get("scenario"))]), (input, trace) -> candidate(http, input));
        }
    }

    private static ApplicationContextRunner configured(URI origin, String role, int port, LinkedBlockingQueue<Report> reports,
                                                       ExternalJsonSchema schema, int maxBytes, boolean enabled) {
        return runner(origin, reports, role, port, enabled, 16, maxBytes)
                .withPropertyValues("shadow.timeout=4s", "shadow.workers=4")
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean("extendedQuote", ExternalHttp.Registration.class,
                        () -> new ExternalHttp.Registration(REGISTRATION, origin, Duration.ofSeconds(2), schema, true));
    }

    private static List<Result> orders(URI origin, String role, int port, OpenTelemetry telemetry) {
        var reports = new LinkedBlockingQueue<Report>();
        var contextRunner = configured(origin, role, port, reports, SCHEMA, 4096, true);
        if (telemetry != null) {
            contextRunner = contextRunner.withBean(OpenTelemetry.class, () -> telemetry)
                    .withPropertyValues("shadow.tracing.enabled=true");
        }
        var results = new ArrayList<Result>();
        boolean local = "LOCAL".equals(role);
        contextRunner.run(context -> {
            var http = context.getBean(ExternalHttp.class);
            var shadow = context.getBean(Shadow.class);
            var meters = context.getBean(MeterRegistry.class);
            Calculation calculate = local ? order -> shadow.compare(CONTRACT.operation(), order,
                    (input, trace) -> baseline(http, input), (input, trace) -> candidate(http, input))
                    : source(context.getBean(RemoteSource.class), http)::compare;
            var html = new HtmlValidationReport("합성 주문 확장 JSON 재생", "원본", "후보", local ? "LOCAL" : "REMOTE",
                    new HtmlValidationReport.Criteria(1, 0, 100, 0), 64, Mode.BOTH, Map.of());
            for (Scenario scenario : List.of(Scenario.MATCH, Scenario.DIFFERENCE, Scenario.NULL_ROOT, Scenario.CHANGED,
                    Scenario.BAD_UNICODE, Scenario.EXPONENT, Scenario.MISSING, Scenario.HTTP_ERROR, Scenario.COOKIE)) {
                var order = new Order(100 + scenario.ordinal(), scenario);
                int before = local ? 0 : posts(meters);
                long value = calculate.compare(order);
                Report report = next(reports);
                html.collect(report);
                int sent = local ? 0 : posts(meters) - before;
                assertThat(sent).isEqualTo(!local && !scenario.unsupported() ? 1 : 0);
                results.add(checked(order, value, report, sent));
            }
            int before = local ? 0 : posts(meters);
            try (var pool = TestExecutor.fixed(6)) {
                var pending = new ArrayList<Future<Long>>();
                for (int i = 0; i < CONCURRENT; i++) {
                    var order = new Order(200 + i, Scenario.MATCH);
                    pending.add(pool.submit(() -> calculate.compare(order)));
                }
                for (int i = 0; i < CONCURRENT; i++) {
                    var order = new Order(200 + i, Scenario.MATCH);
                    Report report = next(reports);
                    html.collect(report);
                    results.add(checked(order, pending.get(i).get(10, TimeUnit.SECONDS), report, local ? 0 : 1));
                }
            }
            assertThat(reports).isEmpty();
            if (!local) {
                assertThat(posts(meters) - before).isEqualTo(CONCURRENT);
            }
            assertThat(meters.getMeters().toString()).doesNotContain(VALUE_MARKER, "missingNote");
            String samples = System.getenv("SHADOW_EXTENDED_SAMPLE_DIR");
            if (samples != null) {
                Path file = Path.of(samples, local ? "local.html" : "remote.html");
                assertThat(html.write(file, shadow)).isEqualTo(HtmlValidationReport.Decision.HOLD);
                assertThat(Files.readString(file)).contains("최종 / 시간 제외 또는 비교 오류")
                        .doesNotContain(VALUE_MARKER, "missingNote", origin.toString());
            }
        });
        return results;
    }

    private static Result denied(URI origin, int port, ExternalJsonSchema schema, Scenario scenario) {
        var reports = new LinkedBlockingQueue<Report>();
        var order = new Order(501, scenario);
        var results = new ArrayList<Result>();
        configured(origin, "SOURCE", port, reports, schema, 4096, true).run(context -> {
            long value = source(context.getBean(RemoteSource.class), context.getBean(ExternalHttp.class)).compare(order);
            verify(next(reports), Status.REMOTE_CONTRACT_MISMATCH, true, false);
            int sent = posts(context.getBean(MeterRegistry.class));
            assertThat(sent).isZero();
            results.add(new Result(order, value, Status.REMOTE_CONTRACT_MISMATCH, null, sent));
        });
        return results.get(0);
    }

    private static RemoteSource.Calculation<Order, Long, Exception> source(RemoteSource source, ExternalHttp http) {
        return source.register(CONTRACT, (Order order) -> Map.of("id", order.id(), "scenario", (long) order.scenario().ordinal()),
                (input, trace) -> baseline(http, input));
    }

    private static int posts(MeterRegistry meters) {
        return (int) meters.get("shadow.remote.http.attempts").tag("operation", CONTRACT.operation()).functionCounter().count();
    }

    private static Result checked(Order order, long value, Report report, int posts) {
        boolean supported = !order.scenario().unsupported();
        boolean replayed = supported && order.scenario() != Scenario.CHANGED;
        Status status = !supported ? Status.REPLAY_UNSUPPORTED_RESPONSE
                : replayed ? Status.COMPARED : Status.REPLAY_REQUEST_CHANGED;
        verify(report, status, supported, replayed);
        assertThat(report.toString()).doesNotContain(VALUE_MARKER, "missingNote");
        Verdict verdict = replayed ? report.finalCheck().value() : null;
        if (replayed) {
            assertThat(verdict).isEqualTo(order.scenario() == Scenario.DIFFERENCE ? Verdict.MISMATCH : Verdict.MATCH);
        }
        return new Result(order, value, status, verdict, posts);
    }

    private static long baseline(ExternalHttp http, Order order) throws Exception {
        byte[] body = response(http, order, "").body();
        return order.scenario().unsupported() ? -1 : calculate(order, body);
    }

    private static long candidate(ExternalHttp http, Order order) throws Exception {
        assertThat(order.scenario().unsupported()).isFalse();
        byte[] body = response(http, order, order.scenario() == Scenario.CHANGED ? "&changed=1" : "").body();
        return calculate(order, body) + (order.scenario() == Scenario.DIFFERENCE ? 7 : 0);
    }

    private static HttpResponse<byte[]> response(ExternalHttp http, Order order, String suffix) throws Exception {
        return http.endpoint(REGISTRATION).send("order-" + order.id(), "pricing", "POST",
                "/quote/" + order.id() + "?case=" + order.scenario() + suffix, Map.of("Accept", "application/json"), new byte[0]);
    }

    private static long calculate(Order order, byte[] body) {
        try (JsonParser parser = PARSER.createParser(body)) {
            if (order.scenario() == Scenario.NULL_ROOT) {
                assertThat(parser.nextToken()).isEqualTo(JsonToken.VALUE_NULL);
                assertThat(parser.nextToken()).isNull();
                return 0;
            }
            assertThat(parser.nextToken()).isEqualTo(JsonToken.START_OBJECT);
            BigDecimal net = null;
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                switch (name) {
                    case "items" -> {
                        assertThat(value).isEqualTo(JsonToken.START_ARRAY);
                        assertThat(parser.nextToken()).isEqualTo(JsonToken.VALUE_NULL);
                        assertThat(parser.nextToken()).isEqualTo(JsonToken.VALUE_STRING);
                        assertThat(parser.getText()).isEmpty();
                        assertThat(parser.nextToken()).isEqualTo(JsonToken.VALUE_STRING);
                        assertThat(parser.getText()).isEqualTo("null");
                        assertThat(parser.nextToken()).isEqualTo(JsonToken.END_ARRAY);
                    }
                    case "memo" -> assertThat(parser.getText()).isEqualTo("  " + VALUE_MARKER + order.id() + " \"\\\t\n ");
                    case "missingNote" -> assertThat(value).isEqualTo(JsonToken.VALUE_NULL);
                    case "extras" -> {
                        assertThat(value).isEqualTo(JsonToken.START_ARRAY);
                        assertThat(parser.nextToken()).isEqualTo(JsonToken.END_ARRAY);
                    }
                    case "quote" -> {
                        assertThat(value).isEqualTo(JsonToken.START_OBJECT);
                        BigDecimal discount = null;
                        BigDecimal zero = null;
                        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                            String field = parser.currentName();
                            parser.nextToken();
                            String lexeme = parser.getText();
                            switch (field) {
                                case "net" -> {
                                    assertThat(lexeme).isEqualTo(order.id() + ".10000000000000000000000000000001E+0");
                                    net = new BigDecimal(lexeme);
                                }
                                case "discount" -> discount = new BigDecimal(lexeme);
                                case "zero" -> {
                                    assertThat(lexeme).isEqualTo("-0.00");
                                    zero = new BigDecimal(lexeme);
                                }
                                default -> throw new AssertionError("unexpected quote field");
                            }
                        }
                        net = net.add(discount).add(zero);
                    }
                    default -> throw new AssertionError("unexpected ledger field");
                }
            }
            assertThat(parser.currentToken()).isEqualTo(JsonToken.END_OBJECT);
            assertThat(parser.nextToken()).isNull();
            return net.subtract(new BigDecimal("1e-32")).longValueExact();
        }
    }

    private static ExternalJsonSchema schema(int memoBytes) {
        return ExternalJsonSchema.root(1, new NullableValue(new ObjectValue(List.of(
                new Member("memo", new StringValue(memoBytes)),
                new Member("missingNote", new NullableValue(new StringValue(16))),
                new Member("items", new ArrayValue(new NullableValue(new StringValue(16)), 3)),
                new Member("extras", new ArrayValue(new DecimalValue(), 2)),
                new Member("quote", new ObjectValue(List.of(
                        new Member("net", new DecimalValue()), new Member("discount", new DecimalValue()),
                        new Member("zero", new DecimalValue()))))))));
    }

    private static String document(Order order, int attempt) {
        String json = " { \"quote\":{\"net\":" + (order.id() + attempt - 1)
                + ".10000000000000000000000000000001E+0,\"zero\":-0.00,\"discount\":-1e-1},"
                + " \"memo\":\"  " + VALUE_MARKER + order.id() + " \\\"\\\\\\t\\n \","
                + " \"items\":[null,\"\",\"null\"], \"extras\":[], \"missingNote\":null } ";
        return switch (order.scenario()) {
            case NULL_ROOT -> " null\n";
            case BAD_UNICODE -> json.replace(VALUE_MARKER, "\\uD800");
            case EXPONENT -> json.replace("E+0", "E+129");
            case MISSING -> json.replace(", \"missingNote\":null", "");
            default -> json;
        };
    }

    private static void summarize(String role, List<Result> results, Ledger ledger) {
        assertThat(results).hasSize(9 + CONCURRENT + ("REMOTE".equals(role) ? 1 : 0));
        assertThat(results.stream().map(result -> result.order().id())).doesNotHaveDuplicates();
        ledger.verify(Set.copyOf(results.stream().map(result -> result.order().id()).toList()));
        for (Result result : results) {
            Order order = result.order();
            assertThat(result.value()).isEqualTo(order.scenario().unsupported() ? -1
                    : order.scenario() == Scenario.NULL_ROOT ? 0 : order.id());
            System.out.println("EXTENDED CASE " + role + " " + result.row());
        }
        System.out.printf("EXTENDED %s orders=%d originalDeliveries=%d candidateDeliveries=0 concurrent=%d remotePosts=%d%n",
                role, results.size(), ledger.requests.size(), CONCURRENT, results.stream().mapToInt(Result::posts).sum());
    }

    @FunctionalInterface
    private interface Calculation {
        long compare(Order order) throws Exception;
    }

    private enum Scenario {
        MATCH, DIFFERENCE, NULL_ROOT, CHANGED, BAD_UNICODE, EXPONENT, MISSING, HTTP_ERROR, COOKIE, CONTRACT, OLD_TARGET;

        boolean unsupported() {
            return ordinal() >= BAD_UNICODE.ordinal() && ordinal() <= COOKIE.ordinal();
        }
    }

    private record Order(long id, Scenario scenario) { }

    private record Result(Order order, long value, Status status, Verdict verdict, int posts) {
        String row() {
            return order.id() + " " + order.scenario() + " " + status + " " + (verdict == null ? "NONE" : verdict)
                    + " " + value + " " + posts;
        }

        static Result parse(String line) {
            String[] fields = line.split(" ");
            return new Result(new Order(Long.parseLong(fields[1]), Scenario.valueOf(fields[2])), Long.parseLong(fields[5]),
                    Status.valueOf(fields[3]), "NONE".equals(fields[4]) ? null : Verdict.valueOf(fields[4]),
                    Integer.parseInt(fields[6]));
        }
    }

    private static final class Ledger implements AutoCloseable {
        private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        private final java.util.concurrent.ExecutorService threads = TestExecutor.cached();
        private final Map<Long, AtomicInteger> requests = new ConcurrentHashMap<>();
        private final AtomicInteger invalidRequests = new AtomicInteger();

        Ledger() throws IOException {
            server.setExecutor(threads);
            server.createContext("/quote/", exchange -> {
                try (exchange) {
                    String query = exchange.getRequestURI().getRawQuery();
                    long id = Long.parseLong(exchange.getRequestURI().getRawPath().substring("/quote/".length()));
                    Scenario scenario = Scenario.valueOf(query.split("[=&]")[1]);
                    if (!"POST".equals(exchange.getRequestMethod()) || !query.equals("case=" + scenario)) {
                        invalidRequests.incrementAndGet();
                    }
                    int attempt = requests.computeIfAbsent(id, ignored -> new AtomicInteger()).incrementAndGet();
                    byte[] body = document(new Order(id, scenario), attempt).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
                    if (scenario == Scenario.COOKIE) {
                        exchange.getResponseHeaders().set("Set-Cookie", "synthetic=excluded");
                    }
                    exchange.sendResponseHeaders(scenario == Scenario.HTTP_ERROR ? 503 : 200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        URI origin() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        void verify(Set<Long> ids) {
            assertThat(requests.keySet()).isEqualTo(ids);
            assertThat(requests.values()).allSatisfy(count -> assertThat(count.get()).isEqualTo(1));
            assertThat(invalidRequests.get()).isZero();
        }

        @Override
        public void close() {
            server.stop(0);
            threads.shutdownNow();
        }
    }
}

