package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.Trace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The JDK reads its setting once per JVM, so every case runs in a JVM of its own. */
class RemoteResponseDelayTest {
    private static final String NO_DELAY = "sun.net.httpserver.nodelay";
    private static final String TOKEN = "synthetic-token-".repeat(2);
    private static final boolean AFFECTED = Runtime.version().feature() < 23;
    private static final RemoteContract CONTRACT = new RemoteContract("sum", 1, Set.of("steps"), Set.of("step"));

    @Test
    void targetSendsResponsesOfAnySizeWithoutDelay() throws Exception {
        assertPrompt(run("pair"));
    }

    @Test
    void targetSendsHttpsResponsesWithoutDelay(@TempDir Path directory) throws Exception {
        var store = directory.resolve("target.p12").toString();
        var keytool = new ProcessBuilder(java("keytool"), "-genkeypair", "-alias", "target", "-keyalg", "EC",
                "-dname", "CN=target", "-ext", "san=ip:127.0.0.1", "-storetype", "PKCS12", "-storepass", TOKEN,
                "-keystore", store).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(keytool.waitFor()).isZero();
        assertPrompt(run("tls", "-Djavax.net.ssl.keyStore=" + store, "-Djavax.net.ssl.keyStorePassword=" + TOKEN,
                "-Djavax.net.ssl.trustStore=" + store, "-Djavax.net.ssl.trustStorePassword=" + TOKEN));
    }

    private static void assertPrompt(List<String> output) {
        assertThat(property(output)).isEqualTo(AFFECTED ? "true" : "null");
        assertThat(logged(output)).hasSize(AFFECTED ? 1 : 0);
        // Without the setting most responses take 40 ms on Linux. A slow machine delays only a few.
        assertThat(slow(output)).isLessThan(25);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void keepsTheValueOfTheUser(String value) throws Exception {
        var output = run("pair", "-D" + NO_DELAY + "=" + value);
        assertThat(property(output)).isEqualTo(value);
        assertThat(logged(output)).isEmpty();
    }

    @Test
    void stillComparesWhenAnotherServerStartedFirst() throws Exception {
        var output = run("other-first");
        assertThat(property(output)).isEqualTo(AFFECTED ? "true" : "null");
        assertThat(logged(output)).hasSize(AFFECTED ? 1 : 0)
                .allMatch(line -> line.contains("no effect if other code created an HttpServer first"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "local", "disabled"})
    void leavesApplicationsWithoutATargetAlone(String application) throws Exception {
        var output = run(application);
        assertThat(property(output)).isEqualTo("null");
        assertThat(logged(output)).isEmpty();
    }

    private static String property(List<String> output) {
        return output.stream().filter(line -> line.startsWith("PROPERTY ")).findFirst().orElseThrow().substring(9);
    }

    private static int slow(List<String> output) {
        return Integer.parseInt(output.stream().filter(line -> line.startsWith("SLOW ")).findFirst().orElseThrow()
                .substring(5));
    }

    private static List<String> logged(List<String> output) {
        return output.stream().filter(line -> line.contains("Shadow REMOTE TARGET set " + NO_DELAY)).toList();
    }

    private static String java(String tool) {
        return Path.of(System.getProperty("java.home"), "bin", tool).toString();
    }

    private static List<String> run(String application, String... options) throws Exception {
        var command = new ArrayList<>(List.of(java("java")));
        command.addAll(List.of(options));
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), RemoteResponseDelayTest.class.getName(),
                application));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (var reader = process.inputReader()) {
            var output = reader.lines().toList();
            assertThat(process.waitFor()).as(String.join("\n", output)).isZero();
            return output;
        } finally {
            process.destroyForcibly();
        }
    }

    public static void main(String[] arguments) throws Exception {
        String application = arguments[0];
        var remote = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, RemoteAutoConfiguration.class))
                .withPropertyValues("shadow.enabled=true", "shadow.mode=REMOTE", "shadow.target.token=" + TOKEN,
                        "shadow.timeout=5s", "shadow.max-payload-bytes=1048576");
        switch (application) {
            case "source" -> compare(remote, "http", 1, false);
            case "local" -> remote.withPropertyValues("shadow.mode=LOCAL", "shadow.role=TARGET")
                    .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(RemoteTarget.class));
            case "disabled" -> remote.withPropertyValues("shadow.enabled=false", "shadow.role=TARGET")
                    .withUserConfiguration(Target.class)
                    .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(RemoteTarget.class));
            default -> {
                if (application.equals("other-first")) {
                    HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0).stop(0);
                }
                boolean tls = application.equals("tls");
                remote.withPropertyValues("shadow.role=TARGET", "shadow.target.tls=" + tls)
                        .withUserConfiguration(Target.class)
                        .run(target -> compare(remote, tls ? "https" : "http",
                                target.getBean(RemoteTarget.class).port(), true));
            }
        }
        System.out.println("PROPERTY " + System.getProperty(NO_DELAY));
        System.exit(0);
    }

    private static void compare(ApplicationContextRunner remote, String scheme, int port, boolean reachable) {
        var reports = new LinkedBlockingQueue<Report>();
        remote.withPropertyValues("shadow.role=SOURCE",
                        "shadow.target.url=" + scheme + "://127.0.0.1:" + port + RemoteWire.PATH)
                .withBean(ReportCollector.class, () -> reports::add)
                .run(context -> {
                    var sum = context.getBean(RemoteSource.class).<Long, Long, RuntimeException>register(CONTRACT,
                            steps -> Map.of("steps", steps), RemoteResponseDelayTest::sum);
                    if (!reachable) {
                        compare(sum, reports, 1, Report.Status.REMOTE_TRANSPORT_FAILED);
                        return;
                    }
                    // Every step adds to the response, from far below one segment to hundreds of kilobytes.
                    for (long steps : new long[] {0, 1, 20, 100, 200, 5_000}) {
                        compare(sum, reports, steps, Report.Status.COMPARED);
                    }
                    compare(sum, reports, 13, Report.Status.CANDIDATE_FAILED);
                    int slow = 0;
                    for (int index = 0; index < 100; index++) {
                        if (compare(sum, reports, 1, Report.Status.COMPARED).httpNanos() > 30_000_000L) {
                            slow++;
                        }
                    }
                    System.out.println("SLOW " + slow);
                });
    }

    private static Report compare(RemoteSource.Calculation<Long, Long, RuntimeException> sum,
                                  LinkedBlockingQueue<Report> reports, long steps, Report.Status expected)
            throws InterruptedException {
        assertThat(sum.compare(steps)).isEqualTo(steps);
        var report = reports.poll(10, TimeUnit.SECONDS);
        assertThat(report).isNotNull();
        assertThat(report.status()).as("steps " + steps).isEqualTo(expected);
        return report;
    }

    private static long sum(long steps, Trace trace) {
        for (long step = 0; step < steps; step++) {
            trace.step("step", Long.toString(step), () -> 1L);
        }
        return steps;
    }

    @Configuration(proxyBeanMethods = false)
    static class Target {
        @Bean
        RemoteTargetOperation<Long, Long> target() {
            return new RemoteTargetOperation<>(CONTRACT, fields -> fields.get("steps"), (steps, trace) -> {
                if (steps == 13) {
                    throw new IllegalStateException("synthetic");
                }
                return sum(steps, trace);
            });
        }
    }
}
