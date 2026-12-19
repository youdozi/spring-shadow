package local.shadow.boot;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.RemoteTrace;
import local.shadow.Report;
import local.shadow.Report.Key;
import local.shadow.Report.Status;
import local.shadow.Report.Structure;
import local.shadow.Report.Verdict;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowStep;
import local.shadow.TestExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RemoteIntegrationTest {
    private static final String TOKEN = UUID.randomUUID().toString().replace("-", "");
    private static final RemoteContract CONTRACT = new RemoteContract("synthetic", 3, Set.of("amount"),
            Set.of("value", "time", "repeat", "optional", "candidate-only", "off"));
    private static final Policy VALUE = new Policy(Mode.VALUE, Duration.ofMillis(1), 0.20);

    private final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final AtomicInteger baselineRuns = new AtomicInteger();
    private final AtomicInteger targetRuns = new AtomicInteger();
    private final CountDownLatch firstCandidateEntered = new CountDownLatch(1);
    private final CountDownLatch releaseFirstCandidate = new CountDownLatch(1);
    private final CountDownLatch finishedSlowCandidate = new CountDownLatch(1);

    @Test
    void matchesConcurrentRequestsAcrossTwoSpringContexts() {
        pair("2s", (source, target) -> {
            try (var callers = TestExecutor.fixed(12)) {
                var results = new ArrayList<java.util.concurrent.Future<Integer>>();
                for (int amount = 1; amount <= 24; amount++) {
                    int input = amount;
                    results.add(callers.submit(() -> calculation(source).compare(new Input(input))));
                }
                for (int index = 0; index < results.size(); index++) {
                    assertThat(results.get(index).get(5, TimeUnit.SECONDS)).isEqualTo(index + 1);
                }
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            var ids = new java.util.HashSet<UUID>();
            for (int index = 0; index < 24; index++) {
                Report report = takeReport();
                assertThat(report.status()).isEqualTo(Status.COMPARED);
                assertThat(report.finalCheck().value()).isEqualTo(Verdict.MATCH);
                assertThat(report.httpNanos()).isPositive();
                assertThat(report.queueNanos()).isNotNegative();
                assertThat(ids.add(report.comparisonId())).isTrue();
                assertThat(check(report, "value", "@ShadowStep").value()).isEqualTo(Verdict.MATCH);
                assertThat(check(report, "time", "@ShadowStep").value()).isEqualTo(Verdict.DISABLED);
                assertThat(check(report, "time", "@ShadowStep").timing()).isNotNull();
                assertThat(check(report, "repeat", "b").value()).isEqualTo(Verdict.MATCH);
                assertThat(report.steps()).noneMatch(step -> step.key().stepId().equals("off"));
            }
            assertThat(baselineRuns).hasValue(24);
            assertThat(targetRuns).hasValue(24);
            assertThat(reports).isEmpty();
            var sourceMeters = source.getBean(SimpleMeterRegistry.class);
            var targetMeters = target.getBean(SimpleMeterRegistry.class);
            assertThat(sourceMeters.find("shadow.remote.circuit.state").gauge()).isNull();
            assertThat(sourceMeters.get("shadow.remote.http.attempts").tag("operation", "synthetic")
                    .functionCounter().count()).isEqualTo(24);
            assertThat(sourceMeters.get("shadow.remote.http").timer().count()).isEqualTo(24);
            assertThat(sourceMeters.get("shadow.execution").tags("scope", "step.time", "side", "to-be")
                    .timer().count()).isEqualTo(24);
            assertThat(targetMeters.get("shadow.remote.target.captures").counter().count()).isEqualTo(24);
            assertThat(targetMeters.get("shadow.remote.target.execution").tag("scope", "step.time")
                    .timer().count()).isEqualTo(24);
        });
    }

    @Test
    void canActivateAStartupDisabledSourceWithoutRecreatingTheContext() {
        runner().withPropertyValues("shadow.role=TARGET")
                .withBean(TargetCalculation.class, () -> new TargetCalculation(targetRuns, finishedSlowCandidate,
                        firstCandidateEntered, releaseFirstCandidate))
                .withUserConfiguration(TargetBeans.class)
                .run(target -> sourceRunner(target.getBean(RemoteTarget.class).port(), "2s")
                        .withPropertyValues("shadow.enabled=false", "shadow.runtime-control.enabled=true",
                                "shadow.metrics.enabled=false")
                        .run(source -> {
                            Shadow shadow = source.getBean(Shadow.class);
                            assertThat(source).doesNotHaveBean(ShadowAutoConfiguration.ShadowMetrics.class);
                            assertThat(calculation(source).compare(new Input(4))).isEqualTo(4);
                            assertThat(shadow.candidateSubmissionCount()).isZero();
                            shadow.configureRuntime(new Shadow.RuntimeConfiguration(true, 1));
                            assertThat(calculation(source).compare(new Input(4))).isEqualTo(4);
                            assertThat(takeReport().status()).isEqualTo(Status.COMPARED);
                            shadow.configureRuntime(new Shadow.RuntimeConfiguration(false, 1));
                            assertThat(calculation(source).compare(new Input(4))).isEqualTo(4);
                            assertThat(shadow.candidateSubmissionCount()).isOne();
                            assertThat(targetRuns).hasValue(1);
                        }));
    }

    @Test
    void preparedRemoteConnectionKeepsCandidateAuthorizationAndCounters() {
        var property = "shadow.remote-connection-preparation=true";
        runner().withPropertyValues("shadow.role=TARGET", property)
                .withBean(TargetCalculation.class, () -> new TargetCalculation(targetRuns, finishedSlowCandidate,
                        firstCandidateEntered, releaseFirstCandidate))
                .withUserConfiguration(TargetBeans.class)
                .run(target -> {
                    int port = target.getBean(RemoteTarget.class).port();
                    sourceRunner(port, "2s").withPropertyValues(property, "shadow.remote-async-http=true",
                            "shadow.remote-preparation-connections=4", "shadow.report-capture-capacity=4").run(source -> {
                        var remote = source.getBean(RemoteSource.class);
                        long end = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                        while (remote.connectionPreparation().status() == HttpConnectionPreparation.Status.RUNNING
                                && System.nanoTime() < end) {
                            Thread.sleep(5);
                        }
                        assertThat(remote.connectionPreparation().status())
                                .isEqualTo(HttpConnectionPreparation.Status.SUCCEEDED);
                        assertThat(remote.connectionPreparation().attempts()).isEqualTo(4);
                        assertThat(targetRuns.get()).isZero();
                        var attempts = source.getBean(SimpleMeterRegistry.class).get("shadow.remote.http.attempts")
                                .tag("operation", "synthetic").functionCounter();
                        assertThat(attempts.count()).isZero();
                        assertThat(calculation(source).compare(new Input(5))).isEqualTo(5);
                        assertThat(takeReport().status()).isEqualTo(Status.COMPARED);
                        assertThat(attempts.count()).isEqualTo(1);
                        var client = HttpClient.newHttpClient();
                        URI readiness = URI.create("http://127.0.0.1:" + port + HttpConnectionPreparation.PATH);
                        var withoutToken = HttpRequest.newBuilder(readiness)
                                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
                        assertThat(client.send(withoutToken, HttpResponse.BodyHandlers.discarding()).statusCode())
                                .isEqualTo(403);
                        assertThat(post(client, port, new RemoteWire.Header(CONTRACT, UUID.randomUUID()),
                                Map.of("amount", 5L), false)).isEqualTo(403);
                        assertThat(targetRuns.get()).isEqualTo(1);
                    });
                });
    }

    @Test
    void saturatedHttpIoExecutorKeepsTheHttpClientUsable() {
        pair("2s", (source, target) -> {
            var releaseIo = new CountDownLatch(1);
            var ioEntered = new CountDownLatch(1);
            var rejected = new AtomicInteger();
            try {
                var field = RemoteSource.class.getDeclaredField("httpIo");
                field.setAccessible(true);
                var io = (ThreadPoolExecutor) field.get(source.getBean(RemoteSource.class));
                var original = io.getRejectedExecutionHandler();
                io.setRejectedExecutionHandler((task, pool) -> {
                    rejected.incrementAndGet();
                    original.rejectedExecution(task, pool);
                });
                io.execute(() -> {
                    ioEntered.countDown();
                    try {
                        releaseIo.await(4, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
                assertThat(ioEntered.await(2, TimeUnit.SECONDS)).isTrue();
                io.execute(() -> {});
                assertThat(io.getQueue().remainingCapacity()).isZero();
                assertThat(calculation(source).compare(new Input(5))).isEqualTo(5);
                Report saturated = takeReport();

                releaseIo.countDown();
                assertThat(calculation(source).compare(new Input(6))).isEqualTo(6);
                Report after = takeReport();

                assertThat(rejected.get()).isPositive();
                assertThat(java.util.List.of(saturated.status(), after.status()))
                        .containsExactly(Status.COMPARED, Status.COMPARED);
                assertThat(targetRuns.get()).isEqualTo(2);
            } catch (ReflectiveOperationException | InterruptedException failure) {
                throw new AssertionError(failure);
            } finally {
                releaseIo.countDown();
            }
        }, "shadow.remote-async-http=true", "shadow.remote-connection-preparation=false",
                "shadow.workers=1", "shadow.queue-capacity=1");
    }

    @Test
    void reversedHttpCompletionKeepsComparisonIdentityAndValues() {
        pair("5s", (source, target) -> {
            var calculation = calculation(source);
            assertThat(calculation.compare(new Input(51))).isEqualTo(51);
            try {
                assertThat(firstCandidateEntered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(calculation.compare(new Input(52))).isEqualTo(52);
                Report second = takeReport();
                assertThat(second.status()).isEqualTo(Status.COMPARED);
                assertThat(second.finalCheck().value()).isEqualTo(Verdict.MISMATCH);
                assertThat(second.steps()).anySatisfy(check ->
                        assertThat(check.value()).isEqualTo(Verdict.MISMATCH));
                releaseFirstCandidate.countDown();
                Report first = takeReport();
                assertThat(first.status()).isEqualTo(Status.COMPARED);
                assertThat(first.finalCheck().value()).isEqualTo(Verdict.MATCH);
                assertThat(first.comparisonId()).isNotEqualTo(second.comparisonId());
                assertThat(targetRuns).hasValue(2);
                assertThat(reports).isEmpty();
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            } finally {
                releaseFirstCandidate.countDown();
            }
        });
    }

    @Test
    void remoteIoWorkersEndWithTheirSourceContextAndStayAbsentOutsideRemoteSource() throws InterruptedException {
        Set<Thread> initial = remoteHttpThreads();
        var owned = new ArrayList<Thread>();
        pair("5s", (source, target) -> {
            var calculation = calculation(source);
            try {
                assertThat(calculation.compare(new Input(51))).isEqualTo(51);
                assertThat(firstCandidateEntered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(calculation.compare(new Input(52))).isEqualTo(52);
                assertThat(takeReport().status()).isEqualTo(Status.COMPARED);
                remoteHttpThreads().stream().filter(thread -> !initial.contains(thread)).forEach(owned::add);
                assertThat(owned).hasSize(2);
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
        }, "shadow.remote-async-http=true", "shadow.workers=2");

        releaseFirstCandidate.countDown();
        for (Thread thread : owned) {
            thread.join(2000);
            assertThat(thread.isAlive()).as(thread.getName()).isFalse();
        }
        assertThat(takeReport().status()).isEqualTo(Status.CLOSED);
        assertThat(reports).isEmpty();
        runner().withPropertyValues("shadow.enabled=false", "shadow.role=SOURCE", "shadow.remote-async-http=true")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(RemoteSource.class);
                    assertThat(remoteHttpThreads()).isSubsetOf(initial);
                });
        sourceRunner(1, "5s").withPropertyValues("shadow.sample-rate=0", "shadow.remote-async-http=true")
                .run(context -> {
                    assertThat(calculation(context).compare(new Input(5))).isEqualTo(5);
                    assertThat(remoteHttpThreads()).isSubsetOf(initial);
                });
        runner().withPropertyValues("shadow.mode=LOCAL", "shadow.role=SOURCE", "shadow.remote-async-http=true")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(RemoteSource.class);
                    assertThat(remoteHttpThreads()).isSubsetOf(initial);
                });
    }

    private static Set<Thread> remoteHttpThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("shadow-remote-io-")
                        || thread.getName().startsWith("shadow-remote-http-"))
                .collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void detectsMissingExtraDuplicateAndMatchesRepeatKeysRegardlessOfOrder() {
        pair("2s", (source, target) -> {
            assertThat(calculation(source).compare(new Input(42))).isEqualTo(42);
            Report report = takeReport();
            assertThat(report.status()).isEqualTo(Status.COMPARED);
            assertThat(check(report, "optional", "one").structure()).isEqualTo(Structure.MISSING);
            assertThat(check(report, "candidate-only", "one").structure()).isEqualTo(Structure.EXTRA);
            assertThat(check(report, "repeat", "old").structure()).isEqualTo(Structure.MISSING);
            assertThat(check(report, "repeat", "old").value()).isEqualTo(Verdict.EXCLUDED);
            assertThat(check(report, "repeat", "new").structure()).isEqualTo(Structure.EXTRA);
            assertThat(check(report, "repeat", "new").value()).isEqualTo(Verdict.EXCLUDED);
            Report.Check duplicate = check(report, "repeat", "a");
            assertThat(duplicate.structure()).isEqualTo(Structure.DUPLICATE);
            assertThat(duplicate.baselineCount()).isOne();
            assertThat(duplicate.candidateCount()).isEqualTo(2);
            assertThat(duplicate.value()).isEqualTo(Verdict.EXCLUDED);
            assertThat(check(report, "repeat", "b").structure()).isEqualTo(Structure.MATCHED);
        });
    }

    @Test
    void preservesBaselineExceptionsAndSkipsUnsampledRequests() {
        runner().withPropertyValues("shadow.role=SOURCE", "shadow.sample-rate=0",
                        "shadow.target.url=http://127.0.0.1:1" + RemoteWire.PATH)
                .withBean(ReportCollector.class, () -> reports::add)
                .run(context -> {
                    RuntimeException original = new IllegalStateException();
                    RemoteSource source = context.getBean(RemoteSource.class);
                    var operation = source.<Input, Integer, RuntimeException>register(CONTRACT, input -> {
                        throw new AssertionError("Unsampled input must not be encoded");
                    }, (input, trace) -> {
                        baselineRuns.incrementAndGet();
                        if (input.amount() < 0) {
                            throw original;
                        }
                        return input.amount();
                    });
                    assertThat(operation.compare(new Input(5))).isEqualTo(5);
                    assertSame(original, assertThrows(IllegalStateException.class,
                            () -> operation.compare(new Input(-1))));
                    assertThat(baselineRuns).hasValue(2);
                    assertThat(reports).isEmpty();
                });
        pair("2s", (source, target) -> {
            assertThrows(IllegalArgumentException.class, () -> calculation(source).compare(new Input(-2)));
            assertThat(targetRuns).hasValue(0);
            assertThat(reports).isEmpty();
        });
    }

    @Test
    void isolatesCandidateErrorAndTargetShutdown() {
        pair("2s", (source, target) -> {
            assertThat(calculation(source).compare(new Input(77))).isEqualTo(77);
            assertThat(takeReport().status()).isEqualTo(Status.CANDIDATE_FAILED);
            target.getBean(RemoteTarget.class).close();
            assertThat(calculation(source).compare(new Input(8))).isEqualTo(8);
            assertThat(takeReport().status()).isEqualTo(Status.REMOTE_TRANSPORT_FAILED);
            assertThat(baselineRuns).hasValue(2);
            assertThat(targetRuns).hasValue(1);
            assertThat(reports).isEmpty();
        });
    }

    @Test
    void countsTransportFailureAndKeepsBusinessOutcomesAndOperationsIndependent() {
        pair("2s", (source, target) -> {
            var calculation = calculation(source);
            var meters = source.getBean(SimpleMeterRegistry.class);
            var state = meters.get("shadow.remote.circuit.state").tag("operation", "synthetic").gauge();
            assertThat(calculation.compare(new Input(77))).isEqualTo(77);
            assertThat(takeReport().status()).isEqualTo(Status.CANDIDATE_FAILED);
            assertThat(calculation.compare(new Input(52))).isEqualTo(52);
            Report mismatch = takeReport();
            assertThat(mismatch.status()).isEqualTo(Status.COMPARED);
            assertThat(mismatch.finalCheck().value()).isEqualTo(Verdict.MISMATCH);
            assertThat(state.value()).isZero();

            target.getBean(RemoteTarget.class).close();
            assertThat(calculation.compare(new Input(8))).isEqualTo(8);
            assertThat(takeReport().status()).isEqualTo(Status.REMOTE_TRANSPORT_FAILED);
            assertThat(state.value()).isEqualTo(1);
            assertThat(calculation.compare(new Input(9))).isEqualTo(9);
            Report blocked = takeReport();
            assertThat(blocked.status()).isEqualTo(Status.REMOTE_CIRCUIT_OPEN);
            assertThat(blocked.candidateStarted()).isFalse();
            assertThat(blocked.httpNanos()).isNull();
            assertThat(blocked.finalCheck()).isNull();

            var independent = source.getBean(RemoteSource.class).register(
                    new RemoteContract("independent", 1, Set.of("amount"), Set.of()),
                    (Input input) -> Map.of("amount", (long) input.amount()), (input, trace) -> input.amount());
            assertThat(independent.compare(new Input(10))).isEqualTo(10);
            assertThat(takeReport().status()).isEqualTo(Status.REMOTE_TRANSPORT_FAILED);
            assertThat(meters.get("shadow.remote.http.attempts").tag("operation", "synthetic")
                    .functionCounter().count()).isEqualTo(3);
            assertThat(meters.get("shadow.remote.http.attempts").tag("operation", "independent")
                    .functionCounter().count()).isEqualTo(1);
            assertThat(meters.get("shadow.remote.circuit.blocked").tag("operation", "synthetic")
                    .functionCounter().count()).isEqualTo(1);
            assertThat(baselineRuns).hasValue(4);
            assertThat(targetRuns).hasValue(2);
            assertThat(reports).isEmpty();
        }, "shadow.circuit-breaker.enabled=true", "shadow.circuit-breaker.failure-threshold=1",
                "shadow.circuit-breaker.open-duration=30s");
    }

    @Test
    void bindsAndValidatesBreakerSettingsOnlyForRemoteSource() {
        sourceRunner(1, "2s").withPropertyValues("shadow.circuit-breaker.enabled=true",
                "shadow.circuit-breaker.failure-threshold=0").run(source -> assertThat(source).hasFailed());
        sourceRunner(1, "2s").withPropertyValues("shadow.circuit-breaker.open-duration=0ms")
                .run(source -> assertThat(source).hasFailed());
        runner().withPropertyValues("shadow.role=TARGET", "shadow.circuit-breaker.open-duration=0ms")
                .withBean(TargetCalculation.class, () -> new TargetCalculation(targetRuns, finishedSlowCandidate,
                        firstCandidateEntered, releaseFirstCandidate))
                .withUserConfiguration(TargetBeans.class)
                .run(target -> assertThat(target).hasNotFailed());
    }

    @Test
    void timesOutOnceEvenWhenTargetFinishesLate() {
        pair("500ms", (source, target) -> {
            assertThat(calculation(source).compare(new Input(8))).isEqualTo(8);
            assertThat(takeReport().status()).isEqualTo(Status.COMPARED);
            assertThat(calculation(source).compare(new Input(99))).isEqualTo(99);
            Report timeout = takeReport();
            assertThat(timeout.status()).isEqualTo(Status.TIMED_OUT);
            assertThat(timeout.finalCheck()).isNull();
            try {
                assertThat(finishedSlowCandidate.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(reports.poll(250, TimeUnit.MILLISECONDS)).isNull();
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            assertThat(source.getBean(Shadow.class).outcomeCount(Status.TIMED_OUT)).isOne();
            assertThat(targetRuns).hasValue(2);
        });
    }

    @Test
    void rejectsWrongResponseIdentityVersionAndOversizedBody() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        HttpServer fake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        fake.createContext(RemoteWire.PATH, exchange -> {
            try (exchange) {
                var request = RemoteWire.readRequest(exchange.getRequestBody().readAllBytes());
                var header = request.header();
                var trace = new RemoteTrace(new RemoteTrace.Sample(VALUE, 1, 11L, null, true), Map.of());
                int sequence = requests.incrementAndGet();
                if (sequence == 1 || sequence == 9) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                byte[] body = switch (sequence) {
                    case 2 -> RemoteWire.response(new RemoteWire.Header(header.operation(), header.schemaVersion(),
                            UUID.randomUUID()), trace, 1024);
                    case 3 -> RemoteWire.response(new RemoteWire.Header("different", header.schemaVersion(),
                            header.id()), trace, 1024);
                    case 4 -> RemoteWire.response(new RemoteWire.Header(header.operation(), header.schemaVersion() + 1,
                            header.id()), trace, 1024);
                    case 5 -> new byte[4096];
                    case 6 -> {
                        byte[] valid = RemoteWire.response(header, trace, 1024);
                        yield java.util.Arrays.copyOf(valid, 8);
                    }
                    case 8 -> RemoteWire.response(header, new RemoteTrace(
                            new RemoteTrace.Sample(new Policy(Mode.TIME, Duration.ofMillis(1), 0.20), 1,
                                    null, 1L, true), Map.of()), 1024);
                    default -> new byte[] {0, 0, 0, 2};
                };
                exchange.getResponseHeaders().set("Content-Type", RemoteWire.CONTENT_TYPE);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        fake.start();
        try {
            sourceRunner(fake.getAddress().getPort(), "2s").withPropertyValues("shadow.max-payload-bytes=512",
                            "shadow.circuit-breaker.enabled=true", "shadow.circuit-breaker.failure-threshold=2",
                            "shadow.circuit-breaker.open-duration=30s")
                    .run(source -> {
                        assertThat(calculation(source).compare(new Input(11))).isEqualTo(11);
                        assertThat(takeReport().status()).isEqualTo(Status.REMOTE_TRANSPORT_FAILED);
                        for (int index = 0; index < 7; index++) {
                            assertThat(calculation(source).compare(new Input(11))).isEqualTo(11);
                            Report report = takeReport();
                            assertThat(report.status()).isEqualTo(Status.REMOTE_PROTOCOL_FAILED);
                            assertThat(report.finalCheck()).isNull();
                        }
                        assertThat(source.getBean(SimpleMeterRegistry.class).get("shadow.remote.circuit.state")
                                .tag("operation", "synthetic").gauge().value()).isZero();
                        assertThat(calculation(source).compare(new Input(11))).isEqualTo(11);
                        assertThat(takeReport().status()).isEqualTo(Status.REMOTE_TRANSPORT_FAILED);
                        assertThat(calculation(source).compare(new Input(11))).isEqualTo(11);
                        assertThat(takeReport().status()).isEqualTo(Status.REMOTE_CIRCUIT_OPEN);
                        assertThat(requests).hasValue(9);
                        assertThat(reports).isEmpty();
                    });
        } finally {
            fake.stop(0);
        }
    }

    @Test
    void rejectsLegacySuccessWithoutContractEcho(@TempDir Path directory) throws IOException {
        Path manifest = directory.resolve("contract.yml");
        Files.writeString(manifest, """
                operation: synthetic
                version: 1
                schemaVersion: 3
                absoluteToleranceNanos: 1000000
                relativeTolerance: 0.20
                inputs: [{id: amount, type: INT64, unit: KRW}]
                final: {mode: VALUE, type: INT64, unit: KRW}
                steps:
                  - {id: value, required: true, mode: VALUE, type: INT64, unit: KRW}
                  - {id: time, required: false, mode: TIME, type: NONE, unit: ns}
                  - {id: repeat, required: false, mode: VALUE, type: INT64, unit: count}
                  - {id: optional, required: false, mode: VALUE, type: INT64, unit: count}
                  - {id: candidate-only, required: false, mode: VALUE, type: INT64, unit: count}
                  - {id: "off", required: false, mode: TIME, type: NONE, unit: ns}
                """);
        HttpServer legacy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        legacy.createContext(RemoteWire.PATH, exchange -> {
            try (exchange) {
                var request = RemoteWire.readRequest(exchange.getRequestBody().readAllBytes());
                var trace = new RemoteTrace(new RemoteTrace.Sample(VALUE, 1, 11L, null, true), Map.of());
                byte[] body = RemoteWire.response(request.header(), trace, 1024);
                exchange.getResponseHeaders().set("Content-Type", RemoteWire.CONTENT_TYPE);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        legacy.start();
        try {
            sourceRunner(legacy.getAddress().getPort(), "2s")
                    .withPropertyValues("shadow.contract-location=file:" + manifest)
                    .run(source -> {
                        assertThat(calculation(source).compare(new Input(11))).isEqualTo(11);
                        Report report = takeReport();
                        assertThat(report.status()).isEqualTo(Status.REMOTE_CONTRACT_MISMATCH);
                        assertThat(report.finalCheck()).isNull();
                        assertThat(report.steps()).isEmpty();
                    });
        } finally {
            legacy.stop(0);
        }
    }

    @Test
    void rejectsUnapprovedFieldsAuthorizationSchemaAndReplayBeforeCandidateRuns() {
        pair("2s", (source, target) -> {
            int port = target.getBean(RemoteTarget.class).port();
            var header = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
            try {
                var client = HttpClient.newHttpClient();
                assertThat(post(client, port, header, Map.of("amount", 1L), false)).isEqualTo(403);
                assertThat(post(client, port, header, Map.of("amount", 1L, "unapproved", 2L), true))
                        .isEqualTo(400);
                assertThat(post(client, port, new RemoteWire.Header(header.operation(), 1, header.id()),
                        Map.of("amount", 1L), true)).isEqualTo(422);
                assertThat(post(client, port, new RemoteWire.Header(header.operation(), header.schemaVersion(),
                        new UUID(0, 0)), Map.of("amount", 1L), true)).isEqualTo(400);
                assertThat(targetRuns).hasValue(0);
                assertThat(post(client, port, header, Map.of("amount", 1L), true)).isEqualTo(200);
                assertThat(post(client, port, header, Map.of("amount", 1L), true)).isEqualTo(409);
                assertThat(targetRuns).hasValue(1);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
    }

    @Test
    void rejectsActiveAndCompletedHttpReplaysSeparatelyFromCapacity() {
        runner().withPropertyValues("shadow.role=TARGET", "shadow.target.replay-capacity=1", "shadow.workers=2")
                .withBean(TargetCalculation.class, () -> new TargetCalculation(targetRuns, finishedSlowCandidate,
                        firstCandidateEntered, releaseFirstCandidate))
                .withUserConfiguration(TargetBeans.class).run(target -> {
                    int port = target.getBean(RemoteTarget.class).port();
                    var repeated = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
                    var fresh = new RemoteWire.Header(CONTRACT, UUID.randomUUID());
                    var client = HttpClient.newHttpClient();
                    try (var caller = TestExecutor.fixed(1)) {
                        var first = caller.submit(() -> post(client, port, repeated, Map.of("amount", 51L), true));
                        try {
                            assertThat(firstCandidateEntered.await(2, TimeUnit.SECONDS)).isTrue();
                            assertThat(post(client, port, repeated, Map.of("amount", 51L), true)).isEqualTo(409);
                            assertThat(post(client, port, fresh, Map.of("amount", 1L), true)).isEqualTo(503);
                        } finally {
                            releaseFirstCandidate.countDown();
                        }
                        assertThat(first.get(2, TimeUnit.SECONDS)).isEqualTo(200);
                        assertThat(post(client, port, repeated, Map.of("amount", 51L), true)).isEqualTo(409);
                        assertThat(targetRuns).hasValue(1);
                        var registry = target.getBean(SimpleMeterRegistry.class);
                        var prefix = "shadow.remote.target.replay.";
                        assertThat(registry.get(prefix + "entries").gauge().value()).isEqualTo(1);
                        assertThat(registry.get(prefix + "capacity").gauge().value()).isEqualTo(1);
                        assertThat(registry.get(prefix + "peak").gauge().value()).isEqualTo(1);
                        assertThat(registry.get(prefix + "rejected").tag("reason", "duplicate")
                                .functionCounter().count()).isEqualTo(2);
                        assertThat(registry.get(prefix + "rejected").tag("reason", "capacity")
                                .functionCounter().count()).isEqualTo(1);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                });
    }

    @Test
    void rejectsInvalidReplayCapacitiesAtStartup() {
        for (String invalid : new String[]{"0", "-1", "262145", "invalid"}) {
            runner().withPropertyValues("shadow.role=TARGET", "shadow.target.replay-capacity=" + invalid)
                    .withBean(TargetCalculation.class, () -> new TargetCalculation(targetRuns, finishedSlowCandidate,
                            firstCandidateEntered, releaseFirstCandidate))
                    .withUserConfiguration(TargetBeans.class)
                    .run(target -> assertThat(target).hasFailed());
        }
    }

    @Test
    void gatesRemoteBeansAndDoesNotRunLocalCandidateInRemoteMode() {
        runner().withPropertyValues("shadow.enabled=false", "shadow.role=TARGET",
                "shadow.contract-location=invalid-location").run(context -> {
            assertThat(context).doesNotHaveBean(RemoteTarget.class).doesNotHaveBean(RemoteSource.class);
            assertThat(AopUtils.isAopProxy(context.getBean(Steps.class))).isFalse();
        });
        runner().withPropertyValues("shadow.mode=LOCAL", "shadow.role=TARGET").run(context ->
                assertThat(context).doesNotHaveBean(RemoteTarget.class).doesNotHaveBean(RemoteSource.class));
        runner().run(context -> assertThat(context).hasFailed());
        pair("2s", (source, target) -> {
            assertThat(source.getBeansOfType(RemoteTarget.class)).isEmpty();
            assertThat(target.getBeansOfType(RemoteSource.class)).isEmpty();
            assertThat(AopUtils.isAopProxy(source.getBean(Steps.class))).isTrue();
            assertThat(AopUtils.isAopProxy(target.getBean(Steps.class))).isTrue();
            int baseline = source.getBean(Shadow.class).compare("local", new Input(1), (value, trace) -> 1,
                    (value, trace) -> {
                        throw new AssertionError("Unexpected local candidate in REMOTE mode");
                    });
            assertThat(baseline).isOne();
            assertThat(reports).isEmpty();
        });
    }

    private static int post(HttpClient client, int port, RemoteWire.Header header, Map<String, Long> fields,
                            boolean authenticated) throws IOException, InterruptedException {
        byte[] body = RemoteWire.request(header, fields, 1024);
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + RemoteWire.PATH))
                .timeout(Duration.ofSeconds(2)).header("Content-Type", RemoteWire.CONTENT_TYPE);
        if (authenticated) {
            builder.header("Authorization", "Bearer " + TOKEN);
        }
        var request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class,
                        ShadowMetricsAutoConfiguration.class, RemoteAutoConfiguration.class))
                .withUserConfiguration(Beans.class)
                .withPropertyValues("shadow.enabled=true", "shadow.mode=REMOTE", "shadow.target.token=" + TOKEN,
                        "shadow.steps.repeat.mode=VALUE", "shadow.steps.optional.mode=VALUE",
                        "shadow.steps.candidate-only.mode=VALUE", "shadow.steps.off.mode=OFF");
    }

    private ApplicationContextRunner sourceRunner(int port, String timeout) {
        return runner().withPropertyValues("shadow.role=SOURCE", "shadow.timeout=" + timeout,
                        "shadow.target.url=http://127.0.0.1:" + port + RemoteWire.PATH)
                .withBean(ReportCollector.class, () -> reports::add)
                .withBean(SourceCalculation.class, () -> new SourceCalculation(baselineRuns));
    }

    private void pair(String timeout, BiConsumer<org.springframework.context.ApplicationContext,
            org.springframework.context.ApplicationContext> assertions, String... properties) {
        runner().withPropertyValues("shadow.role=TARGET")
                .withBean(TargetCalculation.class, () -> new TargetCalculation(targetRuns, finishedSlowCandidate,
                        firstCandidateEntered, releaseFirstCandidate))
                .withUserConfiguration(TargetBeans.class)
                .run(target -> {
                    int port = target.getBean(RemoteTarget.class).port();
                    sourceRunner(port, timeout).withPropertyValues(properties)
                            .run(source -> assertions.accept(source, target));
                });
    }

    private static RemoteSource.Calculation<Input, Integer, RuntimeException> calculation(
            org.springframework.context.ApplicationContext source) {
        return source.getBean(SourceCalculation.class).operation;
    }

    private Report takeReport() {
        try {
            Report report = reports.poll(5, TimeUnit.SECONDS);
            assertThat(report).isNotNull();
            return report;
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }

    private static Report.Check check(Report report, String step, String key) {
        return report.steps().stream().filter(check -> new Key(step, key).equals(check.key())).findFirst().orElseThrow();
    }

    record Input(int amount) {
    }

    static class SourceCalculation {
        private final AtomicInteger runs;
        private RemoteSource.Calculation<Input, Integer, RuntimeException> operation;

        SourceCalculation(AtomicInteger runs) {
            this.runs = runs;
        }

        @org.springframework.beans.factory.annotation.Autowired
        void register(RemoteSource source, Steps steps) {
            operation = source.register(CONTRACT, (Input input) -> Map.of("amount", (long) input.amount()),
                    (input, trace) -> {
                        runs.incrementAndGet();
                        if (input.amount() < 0) {
                            throw new IllegalArgumentException();
                        }
                        steps.time();
                        steps.off();
                        trace.step("repeat", "a", () -> 1);
                        trace.step("repeat", "b", () -> 2);
                        if (input.amount() == 42) {
                            trace.step("optional", "one", () -> 3);
                            trace.step("repeat", "old", () -> 4);
                        }
                        return steps.value(input.amount());
                    });
        }
    }

    record TargetCalculation(AtomicInteger runs, CountDownLatch finishedSlowCandidate,
                             CountDownLatch firstCandidateEntered, CountDownLatch releaseFirstCandidate) {
    }

    @Configuration(proxyBeanMethods = false)
    static class TargetBeans {
        @Bean
        RemoteTargetOperation<Input, Integer> targetOperation(TargetCalculation calculation, Steps steps) {
            return new RemoteTargetOperation<>(CONTRACT, fields -> new Input(Math.toIntExact(fields.get("amount"))),
                    (input, trace) -> {
                        calculation.runs().incrementAndGet();
                        steps.time();
                        steps.off();
                        trace.step("repeat", "b", () -> 2);
                        trace.step("repeat", "a", () -> 1);
                        switch (input.amount()) {
                            case 42 -> {
                                trace.step("repeat", "a", () -> 1);
                                trace.step("candidate-only", "one", () -> 3);
                                trace.step("repeat", "new", () -> 4);
                            }
                            case 51 -> {
                                calculation.firstCandidateEntered().countDown();
                                if (!calculation.releaseFirstCandidate().await(4, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("Synthetic test did not release the first request");
                                }
                            }
                            case 52 -> {
                                return steps.value(input.amount() + 1);
                            }
                            case 77 -> throw new IllegalStateException("synthetic candidate failure");
                            case 99 -> {
                                Thread.sleep(800);
                                calculation.finishedSlowCandidate().countDown();
                            }
                            default -> { }
                        }
                        return steps.value(input.amount());
                    });
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Beans {
        @Bean
        Steps steps() {
            return new Steps();
        }

        @Bean
        SimpleMeterRegistry meters() {
            return new SimpleMeterRegistry();
        }
    }

    static class Steps {
        @ShadowStep(name = "value", mode = Mode.VALUE)
        public int value(int amount) {
            return amount;
        }

        @ShadowStep(name = "time", mode = Mode.TIME)
        public Object time() {
            return new Object();
        }

        @ShadowStep(name = "off", mode = Mode.BOTH)
        public Object off() {
            return new Object();
        }
    }
}
