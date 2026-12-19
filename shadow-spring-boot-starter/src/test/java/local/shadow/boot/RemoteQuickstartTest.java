package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.util.Throwables.getStackTrace;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class RemoteQuickstartTest {
    private final String token = UUID.randomUUID().toString().replace("-", "");
    private final ApplicationContextRunner remote = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, RemoteAutoConfiguration.class,
                    ShadowMetricsAutoConfiguration.class))
            .withPropertyValues("shadow.enabled=true", "shadow.mode=REMOTE");

    @Test
    void sharesTheContractAndAcceptsEitherSourceEndpoint(@TempDir Path directory) throws Exception {
        var reports = new LinkedBlockingQueue<Report>();
        var configured = withContract(directory);
        configured.withPropertyValues("shadow.role=TARGET", "shadow.target.token=" + token)
                .withUserConfiguration(TargetOperation.class)
                .run(target -> {
                    assertThat(target).hasSingleBean(RemoteContract.class);
                    int port = target.getBean(RemoteTarget.class).port();
                    var source = configured.withPropertyValues("shadow.role=SOURCE", "shadow.target.token=" + token,
                                    "shadow.timeout=2s")
                            .withBean(ReportCollector.class, () -> reports::add)
                            .withUserConfiguration(SourceOperation.class);
                    source.withPropertyValues("shadow.target.port=" + port).run(context -> compare(context, reports));
                    source.withPropertyValues("shadow.target.port=1",
                                    "shadow.target.url=http://127.0.0.1:" + port + RemoteWire.PATH)
                            .run(context -> compare(context, reports));
                });
    }

    @Test
    void usesExplicitContractBeanAndChecksItAgainstYaml(@TempDir Path directory) throws Exception {
        var configured = withContract(directory).withPropertyValues("shadow.role=TARGET", "shadow.target.token=" + token)
                .withUserConfiguration(TargetOperation.class);
        var valid = new RemoteContract("price", 1, Set.of("amount"), Set.of(), (key, value) -> (long) (Integer) value);
        configured.withBean(RemoteContract.class, () -> valid).run(context -> {
            assertThat(context).hasSingleBean(RemoteContract.class);
            assertThat(context.getBean(RemoteContract.class)).isSameAs(valid);
        });
        var conflicting = new RemoteContract("price", 2, Set.of("amount"), Set.of());
        configured.withBean(RemoteContract.class, () -> conflicting).run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("operation registration differs from local contract"));
    }

    @Test
    void requiresExactlyOneMatchingCredentialOnRequestsAndConnectionChecks(@TempDir Path directory) throws Exception {
        var reports = new LinkedBlockingQueue<Report>();
        var configured = withContract(directory).withPropertyValues("shadow.remote-connection-preparation=true",
                "shadow.remote-preparation-timeout=3s");
        configured.withPropertyValues("shadow.role=TARGET", "shadow.target.api-key=" + token)
                .withUserConfiguration(TargetOperation.class)
                .run(target -> {
                    int port = target.getBean(RemoteTarget.class).port();
                    var source = configured.withPropertyValues("shadow.role=SOURCE", "shadow.target.port=" + port,
                                    "shadow.timeout=3s", "shadow.html-report.enabled=true")
                            .withBean(ReportCollector.class, () -> reports::add)
                            .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                            .withUserConfiguration(SourceOperation.class);
                    source.withPropertyValues("shadow.target.api-key=" + token).run(context -> {
                        compare(context, reports);
                        await().untilAsserted(() -> assertThat(context.getBean(RemoteSource.class).connectionPreparation().status())
                                .isEqualTo(HttpConnectionPreparation.Status.SUCCEEDED));
                        assertAuthenticationOutcomes(context, directory.resolve("authenticated.html"), 0);
                    });
                    source.withPropertyValues("shadow.target.token=" + token).run(context -> {
                        assertThat(context.getBean(Calculation.class).operation().compare(100)).isEqualTo(90);
                        assertThat(reports.poll(5, TimeUnit.SECONDS)).isNotNull()
                                .extracting(Report::status).isEqualTo(Report.Status.REMOTE_AUTHENTICATION_FAILED);
                        await().untilAsserted(() -> assertThat(context.getBean(RemoteSource.class).connectionPreparation().status())
                                .isEqualTo(HttpConnectionPreparation.Status.AUTHENTICATION_FAILED));
                        assertAuthenticationOutcomes(context, directory.resolve("rejected.html"), 1);
                    });
                    var client = HttpClient.newHttpClient();
                    for (String path : new String[] { RemoteWire.PATH, HttpConnectionPreparation.PATH }) {
                        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                                .method(path.equals(RemoteWire.PATH) ? "POST" : "HEAD", HttpRequest.BodyPublishers.noBody());
                        assertThat(client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
                        request.header(RemoteCredential.API_KEY, "x".repeat(32));
                        assertThat(client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
                        request.setHeader(RemoteCredential.API_KEY, token).header(RemoteCredential.API_KEY, token);
                        var rejected = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
                        assertThat(rejected.statusCode()).isEqualTo(403);
                        assertThat(rejected.body()).isEmpty();
                        request.setHeader(RemoteCredential.API_KEY, token).header("Authorization", "Bearer " + token);
                        assertThat(client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
                    }
                });
    }

    private static void assertAuthenticationOutcomes(ApplicationContext context, Path report, int failures) throws Exception {
        var shadow = context.getBean(Shadow.class);
        await().untilAsserted(() -> assertThat(shadow.outstandingReportCount()).isZero());
        var observation = context.getBean(HtmlReportObserver.class);
        observation.write(report, shadow);
        assertThat(Files.readString(report)).contains("<dt>REMOTE_AUTHENTICATION_FAILED</dt><dd>" + failures + "</dd>");
        assertThat(observation.prometheusSnapshot()).contains("outcomes{status=\"REMOTE_AUTHENTICATION_FAILED\"} " + failures);
        assertThat(context.getBean(SimpleMeterRegistry.class).get("shadow.outcomes")
                .tag("status", "REMOTE_AUTHENTICATION_FAILED").functionCounter().count()).isEqualTo(failures);
    }

    @Test
    void disabledAndLocalModesDoNotReadRemoteContractOrRequireCredentials() {
        remote.withPropertyValues("shadow.enabled=false", "shadow.role=SOURCE",
                        "shadow.contract-location=file:missing-quickstart.yml")
                .run(context -> assertThat(context).hasNotFailed()
                        .doesNotHaveBean(RemoteSource.class).doesNotHaveBean(RemoteContract.class));
        remote.withPropertyValues("shadow.mode=LOCAL", "shadow.role=TARGET")
                .run(context -> assertThat(context).hasNotFailed()
                        .doesNotHaveBean(RemoteTarget.class).doesNotHaveBean(RemoteContract.class));
    }

    @Test
    void reportsMissingRoleEndpointAndCredentials() {
        remote.run(context -> assertThat(context.getStartupFailure()).hasStackTraceContaining("Configure shadow.role"));
        remote.withPropertyValues("shadow.role=SOURCE", "shadow.target.token=" + token).run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining(
                        "REMOTE SOURCE requires shadow.target.port or shadow.target.url"));
        remote.withPropertyValues("shadow.role=SOURCE", "shadow.target.port=18732").run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("shadow.target.token or shadow.target.api-key"));
        remote.withPropertyValues("shadow.role=TARGET").run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("REMOTE TARGET requires a dedicated credential"));
        remote.withPropertyValues("shadow.role=TARGET", "shadow.target.token=" + token).run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("requires at least one RemoteTargetOperation bean"));
    }

    @Test
    void rejectsDuplicateTargetOperations(@TempDir Path directory) throws Exception {
        withContract(directory).withPropertyValues("shadow.role=TARGET", "shadow.target.token=" + token)
                .withUserConfiguration(TargetOperation.class)
                .withBean("duplicate", RemoteTargetOperation.class, () ->
                        new RemoteTargetOperation<>(new RemoteContract("price", 1, Set.of("amount"), Set.of()),
                                fields -> fields.get("amount"), (amount, trace) -> amount))
                .run(context -> assertThat(context.getStartupFailure()).hasStackTraceContaining(
                        "Duplicate REMOTE TARGET operation ID"));
    }

    @Test
    void rejectsInvalidExplicitEndpointAndRedactsInvalidValues() {
        String privateValue = "private-endpoint-marker";
        remote.withPropertyValues("shadow.role=SOURCE", "shadow.target.port=18732", "shadow.target.token=" + token,
                        "shadow.target.url=http://[" + privateValue)
                .run(context -> assertThat(getStackTrace(context.getStartupFailure()))
                        .contains("shadow.target.url").doesNotContain(privateValue));
        remote.withPropertyValues("shadow.role=SOURCE", "shadow.target.port=18732",
                        "shadow.target.token=" + privateValue)
                .run(context -> assertThat(getStackTrace(context.getStartupFailure()))
                        .contains("shadow.target.token").doesNotContain(privateValue));
        remote.withPropertyValues("shadow.role=SOURCE", "shadow.target.token=" + token,
                        "shadow.target.url=http://target:18732" + RemoteWire.PATH)
                .run(context -> assertThat(context.getStartupFailure()).hasStackTraceContaining("loopback HTTP or HTTPS"));
        remote.withPropertyValues("shadow.role=SOURCE", "shadow.target.port=18732",
                        "shadow.target.token=" + token, "shadow.target.api-key=" + token)
                .run(context -> assertThat(getStackTrace(context.getStartupFailure()))
                        .contains("Configure exactly one").doesNotContain(token));
        remote.withPropertyValues("shadow.role=SOURCE", "shadow.target.port=18732",
                        "shadow.target.token=" + token, "shadow.remote-preparation-timeout=11s")
                .run(context -> assertThat(context.getStartupFailure()).hasStackTraceContaining("shadow.remote-preparation-timeout"));
    }

    private ApplicationContextRunner withContract(Path directory) throws Exception {
        Path contract = Files.writeString(directory.resolve("price.yml"), """
                operation: price
                version: 1
                schemaVersion: 1
                absoluteToleranceNanos: 1000000
                relativeTolerance: 0.20
                inputs:
                  - {id: amount, type: INT64, unit: KRW}
                final: {mode: VALUE, type: INT64, unit: KRW}
                steps: []
                """);
        return remote.withPropertyValues("shadow.contract-location=" + contract.toUri());
    }

    private static void compare(ApplicationContext context, LinkedBlockingQueue<Report> reports)
            throws InterruptedException {
        assertThat(context.getBean(Calculation.class).operation().compare(100)).isEqualTo(90);
        Report report = reports.poll(5, TimeUnit.SECONDS);
        assertThat(report).isNotNull();
        assertThat(report.status()).isEqualTo(Report.Status.COMPARED);
        assertThat(report.finalCheck().value()).isEqualTo(Report.Verdict.MISMATCH);
    }

    record Calculation(RemoteSource.Calculation<Integer, Integer, RuntimeException> operation) {
    }

    @Configuration(proxyBeanMethods = false)
    static class SourceOperation {
        @Bean
        Calculation sourceOperation(RemoteSource source, RemoteContract contract) {
            return new Calculation(source.register(contract, amount -> Map.of("amount", (long) amount),
                    (amount, trace) -> amount - 10));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TargetOperation {
        @Bean
        RemoteTargetOperation<Integer, Integer> candidate(RemoteContract contract) {
            return new RemoteTargetOperation<>(contract, fields -> Math.toIntExact(fields.get("amount")),
                    (amount, trace) -> amount - 11);
        }
    }
}
