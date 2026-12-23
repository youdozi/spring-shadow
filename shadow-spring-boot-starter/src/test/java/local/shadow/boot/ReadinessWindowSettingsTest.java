package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import local.shadow.ComparisonWindows;
import local.shadow.boot.annotation.Shadow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.json.BasicJsonParser;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ReadinessWindowSettingsTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, ReadinessWindowAutoConfiguration.class))
            .withPropertyValues("shadow.readiness-windows.enabled=true", "shadow.readiness-windows.deployment=quote-v2",
                    "shadow.readiness-windows.instance=shop-a", "shadow.readiness-windows.expected-instances=shop-a",
                    "shadow.readiness-windows.operations=quote");

    @TempDir
    Path directory;

    public static class Pricing {
        @Shadow(target = "candidate")
        public long quote(long amount) {
            return amount;
        }

        public long candidate(long amount) {
            return amount;
        }
    }

    @Test
    void theDefaultAnnotationOperationIsRecordedAndReadBack() {
        String operation = Pricing.class.getName() + "#quote";
        assertThat(operation).contains("$").contains("#");
        runner.withBean(Pricing.class).withPropertyValues("shadow.readiness-windows.operations=" + operation,
                "shadow.readiness-windows.window=1s", "shadow.readiness-windows.settlement=0s",
                "shadow.readiness-windows.refresh=100ms", "shadow.readiness-windows.history-windows=60",
                "shadow.readiness-windows.backend=FILE", "shadow.readiness-windows.history-directory=" + directory)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var pricing = context.getBean(Pricing.class);
                    org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                        assertThat(pricing.quote(7)).isEqualTo(7);
                        assertThat(recorded(operation)).isPositive();
                    });
                    var report = new BasicJsonParser().parseMap(context.getBean(ReadinessWindows.class).latestJson());
                    assertThat(((Map<?, ?>) report.get("distributed_readiness")).get("operations").toString())
                            .contains(operation);
                });
    }

    private long recorded(String operation) throws Exception {
        long total = 0;
        try (var files = Files.walk(directory)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".window")).toList()) {
                var evidence = ReadinessWindowCodec.decode(Files.readString(file)).operations().get(operation);
                total += evidence.counts().getOrDefault(ComparisonWindows.Count.OPPORTUNITIES, 0L);
            }
        }
        return total;
    }

    @ParameterizedTest
    @ValueSource(strings = {"quote", "a.b-c:d_e", "com.shop.Pricing$Inner#quote", "가격.계산#견적", "_internal", "$proxy"})
    void operationIdsThatJavaNamesProduceAreAccepted(String operation) {
        assertThat(ComparisonWindows.validOperation(operation)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "_other", "#quote", "a b", "a/b", "a|b", "a,b"})
    void otherOperationIdsAreRejected(String operation) {
        assertThat(ComparisonWindows.validOperation(operation)).isFalse();
        assertThat(ComparisonWindows.validOperation("a".repeat(256))).isTrue();
        assertThat(ComparisonWindows.validOperation("a".repeat(257))).isFalse();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "deployment=quote#2 | deployment='quote#2'",
            "instance=shop/a | instance='shop/a'",
            "expected-instances=shop-b | expected-instances='[shop-b]'",
            "expected-instances=shop-a,shop-b | or backend=REDIS",
            "operations=quote,a b | operations='a b'",
            "operations=_other | operations='_other'",
            "window=2h | window='PT2H'",
            "settlement=2m | settlement='PT2M'",
            "refresh=50ms | refresh='PT0.05S'",
            "history-windows=1 | history-windows='1'",
            "backend=FILE | history-directory=(not set)",
            "minimum-valid-comparisons=0 | minimum-valid-comparisons='0'",
            "minimum-coverage-percent=0 | minimum-coverage-percent='0.0'",
            "minimum-match-percent=101 | minimum-match-percent='101.0'",
            "maximum-error-percent=-1 | maximum-error-percent='-1.0'",
            "maximum-p95-increase-percent=-101 | maximum-p95-increase-percent='-101.0'"})
    void errorsNameTheKeyAndTheValue(String setting, String expected) {
        runner.withPropertyValues("shadow.readiness-windows." + setting).run(context ->
                assertThat(context).getFailure().rootCause().hasMessageStartingWith("Invalid shadow.readiness-windows.")
                        .hasMessageContaining(expected));
    }
}
