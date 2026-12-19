package local.shadow.boot;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.CandidateExecution;
import local.shadow.CandidateExecution.Mode;
import local.shadow.HtmlValidationReport;
import local.shadow.Report;
import local.shadow.Report.Status;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowSettings;
import local.shadow.Trace;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CandidateProtectionTest {
    private static final String OPERATION = "protection";
    private static final RemoteContract CONTRACT = new RemoteContract(OPERATION, 1, Set.of("case"), Set.of());
    private static final String TOKEN = UUID.randomUUID().toString().replace("-", "");
    private static final String PROTECTION = "shadow.candidate-protection.blocked=DATABASE,HTTP,MESSAGE";
    private static final int DATABASE = 1;
    private static final int PAYMENT = 2;
    private static final int MESSAGE = 3;
    private static final int NO_EFFECT = 4;
    private static final int AS_IS_FAILURE = 5;

    @TempDir Path output;
    private final LinkedBlockingQueue<Report> reports = new LinkedBlockingQueue<>();
    private final AtomicInteger baselineCalls = new AtomicInteger();
    private final AtomicInteger candidateCalls = new AtomicInteger();
    private final AtomicInteger decodes = new AtomicInteger();
    private final ConcurrentLinkedQueue<String> httpWrites = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> messages = new ConcurrentLinkedQueue<>();
    private final IllegalArgumentException baselineFailure = new IllegalArgumentException("AS-IS business exception");

    @Test
    void localBoundariesBlockBeforeDelegationAndKeepBaselineReturnAndFailure() throws Exception {
        withResources(resources -> runner().withPropertyValues(PROTECTION).run(context -> {
            Shadow shadow = context.getBean(Shadow.class);
            exercise(context, input -> shadow.compare(OPERATION, input, resources::baseline,
                    (id, trace) -> resources.candidate(id, Mode.LOCAL)));
            assertThat(decodes).hasValue(0);
        }));
    }

    @Test
    void remoteTargetBoundariesBlockBeforeDelegationAndKeepShadowTransport() throws Exception {
        withResources(resources -> runner().withPropertyValues(PROTECTION, "shadow.mode=REMOTE", "shadow.role=TARGET")
                .withBean(RemoteTargetOperation.class, () -> new RemoteTargetOperation<Integer, Integer>(
                        CONTRACT, values -> {
                            assertSame(Mode.REMOTE_TARGET, CandidateExecution.currentMode());
                            decodes.incrementAndGet();
                            return Math.toIntExact(values.get("case"));
                        }, (id, trace) -> resources.candidate(id, Mode.REMOTE_TARGET)))
                .run(target -> runner().withPropertyValues("shadow.mode=REMOTE", "shadow.role=SOURCE",
                                "shadow.target.url=http://127.0.0.1:" + target.getBean(RemoteTarget.class).port()
                                        + RemoteWire.PATH)
                        .run(source -> {
                            var calculation = source.getBean(RemoteSource.class).register(CONTRACT,
                                    (Integer id) -> Map.of("case", id.longValue()), resources::baseline);
                            exercise(source, calculation::compare);
                            assertThat(decodes).hasValue(4);
                            for (String boundary : Set.of("DATABASE", "HTTP", "MESSAGE")) {
                                assertThat(target.getBean(SimpleMeterRegistry.class)
                                        .get("shadow.remote.target.candidate.blocked").tag("boundary", boundary)
                                        .counter().count()).isEqualTo(1);
                            }
                            assertThat(source.getBean(SimpleMeterRegistry.class).get("shadow.remote.http.attempts")
                                    .tag("operation", OPERATION).functionCounter().count()).isEqualTo(4);
                        })));
    }

    @Test
    void emptyPolicyKeepsCandidateBehavior() throws Exception {
        withResources(resources -> runner().run(context -> {
            var shadow = context.getBean(Shadow.class);
            assertThat(shadow.compare(OPERATION, MESSAGE, resources::baseline,
                    (id, trace) -> resources.candidate(id, Mode.LOCAL))).isEqualTo(MESSAGE);
            assertThat(nextReport().status()).isEqualTo(Status.COMPARED);
            assertThat(messages).containsExactly("as-is", "to-be");
        }));
    }

    @Test
    void sourceTimeoutLeavesRemoteTargetProtectedUntilItReturns() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        withResources(resources -> runner().withPropertyValues(PROTECTION, "shadow.mode=REMOTE", "shadow.role=TARGET")
                .withBean(RemoteTargetOperation.class, () -> new RemoteTargetOperation<Integer, Integer>(
                        CONTRACT, values -> Math.toIntExact(values.get("case")), (id, trace) -> {
                            if (id == MESSAGE) {
                                entered.countDown();
                                assertThat(resume.await(8, TimeUnit.SECONDS)).isTrue();
                            }
                            return resources.candidate(id, Mode.REMOTE_TARGET);
                        }))
                .run(target -> runner().withPropertyValues("shadow.mode=REMOTE", "shadow.role=SOURCE",
                                "shadow.timeout=1500ms",
                                "shadow.target.url=http://127.0.0.1:" + target.getBean(RemoteTarget.class).port()
                                        + RemoteWire.PATH)
                        .run(source -> {
                            var calculation = source.getBean(RemoteSource.class).register(CONTRACT,
                                    (Integer id) -> Map.of("case", id.longValue()), resources::baseline);
                            try {
                                assertThat(calculation.compare(MESSAGE)).isEqualTo(MESSAGE);
                                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                                assertThat(nextReport().status()).isEqualTo(Status.TIMED_OUT);
                            } finally {
                                resume.countDown();
                            }
                            assertThat(calculation.compare(NO_EFFECT)).isEqualTo(NO_EFFECT);
                            assertThat(nextReport().status()).isEqualTo(Status.COMPARED);
                            assertThat(target.getBean(SimpleMeterRegistry.class)
                                    .get("shadow.remote.target.candidate.blocked").tag("boundary", "MESSAGE")
                                    .counter().count()).isEqualTo(1);
                            assertThat(messages).containsExactly("as-is");
                        })));
    }

    @Test
    void invalidPolicyFailsSpringStartup() {
        runner().withPropertyValues("shadow.candidate-protection.blocked=HTPT")
                .run(context -> assertThat(context).hasFailed());
        runner().withPropertyValues("shadow.candidate-protection.blokced=HTTP")
                .run(context -> assertThat(context).hasFailed());
        runner().withPropertyValues(PROTECTION)
                .withBean(Shadow.class, () -> new Shadow(
                        new ShadowSettings(true, 1, java.time.Duration.ofSeconds(1), 1, 4, 16,
                                new local.shadow.Policy(local.shadow.Mode.VALUE, java.time.Duration.ZERO, 0), Map.of()),
                        local.shadow.ValueComparator.DEEP_EQUALS, reports::add))
                .run(context -> assertThat(context).hasFailed());
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(
                        ShadowAutoConfiguration.class, ShadowMetricsAutoConfiguration.class, RemoteAutoConfiguration.class))
                .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(ReportCollector.class, () -> reports::add)
                .withPropertyValues("shadow.enabled=true", "shadow.workers=1", "shadow.timeout=5s",
                        "shadow.target.token=" + TOKEN, "shadow.html-report.enabled=true");
    }

    private void exercise(ApplicationContext source, Calculation calculation) throws Exception {
        long caller = Thread.currentThread().getId();
        for (int input = DATABASE; input <= NO_EFFECT; input++) {
            assertThat(calculation.compare(input)).isEqualTo(input);
            assertThat(Thread.currentThread().getId()).isEqualTo(caller);
            assertThat(CandidateExecution.currentMode()).isNull();
            Report report = nextReport();
            if (input == NO_EFFECT) {
                assertThat(report.status()).isEqualTo(Status.COMPARED);
                assertThat(report.finalCheck().value()).isEqualTo(Report.Verdict.MATCH);
            } else {
                assertThat(report.status()).isEqualTo(Status.CANDIDATE_SIDE_EFFECT_BLOCKED);
                assertThat(report.finalCheck()).isNull();
            }
        }
        assertSame(baselineFailure, assertThrows(IllegalArgumentException.class, () -> calculation.compare(AS_IS_FAILURE)));
        assertThat(baselineCalls).hasValue(5);
        assertThat(candidateCalls).hasValue(4);
        var shadow = source.getBean(Shadow.class);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (shadow.outstandingReportCount() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(shadow.outstandingReportCount()).isZero();
        assertThat(reports).isEmpty();
        var observation = source.getBean(HtmlReportObserver.class);
        Path report = output.resolve("protection.html");
        assertThat(observation.write(report, shadow)).isEqualTo(HtmlValidationReport.Decision.HOLD);
        assertThat(Files.readString(report)).contains("<dt>CANDIDATE_SIDE_EFFECT_BLOCKED</dt><dd>3</dd>");
        assertThat(observation.prometheusSnapshot()).contains("outcomes{status=\"CANDIDATE_SIDE_EFFECT_BLOCKED\"} 3",
                "axis_count{scope=\"final\",axis=\"value\",kind=\"comparable\"} 1");
        assertThat(source.getBean(SimpleMeterRegistry.class).get("shadow.outcomes")
                .tag("status", "CANDIDATE_SIDE_EFFECT_BLOCKED").functionCounter().count()).isEqualTo(3);
    }

    private Report nextReport() throws InterruptedException {
        Report report = reports.poll(5, TimeUnit.SECONDS);
        assertThat(report).isNotNull();
        return report;
    }

    private void withResources(ResourceCheck assertions) throws Exception {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:file:" + output.resolve("synthetic-db"));
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE writes (actor VARCHAR(10))");
        }
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/charge", exchange -> {
            try (exchange) {
                httpWrites.add(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try {
            var http = new RestTemplate();
            http.setInterceptors(List.of(new CandidateHttpInterceptor()));
            var resources = new Resources(new CandidateDataSource(database), http,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/charge",
                    new CandidateMessagePublisher<>(messages::add));
            assertions.run(resources);
            if (candidateCalls.get() == 4) {
                try (var connection = database.getConnection(); var statement = connection.createStatement();
                     var rows = statement.executeQuery("SELECT actor FROM writes")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("as-is");
                    assertThat(rows.next()).isFalse();
                }
                assertThat(httpWrites).containsExactly("as-is");
                assertThat(messages).containsExactly("as-is");
            }
        } finally {
            server.stop(0);
        }
    }

    private final class Resources {
        private final DataSource database;
        private final RestTemplate http;
        private final String url;
        private final CandidateMessagePublisher<String> publisher;

        Resources(DataSource database, RestTemplate http, String url, CandidateMessagePublisher<String> publisher) {
            this.database = database;
            this.http = http;
            this.url = url;
            this.publisher = publisher;
        }

        Integer baseline(int input, Trace trace) throws Exception {
            baselineCalls.incrementAndGet();
            assertThat(CandidateExecution.currentMode()).isNull();
            if (input == AS_IS_FAILURE) {
                throw baselineFailure;
            }
            write(input, "as-is");
            return input;
        }

        Integer candidate(int input, Mode mode) throws Exception {
            candidateCalls.incrementAndGet();
            assertSame(mode, CandidateExecution.currentMode());
            try {
                write(input, "to-be");
            } catch (CandidateExecution.Blocked ignored) {
                // A business fallback must still produce a failed comparison.
            }
            return input;
        }

        void write(int input, String actor) throws Exception {
            switch (input) {
                case DATABASE -> {
                    try (var connection = database.getConnection();
                         var statement = connection.prepareStatement("INSERT INTO writes (actor) VALUES (?)")) {
                        statement.setString(1, actor);
                        statement.executeUpdate();
                    }
                }
                case PAYMENT -> http.postForEntity(url, actor, Void.class);
                case MESSAGE -> publisher.accept(actor);
                default -> { }
            }
        }
    }

    @FunctionalInterface
    private interface Calculation {
        int compare(int input) throws Exception;
    }

    @FunctionalInterface
    private interface ResourceCheck {
        void run(Resources resources) throws Exception;
    }
}
