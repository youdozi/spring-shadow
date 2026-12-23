package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import local.shadow.ComparisonWindows.Count;
import local.shadow.ComparisonWindows.Evidence;
import local.shadow.ComparisonWindows.Window;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Pins bytes, paths and keys written by 0.9.1. A failure here loses or misreads stored history after an upgrade. */
class StorageContractTest {
    private static final String BYTES_0_9_1 = "AQAAAYvP5gRAAQIABl9vdGhlcgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB8AAAAAAAAA"
            + "IAAAAAAAAAAhAAAAAAAAACIAAAAAAAAAKQAAAAAAAAAqAAAAAAAAACsAAAAAAAAALAAFcXVvdGUAAAAAAAAAZQAAAAAAAABmAAAA"
            + "AAAAAGcAAAAAAAAAaAAAAAAAAABpAAAAAAAAAGoAAAAAAAAAawAAAAAAAABsAAAAAAAAAG0AAAAAAAAAbgAAAAAAAABvAAAAAAAA"
            + "AHAAAAAAAAAAcQAAAAAAAAByAAIAFAAAAAAAAAABC7gAAAAAAAAABwABABYAAAAAAAAABQAAAAAAAAALAAAAAAAAAAwAAAAAAAAA"
            + "DQAAAAAAAAAOAAAAAAAAABUAAAAAAAAAFgAAAAAAAAAXAAAAAAAAABg=";
    private static final String COHORT_0_9_1 = "9842a22ed63bb69d0bc642c9047a77ebe19ba890bad02f54ff1814cc59f39bbe";
    private static final String CUSTOM_COHORT_0_9_1 = "1df422b5f4b3aaeec1db2f6956c07a50f7b75b196feae2890c242d756415b63c";

    @TempDir
    Path directory;

    /** Counts are listed by their 0.9.1 storage position and each has a distinct value. */
    private static Window window() {
        var counts = new HashMap<Count, Long>();
        long value = 101;
        for (String name : List.of("OPPORTUNITIES", "FIXED_SKIP", "ADAPTIVE_RATE_SKIP", "ADAPTIVE_QUEUE_SKIP",
                "CAPACITY_SKIP", "INVALID_RATE", "BASELINE_ERROR", "SKIPPED_BASELINE_ERROR", "FAILED", "BLOCKED",
                "UNUSABLE", "MATCH", "MISMATCH", "COLLECTOR_ERROR")) {
            counts.put(Count.valueOf(name), value++);
        }
        var quote = new Evidence(counts, Map.of(20, 1L, 3_000, 7L), Map.of(22, 5L), slices(11), slices(21));
        var other = new Evidence(Map.of(), Map.of(), Map.of(), slices(31), slices(41));
        return new Window(1_700_000_040_000L, true, Map.of("quote", quote, "_other", other));
    }

    private static List<Long> slices(long first) {
        return LongStream.range(first, first + 4).boxed().toList();
    }

    @Test
    void windowBytesMatchBothWays() throws Exception {
        assertThat(ReadinessWindowCodec.encode(window())).isEqualTo(BYTES_0_9_1);
        assertThat(ReadinessWindowCodec.decode(BYTES_0_9_1)).isEqualTo(window());
    }

    @Test
    void everyCountIsStored() throws Exception {
        var counts = new HashMap<Count, Long>();
        for (Count count : Count.values()) {
            counts.put(count, counts.size() + 1L);
        }
        var window = new Window(1_700_000_040_000L, true, Map.of("quote",
                new Evidence(counts, Map.of(), Map.of(), slices(1), slices(1))));
        assertThat(ReadinessWindowCodec.decode(ReadinessWindowCodec.encode(window))).isEqualTo(window);
    }

    @Test
    void cohortsMatchForDefaultAndCustomSettings() {
        assertThat(cohort()).isEqualTo(COHORT_0_9_1);
        assertThat(cohort("window=90s", "settlement=7s", "expected-instances=shop-b,shop-a", "operations=quote,order",
                "minimum-valid-comparisons=7", "minimum-coverage-percent=12.5", "minimum-match-percent=99.9",
                "maximum-error-percent=0.25", "maximum-p95-increase-percent=-3")).isEqualTo(CUSTOM_COHORT_0_9_1);
    }

    private static String cohort(String... overrides) {
        var cohorts = new ArrayList<String>();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class, ReadinessWindowAutoConfiguration.class))
                .withClassLoader(new FilteredClassLoader("org.springframework.data.redis"))
                .withBean(ReadinessWindowStore.RedisFactory.class, () -> (cohort, instance, retention, heartbeat) -> {
                    cohorts.add(cohort);
                    return new ReadinessWindowStore.Memory();
                })
                .withPropertyValues("shadow.readiness-windows.enabled=true", "shadow.readiness-windows.backend=REDIS",
                        "shadow.readiness-windows.deployment=quote-v2", "shadow.readiness-windows.instance=shop-a",
                        "shadow.readiness-windows.expected-instances=shop-a", "shadow.readiness-windows.operations=quote")
                .withPropertyValues(Arrays.stream(overrides).map(item -> "shadow.readiness-windows." + item)
                        .toArray(String[]::new))
                .run(context -> assertThat(context).hasNotFailed());
        assertThat(cohorts).hasSize(1);
        return cohorts.get(0);
    }

    @Test
    void readsHistoryFilesWrittenEarlierAndWritesTheSamePath() throws Exception {
        long start = window().start();
        Path earlier = directory.resolve("cohort/shop-a/" + start + ".window");
        Files.createDirectories(earlier.getParent());
        Files.writeString(earlier, BYTES_0_9_1);
        var store = new ReadinessWindowStore.FileHistory(directory, "cohort", "shop-a");
        assertThat(ReadinessWindowCodec.decode(store.read("shop-a", start, false))).isEqualTo(window());

        store.publish("shop-a", start + 60_000, BYTES_0_9_1);
        assertThat(Files.readString(directory.resolve("cohort/shop-a/" + (start + 60_000) + ".window")))
                .isEqualTo(BYTES_0_9_1);
        store.publish("shop-a", start, "different");
        assertThat(directory.resolve("cohort/shop-a/" + start + ".conflict")).exists();
    }

    @Test
    void redisKeysAndValuesKeepTheirLayout() throws Exception {
        var calls = new ArrayList<List<Object>>();
        var redis = mock(StringRedisTemplate.class, invocation -> {
            if (!invocation.getMethod().getName().equals("execute")) {
                return null;
            }
            var arguments = invocation.getArguments();
            calls.add(List.of(arguments[1], List.of(arguments).subList(2, arguments.length)));
            return 1L;
        });
        var store = new RedisReadinessWindowStore(redis, "cohort", "shop-a", Duration.ofMinutes(11), Duration.ofSeconds(3));
        store.renew();
        store.publish("shop-a", 1_700_000_040_000L, BYTES_0_9_1);
        store.release();

        String lease = "shadow:readiness:{cohort}:lease:shop-a";
        String owner = (String) ((List<?>) calls.get(0).get(1)).get(0);
        assertThat(owner).hasSize(36);
        assertThat(calls).containsExactly(
                List.of(List.of(lease), List.of(owner, "3000")),
                List.of(List.of(lease, "shadow:readiness:{cohort}:window:1700000040000:shop-a"),
                        List.of(owner, "1700000700000", owner + ":" + BYTES_0_9_1)),
                List.of(List.of(lease), List.of(owner)));
    }
}
