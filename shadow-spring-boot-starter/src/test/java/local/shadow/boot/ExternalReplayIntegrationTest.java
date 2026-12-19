package local.shadow.boot;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import local.shadow.CandidateExecution;
import local.shadow.ExternalReplay;
import local.shadow.Report;
import local.shadow.Report.Status;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.TestExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExternalReplayIntegrationTest {
    private static final String OPERATION = "external-order";
    private static final RemoteContract CONTRACT = new RemoteContract(OPERATION, 1, Set.of("order", "scenario"), Set.of());
    private static final Map<String, String> HEADERS = Map.of("Content-Type", "application/json");
    private static final byte[] BODY = ascii("17");
    private static final int CONCURRENT = 12;
    private static final Duration DEADLINE = Duration.ofSeconds(1);

    @TempDir Path output;

    @Test
    void localOrdersReplayPerComparisonAndNeverSendFromCandidate() throws Exception {
        try (var ledger = new Ledger()) {
            List<Payable> actual = orders(ledger.origin(), "LOCAL", 0, true, 16, 4096, false);
            ledger.verify(actual);
            System.out.printf("EXTERNAL LOCAL matrix=%d originalDeliveries=%d candidateDeliveries=0%n",
                    actual.size(), ledger.received.size());
        }
    }

    @Test
    void remoteOrdersReplayOverHttpBetweenIndependentSpringBootJvms() throws Exception {
        verifyRemoteOrders(testClasspath(), testClasspath(), "REMOTE");
        String previous = System.getProperty("shadow.test.scalar.targetClasspath");
        if (previous != null) {
            verifyRemoteOrders(testClasspath(), previous, "SCALARV1");
        }
    }

    void verifyRemoteOrders(String sourceClasspath, String targetClasspath, String label) throws Exception {
        try (var ledger = new Ledger()) {
            String token = UUID.randomUUID().toString().replace("-", "");
            Path targetLog = output.resolve("target.log");
            Process target = fork(targetClasspath, ExternalReplayIntegrationTest.class, targetLog, token,
                    "TARGET", ledger.origin().toString(), "0", "true", "16", "4096");
            try {
                int port = awaitTarget(target, targetLog);
                Path sourceLog = output.resolve("source.log");
                Process source = fork(sourceClasspath, ExternalReplayIntegrationTest.class, sourceLog, token,
                        "SOURCE", ledger.origin().toString(), Integer.toString(port), "true", "16", "4096");
                try {
                    assertThat(source.waitFor(45, TimeUnit.SECONDS)).isTrue();
                    assertThat(source.exitValue()).withFailMessage(() -> failureSummary(sourceLog)).isZero();
                    List<Payable> actual = readPayables(sourceLog);
                    assertThat(actual).hasSize(Scenario.values().length + CONCURRENT + 1);
                    ledger.verify(actual);
                    assertThat(target.isAlive()).isTrue();
                    System.out.printf("EXTERNAL %s matrix=%d originalDeliveries=%d candidateDeliveries=0 distinctJvms=2%n",
                            label, actual.size(), ledger.received.size());
                } finally {
                    stop(source);
                }
            } finally {
                stop(target);
            }
        }
    }

    @Test
    void countAndByteLimitsAndDisabledModeKeepOriginalSemantics() throws Exception {
        try (var ledger = new Ledger()) {
            var reports = new LinkedBlockingQueue<Report>();
            runner(ledger.origin(), reports, "LOCAL", 0, true, 1, 4096).run(context -> {
                var calls = endpoint(context.getBean(ExternalHttp.class));
                Order order = new Order(501, Scenario.MULTI);
                context.getBean(Shadow.class).compare(OPERATION, order, (input, trace) -> baseline(calls, input),
                        (input, trace) -> { throw new AssertionError("candidate crossed count limit"); });
                verify(next(reports), Status.REPLAY_LIMIT_EXCEEDED, false, false);
            });
            runner(ledger.origin(), reports, "LOCAL", 0, true, 16, 20).run(context -> {
                var calls = endpoint(context.getBean(ExternalHttp.class));
                context.getBean(Shadow.class).compare(OPERATION, new Order(502, Scenario.SAME),
                        (input, trace) -> baseline(calls, input),
                        (input, trace) -> { throw new AssertionError("candidate crossed byte limit"); });
                verify(next(reports), Status.REPLAY_LIMIT_EXCEEDED, false, false);
            });
            runner(ledger.origin(), reports, "LOCAL", 0, false, 16, 4096).run(context -> {
                var calls = endpoint(context.getBean(ExternalHttp.class));
                context.getBean(Shadow.class).compare(OPERATION, new Order(503, Scenario.SAME),
                        (input, trace) -> baseline(calls, input), (input, trace) -> candidate(calls, input));
                verify(next(reports), Status.CANDIDATE_SIDE_EFFECT_BLOCKED, true, false);
            });
            runner(ledger.origin(), reports, "LOCAL", 0, true, 16, 4096)
                    .withPropertyValues("shadow.enabled=false").run(context -> {
                        var calls = endpoint(context.getBean(ExternalHttp.class));
                        context.getBean(Shadow.class).compare(OPERATION, new Order(504, Scenario.SAME),
                                (input, trace) -> baseline(calls, input),
                                (input, trace) -> { throw new AssertionError("disabled Shadow ran a candidate"); });
                        assertThat(reports).isEmpty();
                    });
            assertThat(ledger.received).hasSize(5);
            System.out.println("EXTERNAL CONTROLS countLimit=1 byteLimit=1 featureDisabled=1 shadowDisabled=1 candidateDeliveries=0");
        }
    }

    @Test
    void remoteReplayNegotiatesBeforeDecodingOrRunningCandidates() throws Exception {
        try (var ledger = new Ledger()) {
            var reports = new LinkedBlockingQueue<Report>();
            var decoded = new AtomicInteger();
            for (boolean targetEnabled : new boolean[]{true, false}) {
                runner(ledger.origin(), reports, "TARGET", 0, targetEnabled, 16, 4096)
                        .withBean(RemoteTargetOperation.class, () -> new RemoteTargetOperation<>(CONTRACT, fields -> {
                            decoded.incrementAndGet();
                            return decode(fields);
                        }, (order, trace) -> { throw new AssertionError("unnegotiated TARGET ran"); }))
                        .run(target -> {
                            int port = target.getBean(RemoteTarget.class).port();
                            int sourceLimit = targetEnabled ? 15 : 16;
                            runner(ledger.origin(), reports, "SOURCE", port, true, sourceLimit, 4096).run(source -> {
                                orderSource(source.getBean(RemoteSource.class), endpoint(source.getBean(ExternalHttp.class)))
                                        .compare(new Order(601, Scenario.SAME));
                                verify(next(reports), Status.REMOTE_CONTRACT_MISMATCH, true, false);
                            });
                            if (targetEnabled) {
                                runner(ledger.origin(), reports, "SOURCE", port, false, 16, 4096).run(source -> {
                                    orderSource(source.getBean(RemoteSource.class), endpoint(source.getBean(ExternalHttp.class)))
                                            .compare(new Order(602, Scenario.SAME));
                                    verify(next(reports), Status.REMOTE_CONTRACT_MISMATCH, true, false);
                                });
                            }
                        });
            }
            var legacy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            legacy.createContext(RemoteWire.PATH, exchange -> {
                try (exchange) {
                    decoded.incrementAndGet();
                    exchange.sendResponseHeaders(500, -1);
                }
            });
            legacy.start();
            try {
                runner(ledger.origin(), reports, "SOURCE", legacy.getAddress().getPort(), true, 16, 4096).run(source -> {
                    orderSource(source.getBean(RemoteSource.class), endpoint(source.getBean(ExternalHttp.class)))
                            .compare(new Order(603, Scenario.SAME));
                    verify(next(reports), Status.REPLAY_CONTRACT_MISMATCH, true, false);
                });
            } finally {
                legacy.stop(0);
            }
            var negotiations = new LinkedBlockingQueue<String>();
            var refusing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            refusing.createContext(RemoteWire.EXTERNAL_PATH, exchange -> {
                try (exchange) {
                    negotiations.add(exchange.getRequestMethod() + ":" + exchange.getRequestBody().readAllBytes().length);
                    exchange.sendResponseHeaders(412, -1);
                }
            });
            refusing.start();
            try {
                runner(ledger.origin(), reports, "SOURCE", refusing.getAddress().getPort(), true, 16, 4096).run(source -> {
                    orderSource(source.getBean(RemoteSource.class), endpoint(source.getBean(ExternalHttp.class)))
                            .compare(new Order(604, Scenario.SAME));
                    verify(next(reports), Status.REMOTE_CONTRACT_MISMATCH, true, false);
                });
                runner(ledger.origin(), reports, "SOURCE", refusing.getAddress().getPort(), true, 16, 4096).run(source -> {
                    var calls = endpoint(source.getBean(ExternalHttp.class));
                    source.getBean(RemoteSource.class).register(CONTRACT,
                            (Order input) -> Map.of("order", (long) input.id(), "scenario", (long) input.scenario().ordinal()),
                            (input, trace) -> send(calls, input, "first", "POST", path(input, "first"),
                                    Map.of("Authorization", "synthetic-fixture-header"), BODY))
                            .compare(new Order(606, Scenario.SAME));
                    verify(next(reports), Status.REPLAY_CONTRACT_MISMATCH, false, false);
                });
            } finally {
                refusing.stop(0);
            }
            assertThat(negotiations).containsExactly("HEAD:0");
            assertThat(decoded).hasValue(0);
            assertThat(ledger.received).hasSize(6);
            System.out.println("EXTERNAL NEGOTIATION disabledPeer=2 mismatchedContract=1 legacyPath=1 refusingPeerHeadOnly=1"
                    + " forbiddenRequestHeader=1 candidateDecodes=0");
            String legacyJar = System.getProperty("shadow.test.legacy.targetJar");
            if (legacyJar != null) {
                verifyLegacyJar(ledger, reports, Path.of(legacyJar));
            }
        }
    }

    @Test
    void recordingAgeLimitDiscardsTapeWhileOriginalKeepsRunning() throws Exception {
        try (var ledger = new Ledger()) {
            var reports = new LinkedBlockingQueue<Report>();
            runner(ledger.origin(), reports, "LOCAL", 0, true, 16, 4096)
                    .withPropertyValues("shadow.external-replay.max-recording-age=100ms").run(context -> {
                        var calls = endpoint(context.getBean(ExternalHttp.class));
                        var shadow = context.getBean(Shadow.class);
                        Order order = new Order(801, Scenario.SAME);
                        long payable = shadow.compare(OPERATION, order, (input, trace) -> {
                            long actual = baseline(calls, input);
                            Thread.sleep(250);
                            return actual;
                        }, (input, trace) -> { throw new AssertionError("candidate used an expired recording"); });
                        verify(next(reports), Status.REPLAY_EXPIRED, false, false);
                        ledger.verify(List.of(new Payable(order, payable)));
                    });
            System.out.println("EXTERNAL LIFETIME recordingExpired=1 originalDeliveries=1 candidateDeliveries=0");
        }
    }

    @Test
    void externalWireChecksVersionBoundsDuplicatesAndLegacyCompatibility() throws Exception {
        var settings = new ExternalReplay.Settings(16, 4096, true, Duration.ofSeconds(30));
        var header = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
        var fields = Map.of("order", 1L, "scenario", 0L);
        var digest = new ExternalReplay.Digest(1, 2, 3, 4);
        var entry = new ExternalReplay.Entry("quote", digest, digest, 70);
        var replay = new ExternalReplay.Payload(UUID.randomUUID(), List.of(entry));
        byte[] legacy = RemoteWire.request(header, fields, 4096);
        byte[] message = RemoteWire.request(header, fields, 4096, replay);
        assertThat(RemoteWire.readRequest(legacy).externalReplay()).isNull();
        assertThat(RemoteWire.readRequest(message, settings).externalReplay()).isEqualTo(replay);
        assertThrows(IOException.class, () -> RemoteWire.readRequest(message));
        assertThrows(IOException.class, () -> RemoteWire.readRequest(legacy, settings));
        assertThrows(IOException.class, () -> RemoteWire.readRequest(message,
                new ExternalReplay.Settings(1, 20, true, Duration.ofSeconds(30))));
        byte[] duplicate = RemoteWire.request(header, fields, 4096,
                new ExternalReplay.Payload(replay.salt(), List.of(entry, entry)));
        assertThrows(IOException.class, () -> RemoteWire.readRequest(duplicate, settings));
        message[legacy.length + 3]++;
        assertThrows(IOException.class, () -> RemoteWire.readRequest(message, settings));
    }

    @Test
    void baselineExceptionIsRethrownAndScopeIsClearedOnSameThread() throws Exception {
        try (var ledger = new Ledger()) {
            var reports = new LinkedBlockingQueue<Report>();
            var original = new IOException("synthetic");
            runner(ledger.origin(), reports, "LOCAL", 0, true, 16, 4096).run(context -> {
                Shadow shadow = context.getBean(Shadow.class);
                var calls = endpoint(context.getBean(ExternalHttp.class));
                long caller = Thread.currentThread().getId();
                assertSame(original, assertThrows(IOException.class, () -> shadow.compare(OPERATION, new Order(701, Scenario.SAME),
                        (input, trace) -> {
                            assertThat(Thread.currentThread().getId()).isEqualTo(caller);
                            assertThat(CandidateExecution.currentMode()).isNull();
                            baseline(calls, input);
                            throw original;
                        }, (input, trace) -> { throw new AssertionError("failed AS-IS submitted a candidate"); })));
                assertThat(ExternalReplay.recording()).isNull();
                assertThat(shadow.sampledBaselineFailureCount()).isEqualTo(1);
                assertThat(reports).isEmpty();
                Order next = new Order(702, Scenario.SAME);
                shadow.compare(OPERATION, next, (input, trace) -> baseline(calls, input),
                        (input, trace) -> candidate(calls, input));
                verify(next(reports), Status.COMPARED, true, true);
            });
            assertThat(ledger.received).hasSize(2);
        }
    }

    @Test
    void reportsMetersAndSpansExposeReplayWithoutRawHttpDataOrPerformanceSamples() throws Exception {
        String syntheticSecret = "private-fixture-marker";
        var spans = new ConcurrentLinkedQueue<SpanData>();
        var exporter = new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> exported) {
                spans.addAll(exported);
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };
        var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        var telemetry = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
        try (provider; var ledger = new Ledger()) {
            var reports = new LinkedBlockingQueue<Report>();
            runner(ledger.origin(), reports, "LOCAL", 0, true, 16, 4096)
                    .withBean(OpenTelemetry.class, () -> telemetry)
                    .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                    .withPropertyValues("shadow.tracing.enabled=true", "shadow.html-report.enabled=true")
                    .run(context -> {
                        Shadow shadow = context.getBean(Shadow.class);
                        var calls = endpoint(context.getBean(ExternalHttp.class));
                        Order order = new Order(901, Scenario.SAME);
                        Shadow.Operation<Order, Long, Exception> operation = (input, trace) -> send(calls, input, "first", "POST",
                                path(input, "first") + "&marker=" + syntheticSecret,
                                Map.of("Content-Type", "application/json", "Authorization", syntheticSecret), BODY);
                        shadow.compare(OPERATION, order, operation, operation);
                        Report report = next(reports);
                        verify(report, Status.COMPARED, true, true);
                        assertThat(report.finalCheck().value()).isEqualTo(Report.Verdict.MATCH);
                        assertThat(report.toString()).doesNotContain(syntheticSecret, ledger.origin().toString(), "test-order-");
                        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
                        while (shadow.reportDeliveryCount() < 1 && System.nanoTime() < deadline) {
                            Thread.sleep(5);
                        }
                        assertThat(shadow.reportDeliveryCount()).isEqualTo(1);
                        var registry = context.getBean(SimpleMeterRegistry.class);
                        assertThat(registry.get("shadow.external.replay.comparisons").counter().count()).isEqualTo(1);
                        assertThat(registry.find("shadow.execution").meters()).isEmpty();
                        assertThat(registry.getMeters().toString()).doesNotContain(syntheticSecret, "test-order-");
                        Path html = output.resolve("replay-summary.html");
                        var observer = context.getBean(HtmlReportObserver.class);
                        observer.write(html, shadow);
                        assertThat(Files.readString(html)).contains("외부 HTTP 응답 재생 비교")
                                .doesNotContain(syntheticSecret, ledger.origin().toString(), "test-order-");
                        assertThat(observer.prometheusSnapshot()).contains("flow{kind=\"EXTERNAL_REPLAY_COMPARISONS\"} 1");
                    });
            assertThat(spans).filteredOn(span -> Boolean.TRUE.equals(span.getAttributes()
                    .get(AttributeKey.booleanKey("shadow.external.replay.comparison"))))
                    .extracting(SpanData::getName).containsExactlyInAnyOrder("shadow.as_is", "shadow.to_be");
            assertThat(spans.toString()).doesNotContain(syntheticSecret, ledger.origin().toString(), "test-order-");
            assertThat(ledger.received).hasSize(1);
            System.out.println("EXTERNAL TELEMETRY report=1 html=1 meters=1 spanMarks=2 pairedTimings=0");
        }
    }

    public static void main(String[] arguments) throws Exception {
        String role = arguments[0];
        URI origin = URI.create(arguments[1]);
        int port = Integer.parseInt(arguments[2]);
        boolean enabled = Boolean.parseBoolean(arguments[3]);
        int count = Integer.parseInt(arguments[4]);
        int bytes = Integer.parseInt(arguments[5]);
        if ("TARGET".equals(role)) {
            runner(origin, new LinkedBlockingQueue<>(), role, port, enabled, count, bytes)
                    .withUserConfiguration(TargetOperation.class).run(context -> {
                        System.out.println("READY " + context.getBean(RemoteTarget.class).port());
                        System.out.flush();
                        System.in.read();
                    });
        } else {
            for (Payable payable : orders(origin, role, port, enabled, count, bytes, true)) {
                System.out.printf("ORDER %d %s %d%n", payable.order().id(), payable.order().scenario(), payable.value());
            }
        }
    }

    static ApplicationContextRunner runner(URI origin, LinkedBlockingQueue<Report> reports,
                                                    String role, int port, boolean enabled, int count, int bytes) {
        boolean local = "LOCAL".equals(role);
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, RemoteAutoConfiguration.class,
                        ShadowMetricsAutoConfiguration.class))
                .withBean(ExternalHttp.Registration.class, () -> new ExternalHttp.Registration(
                        "quote", origin, Duration.ofMillis(800), 1, 900_000, true))
                .withBean(ReportCollector.class, () -> reports::add)
                .withPropertyValues("shadow.enabled=true", "shadow.workers=1", "shadow.timeout=" + DEADLINE.toMillis() + "ms",
                        "shadow.queue-capacity=64", "shadow.final-check.mode=BOTH", "shadow.candidate-protection.blocked=HTTP,DATABASE,MESSAGE",
                        "shadow.external-replay.enabled=" + enabled, "shadow.external-replay.remote-enabled=" + (enabled && !local),
                        "shadow.external-replay.max-records=" + count, "shadow.external-replay.max-bytes=" + bytes,
                        "shadow.mode=" + (local ? "LOCAL" : "REMOTE"), local ? "test.local=true" : "shadow.role=" + role,
                        "shadow.target.token=" + testToken(), "shadow.target.port=" + (role.equals("TARGET") ? port : 0),
                        "shadow.target.url=http://127.0.0.1:" + (port == 0 ? 1 : port) + RemoteWire.PATH);
    }

    private static String testToken() {
        return System.getenv().getOrDefault("EXTERNAL_REPLAY_TEST_TOKEN", "synthetic-test-token-only-for-loopback");
    }

    private void verifyLegacyJar(Ledger ledger, LinkedBlockingQueue<Report> reports, Path jar) throws Exception {
        int port;
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            port = socket.getLocalPort();
        }
        Path log = output.resolve("legacy-target.log");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar.toString(), "--shadow.target.port=" + port).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("SHADOW_TARGET_TOKEN", testToken());
        Process legacy = builder.start();
        try {
            var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
            var probe = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + RemoteWire.PATH))
                    .timeout(Duration.ofMillis(300)).GET().build();
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            boolean ready = false;
            while (legacy.isAlive() && System.nanoTime() < deadline && !ready) {
                try {
                    ready = client.send(probe, HttpResponse.BodyHandlers.discarding()).statusCode() == 405;
                } catch (IOException waiting) {
                    Thread.sleep(100);
                }
            }
            assertThat(ready).withFailMessage(() -> failureSummary(log)).isTrue();
            runner(ledger.origin(), reports, "SOURCE", port, true, 16, 4096).run(source -> {
                orderSource(source.getBean(RemoteSource.class), endpoint(source.getBean(ExternalHttp.class)))
                        .compare(new Order(605, Scenario.SAME));
                verify(next(reports), Status.REPLAY_CONTRACT_MISMATCH, true, false);
            });
        } finally {
            stop(legacy);
        }
        assertThat(Files.readString(log)).doesNotContain("TARGET captures=");
        assertThat(ledger.received).hasSize(7);
        System.out.println("EXTERNAL LEGACY oldTargetJar=1 candidateCaptures=0");
    }

    @Test
    void optimizedAsyncSourceNegotiatesAgainWhenTheTargetIsReplaced() throws Exception {
        try (var ledger = new Ledger()) {
            var reports = new LinkedBlockingQueue<Report>();
            var payables = new ArrayList<Payable>();
            runner(ledger.origin(), reports, "TARGET", 0, true, 16, 4096)
                    .withPropertyValues("shadow.remote-head-optimization=true")
                    .withUserConfiguration(TargetOperation.class)
                    .run(peer -> {
                        var target = peer.getBean(RemoteTarget.class);
                        int port = target.port();
                        runner(ledger.origin(), reports, "SOURCE", port, true, 16, 4096)
                                .withPropertyValues("shadow.remote-head-optimization=true", "shadow.remote-async-http=true")
                                .run(source -> {
                                    var calculation = orderSource(source.getBean(RemoteSource.class),
                                            endpoint(source.getBean(ExternalHttp.class)));
                                    var first = new Order(607, Scenario.SAME);
                                    payables.add(new Payable(first, calculation.compare(first)));
                                    verify(next(reports), Status.COMPARED, true, true);

                                    target.close();
                                    var calls = new LinkedBlockingQueue<String>();
                                    var replacement = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                                    replacement.createContext("/", exchange -> {
                                        try (exchange) {
                                            calls.add(exchange.getRequestMethod() + ":" + exchange.getRequestBody().readAllBytes().length);
                                            exchange.sendResponseHeaders(404, -1);
                                        }
                                    });
                                    replacement.start();
                                    try {
                                        var second = new Order(608, Scenario.SAME);
                                        payables.add(new Payable(second, calculation.compare(second)));
                                        verify(next(reports), Status.REPLAY_CONTRACT_MISMATCH, true, false);
                                        assertThat(calls).containsExactly("HEAD:0");
                                        assertThat(reports).isEmpty();
                                    } finally {
                                        replacement.stop(0);
                                    }
                                });
                    });
            ledger.verify(payables);
        }
    }

    @Test
    void optimizedAsyncSourceDoesNotSendAfterTheHeadDeadline() throws Exception {
        try (var ledger = new Ledger(); var executor = TestExecutor.fixed(1)) {
            var reports = new LinkedBlockingQueue<Report>();
            var payables = new ArrayList<Payable>();
            var enteredHead = new CountDownLatch(1);
            var releaseHead = new CountDownLatch(1);
            var repliedToHead = new CountDownLatch(1);
            var requests = new LinkedBlockingQueue<String>();
            var peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            peer.setExecutor(executor);
            peer.createContext(RemoteWire.EXTERNAL_PATH, exchange -> {
                try (exchange) {
                    requests.add(exchange.getRequestMethod() + ":" + exchange.getRequestBody().readAllBytes().length);
                    if ("HEAD".equals(exchange.getRequestMethod())) {
                        enteredHead.countDown();
                        try {
                            releaseHead.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        exchange.getResponseHeaders().set(RemoteWire.EXTERNAL_CONTRACT,
                                exchange.getRequestHeaders().getFirst(RemoteWire.EXTERNAL_CONTRACT));
                        exchange.sendResponseHeaders(204, -1);
                    }
                } finally {
                    repliedToHead.countDown();
                }
            });
            peer.start();
            try {
                runner(ledger.origin(), reports, "SOURCE", peer.getAddress().getPort(), true, 16, 4096)
                        .withPropertyValues("shadow.remote-head-optimization=true", "shadow.remote-async-http=true")
                        .run(source -> {
                            var calculation = orderSource(source.getBean(RemoteSource.class),
                                    endpoint(source.getBean(ExternalHttp.class)));
                            var order = new Order(609, Scenario.SAME);
                            payables.add(new Payable(order, calculation.compare(order)));
                            assertThat(enteredHead.await(2, TimeUnit.SECONDS)).isTrue();
                            verify(next(reports), Status.TIMED_OUT, true, false);
                            releaseHead.countDown();
                            assertThat(repliedToHead.await(2, TimeUnit.SECONDS)).isTrue();
                            assertThat(requests.poll(100, TimeUnit.MILLISECONDS)).isEqualTo("HEAD:0");
                            assertThat(requests.poll(150, TimeUnit.MILLISECONDS)).isNull();
                            assertThat(reports).isEmpty();
                        });
            } finally {
                releaseHead.countDown();
                peer.stop(0);
            }
            ledger.verify(payables);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {503, 200})
    @ExtendWith(OutputCaptureExtension.class)
    void failedReplayPostReportsSafeDiagnosticsWithoutResending(int status, CapturedOutput log) throws Exception {
        try (var ledger = new Ledger()) {
            var reports = new LinkedBlockingQueue<Report>();
            var requests = new ConcurrentLinkedQueue<String>();
            var order = new Order(610, Scenario.SAME);
            var peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            peer.createContext(RemoteWire.EXTERNAL_PATH, exchange -> {
                try (exchange) {
                    requests.add(exchange.getRequestMethod());
                    exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                    if ("HEAD".equals(exchange.getRequestMethod())) {
                        exchange.getResponseHeaders().set(RemoteWire.EXTERNAL_CONTRACT,
                                exchange.getRequestHeaders().getFirst(RemoteWire.EXTERNAL_CONTRACT));
                        exchange.sendResponseHeaders(204, -1);
                    } else {
                        exchange.getResponseHeaders().set("Connection", "close");
                        exchange.sendResponseHeaders(status, status == 200 ? 16 : -1);
                        if (status == 200) {
                            exchange.getResponseBody().write(1);
                        }
                    }
                }
            });
            var logging = LoggingSystem.get(getClass().getClassLoader());
            String logger = RemoteSource.class.getName();
            var previous = logging.getLoggerConfiguration(logger);
            peer.start();
            try {
                logging.setLogLevel(logger, LogLevel.DEBUG);
                runner(ledger.origin(), reports, "SOURCE", peer.getAddress().getPort(), true, 16, 4096)
                        .withPropertyValues("shadow.timeout=4s").run(source -> {
                            var calculation = orderSource(source.getBean(RemoteSource.class),
                                    endpoint(source.getBean(ExternalHttp.class)));
                            long value = calculation.compare(order);
                            verify(next(reports), Status.REMOTE_TRANSPORT_FAILED, true, false);
                            ledger.verify(List.of(new Payable(order, value)));
                            assertThat(reports).isEmpty();
                        });
                assertThat(requests).containsExactly("HEAD", "POST");
                assertThat(log.getAll()).doesNotContain(testToken());
                if (status == 200) {
                    assertThat(log.getAll()).containsPattern(
                            "Shadow remote HTTP failure stage=POST status=(200|unavailable) exception=java\\.io\\.IOException");
                } else {
                    assertThat(log.getAll()).contains("Shadow remote HTTP failure stage=POST status=" + status);
                }
            } finally {
                logging.setLogLevel(logger, previous == null ? null : previous.getConfiguredLevel());
                peer.stop(0);
            }
        }
    }

    private static List<Payable> orders(URI origin, String role, int port, boolean enabled, int count, int bytes,
                                        boolean child) {
        var reports = new LinkedBlockingQueue<Report>();
        List<Payable> results = new ArrayList<>();
        runner(origin, reports, role, port, enabled, count, bytes).run(context -> {
            var calls = endpoint(context.getBean(ExternalHttp.class));
            Calculation calculation;
            if ("LOCAL".equals(role)) {
                var shadow = context.getBean(Shadow.class);
                calculation = order -> shadow.compare(OPERATION, order, sampling(order),
                        (input, trace) -> baseline(calls, input), (input, trace) -> candidate(calls, input));
            } else {
                calculation = orderSource(context.getBean(RemoteSource.class), calls)::compare;
            }
            for (Scenario scenario : Scenario.values()) {
                Order order = new Order(100 + scenario.ordinal(), scenario);
                results.add(new Payable(order, calculation.compare(order)));
                if (scenario == Scenario.SKIPPED) {
                    assertThat(reports.poll(150, TimeUnit.MILLISECONDS)).isNull();
                } else {
                    Report report = next(reports);
                    verify(report, scenario.status, scenario.started, scenario.replayed);
                    if (scenario.replayed) {
                        assertThat(report.finalCheck().value()).isEqualTo(scenario == Scenario.MISMATCH
                                ? Report.Verdict.MISMATCH : Report.Verdict.MATCH);
                    }
                    if (scenario == Scenario.LATE) {
                        assertThat(reports.poll(1250, TimeUnit.MILLISECONDS)).isNull();
                    }
                }
            }
            try (var threads = TestExecutor.fixed(6)) {
                var tasks = new ArrayList<java.util.concurrent.Future<Payable>>();
                for (int index = 1; index <= CONCURRENT; index++) {
                    Order order = new Order(200 + index, Scenario.SAME);
                    tasks.add(threads.submit(() -> new Payable(order, calculation.compare(order))));
                }
                for (var task : tasks) {
                    results.add(task.get(10, TimeUnit.SECONDS));
                    Report report = next(reports);
                    verify(report, Status.COMPARED, true, true);
                    assertThat(report.finalCheck().value()).isEqualTo(Report.Verdict.MATCH);
                }
            }
            Order reuse = new Order(301, Scenario.SAME);
            results.add(new Payable(reuse, calculation.compare(reuse)));
            Report report = next(reports);
            verify(report, Status.COMPARED, true, true);
            assertThat(report.finalCheck().value()).isEqualTo(Report.Verdict.MATCH);
            assertThat(reports.poll(50, TimeUnit.MILLISECONDS)).isNull();
            if (!child) {
                assertThat(ExternalReplay.recording()).isNull();
            }
        });
        return results;
    }

    private static Shadow.Sampling sampling(Order order) {
        return new Shadow.Sampling(order.scenario() == Scenario.SKIPPED ? 0 : 1);
    }

    private static RemoteSource.Calculation<Order, Long, Exception> orderSource(RemoteSource source,
                                                                                 ExternalHttp.Endpoint endpoint) {
        return source.register(CONTRACT, order -> Map.of("order", (long) order.id(), "scenario", (long) order.scenario().ordinal()),
                ExternalReplayIntegrationTest::sampling, (order, trace) -> baseline(endpoint, order));
    }

    private static ExternalHttp.Endpoint endpoint(ExternalHttp client) {
        return client.endpoint("quote");
    }

    @Configuration(proxyBeanMethods = false)
    static class TargetOperation {
        @Bean
        RemoteTargetOperation<Order, Long> externalOperation(ExternalHttp client) {
            var endpoint = endpoint(client);
            return new RemoteTargetOperation<>(CONTRACT, ExternalReplayIntegrationTest::decode,
                    (order, trace) -> candidate(endpoint, order));
        }
    }

    private static Order decode(Map<String, Long> fields) {
        return new Order(Math.toIntExact(fields.get("order")), Scenario.values()[Math.toIntExact(fields.get("scenario"))]);
    }

    private static long baseline(ExternalHttp.Endpoint endpoint, Order order) throws Exception {
        if (order.scenario() == Scenario.MISSING) {
            return 123;
        }
        if (order.scenario() == Scenario.SOURCE_EXCEPTION) {
            try {
                return quote(endpoint, order, "first");
            } catch (IOException expected) {
                return 123;
            }
        }
        long first = quote(endpoint, order, "first");
        return switch (order.scenario()) {
            case MULTI, REVERSED -> first + quote(endpoint, order, "second");
            case SOURCE_DUPLICATE -> first + quote(endpoint, order, "first");
            default -> first + order.id();
        };
    }

    private static long candidate(ExternalHttp.Endpoint endpoint, Order order) throws Exception {
        try {
            return switch (order.scenario()) {
                case REVERSED -> quote(endpoint, order, "second") + quote(endpoint, order, "first");
                case MULTI -> quote(endpoint, order, "first") + quote(endpoint, order, "second");
                case OMITTED -> 123;
                case CANDIDATE_DUPLICATE -> quote(endpoint, order, "first") + quote(endpoint, order, "first");
                case EXTRA -> quote(endpoint, order, "first") + quote(endpoint, order, "second");
                case QUERY_CHANGED -> send(endpoint, order, "first", "POST", path(order, "first") + "&changed=1", HEADERS, BODY);
                case BODY_CHANGED -> send(endpoint, order, "first", "POST", path(order, "first"), HEADERS, ascii("18"));
                case METHOD_CHANGED -> send(endpoint, order, "first", "PUT", path(order, "first"), HEADERS, BODY);
                case PATH_CHANGED -> send(endpoint, order, "first", "POST", path(order, "other"), HEADERS, BODY);
                case HEADER_CHANGED -> send(endpoint, order, "first", "POST", path(order, "first"),
                        Map.of("Content-Type", "application/json", "Accept", "application/json"), BODY);
                case MISMATCH -> quote(endpoint, order, "first") + order.id() + 7;
                case LATE -> {
                    long finish = System.nanoTime() + DEADLINE.multipliedBy(2).toNanos();
                    while (System.nanoTime() < finish) {
                        LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
                        Thread.interrupted();
                    }
                    yield quote(endpoint, order, "first");
                }
                default -> quote(endpoint, order, "first") + order.id();
            };
        } catch (ExternalReplay.Failure ignored) {
            return 123;
        }
    }

    private static long quote(ExternalHttp.Endpoint endpoint, Order order, String repeat) throws Exception {
        return send(endpoint, order, repeat, "POST", path(order, repeat), HEADERS, BODY);
    }

    private static String path(Order order, String repeat) {
        return "/quote/" + order.id() + "/" + repeat + "?scenario=" + order.scenario().ordinal();
    }

    private static long send(ExternalHttp.Endpoint endpoint, Order order, String repeat, String method, String target,
                             Map<String, String> headers, byte[] body) throws Exception {
        var result = endpoint.send("test-order-" + order.id(), repeat, method, target, headers, body);
        assertThat(result.statusCode()).isEqualTo(200);
        return Long.parseLong(new String(result.body(), StandardCharsets.US_ASCII));
    }

    static Report next(LinkedBlockingQueue<Report> reports) throws InterruptedException {
        Report report = reports.poll(8, TimeUnit.SECONDS);
        assertThat(report).isNotNull();
        return report;
    }

    static void verify(Report report, Status status, boolean started, boolean replayed) {
        assertThat(report.status()).isEqualTo(status);
        assertThat(report.candidateStarted()).isEqualTo(started);
        assertThat(report.externalReplay()).isEqualTo(replayed);
        if (replayed) {
            assertThat(report.finalCheck().time()).isEqualTo(Report.Verdict.EXCLUDED);
            assertThat(report.finalCheck().timing()).isNull();
        } else {
            assertThat(report.finalCheck()).isNull();
        }
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    static Process fork(Class<?> fixture, Path log, String token, String... arguments) throws IOException {
        return fork(testClasspath(), fixture, log, token, arguments);
    }

    static String testClasspath() {
        return System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    }

    static Process fork(String classpath, Class<?> fixture, Path log, String token, String... arguments)
            throws IOException {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                classpath, fixture.getName()));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        process.environment().put("EXTERNAL_REPLAY_TEST_TOKEN", token);
        return process.start();
    }

    static int awaitTarget(Process process, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (process.isAlive() && System.nanoTime() < deadline) {
            for (String line : Files.readAllLines(log)) {
                if (line.startsWith("READY ")) {
                    return Integer.parseInt(line.substring(6));
                }
            }
            Thread.sleep(75);
        }
        throw new AssertionError(failureSummary(log));
    }

    static String failureSummary(Path log) {
        try {
            return Files.readAllLines(log).stream().filter(line -> line.contains("Exception") || line.contains("Assertion"))
                    .limit(5).toList().toString();
        } catch (IOException failure) {
            return "Could not read fixture result";
        }
    }

    private static List<Payable> readPayables(Path log) throws IOException {
        return Files.readAllLines(log).stream().filter(line -> line.startsWith("ORDER ")).map(line -> {
            String[] fields = line.split(" ");
            return new Payable(new Order(Integer.parseInt(fields[1]), Scenario.valueOf(fields[2])), Long.parseLong(fields[3]));
        }).toList();
    }

    static void stop(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
            }
        }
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
        SAME(Status.COMPARED, true, true),
        MISMATCH(Status.COMPARED, true, true),
        QUERY_CHANGED(Status.REPLAY_REQUEST_CHANGED, true, false),
        PATH_CHANGED(Status.REPLAY_REQUEST_CHANGED, true, false),
        METHOD_CHANGED(Status.REPLAY_REQUEST_CHANGED, true, false),
        BODY_CHANGED(Status.REPLAY_REQUEST_CHANGED, true, false),
        HEADER_CHANGED(Status.REPLAY_REQUEST_CHANGED, true, false),
        MISSING(Status.REPLAY_MISSING, true, false),
        MULTI(Status.COMPARED, true, true),
        REVERSED(Status.REPLAY_ORDER_CHANGED, true, false),
        OMITTED(Status.REPLAY_UNCONSUMED, true, false),
        EXTRA(Status.REPLAY_EXTRA_CALL, true, false),
        SOURCE_DUPLICATE(Status.REPLAY_DUPLICATE, false, false),
        CANDIDATE_DUPLICATE(Status.REPLAY_DUPLICATE, true, false),
        UNSUPPORTED(Status.REPLAY_UNSUPPORTED_RESPONSE, false, false),
        SENSITIVE_RESPONSE(Status.REPLAY_UNSUPPORTED_RESPONSE, false, false),
        SOURCE_EXCEPTION(Status.REPLAY_SOURCE_CALL_FAILED, false, false),
        SKIPPED(null, false, false),
        LATE(Status.TIMED_OUT, true, false);

        final Status status;
        final boolean started;
        final boolean replayed;

        Scenario(Status status, boolean started, boolean replayed) {
            this.status = status;
            this.started = started;
            this.replayed = replayed;
        }
    }

    private record Delivery(String path, String query, String method, String body, long value) {
    }

    private static final class Ledger implements AutoCloseable {
        private final HttpServer server;
        private final java.util.concurrent.ExecutorService threads = TestExecutor.fixed(8);
        private final AtomicInteger sequence = new AtomicInteger(50_000);
        private final ConcurrentLinkedQueue<Delivery> received = new ConcurrentLinkedQueue<>();

        Ledger() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            server.setExecutor(threads);
            server.createContext("/quote", exchange -> {
                try (exchange) {
                    var uri = exchange.getRequestURI();
                    long value = sequence.incrementAndGet();
                    received.add(new Delivery(uri.getRawPath(), uri.getRawQuery(), exchange.getRequestMethod(),
                            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII), value));
                    Scenario scenario = Scenario.values()[Integer.parseInt(uri.getRawQuery().split("[=&]")[1])];
                    if (scenario == Scenario.SOURCE_EXCEPTION) {
                        Thread.sleep(1400);
                    }
                    byte[] body = ascii((scenario == Scenario.UNSUPPORTED ? "+" : "") + value);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    if (scenario == Scenario.SENSITIVE_RESPONSE) {
                        exchange.getResponseHeaders().set("Set-Cookie", "synthetic=excluded");
                    }
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
        }

        URI origin() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        void verify(List<Payable> payables) {
            int expectedDeliveries = 0;
            for (Payable payable : payables) {
                Order order = payable.order();
                List<Delivery> calls = received.stream()
                        .filter(delivery -> delivery.path().startsWith("/quote/" + order.id() + "/")).toList();
                assertThat(calls).allSatisfy(delivery -> {
                    assertThat(delivery.query()).isEqualTo("scenario=" + order.scenario().ordinal());
                    assertThat(delivery.method()).isEqualTo("POST");
                    assertThat(delivery.body()).isEqualTo("17");
                });
                List<String> slots = switch (order.scenario()) {
                    case MISSING -> List.of();
                    case MULTI, REVERSED -> List.of("first", "second");
                    case SOURCE_DUPLICATE -> List.of("first", "first");
                    default -> List.of("first");
                };
                expectedDeliveries += slots.size();
                assertThat(calls.stream().map(Delivery::path))
                        .containsExactlyElementsOf(slots.stream().map(slot -> "/quote/" + order.id() + "/" + slot).toList());
                long expected = switch (order.scenario()) {
                    case MISSING, SOURCE_EXCEPTION -> 123;
                    case MULTI, REVERSED, SOURCE_DUPLICATE -> calls.get(0).value() + calls.get(1).value();
                    default -> calls.get(0).value() + order.id();
                };
                assertThat(payable.value()).isEqualTo(expected);
            }
            assertThat(received).hasSize(expectedDeliveries);
            assertThat(received.stream().map(Delivery::value).distinct().count()).isEqualTo(expectedDeliveries);
        }

        @Override
        public void close() {
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
