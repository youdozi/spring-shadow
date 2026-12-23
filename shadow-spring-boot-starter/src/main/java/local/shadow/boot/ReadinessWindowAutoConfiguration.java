package local.shadow.boot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeSet;

import local.shadow.ComparisonWindows;
import local.shadow.Shadow;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@AutoConfiguration(after = ShadowAutoConfiguration.class)
@ConditionalOnProperty(prefix = "shadow.readiness-windows", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(ReadinessWindowProperties.class)
public class ReadinessWindowAutoConfiguration {
    @Bean(destroyMethod = "close")
    @Lazy(false)
    ReadinessWindows shadowReadinessWindows(Shadow shadow, ReadinessWindowProperties properties,
            ObjectProvider<ReadinessWindowStore.RedisFactory> redis) {
        var clock = Clock.systemUTC();
        var recorder = new ComparisonWindows(properties.window(), properties.settlement(), clock, properties.operations());
        var store = switch (properties.backend()) {
            case MEMORY -> new ReadinessWindowStore.Memory();
            case FILE -> new ReadinessWindowStore.FileHistory(properties.historyDirectory(), cohort(properties),
                    properties.instance());
            case REDIS -> {
                var factory = redis.getIfAvailable();
                if (factory == null) {
                    throw new IllegalStateException("Redis readiness windows require Spring Data Redis and StringRedisTemplate");
                }
                yield factory.create(cohort(properties), properties.instance(),
                        properties.window().multipliedBy(properties.historyWindows() + 1L).plus(properties.settlement()),
                        properties.refresh().multipliedBy(3));
            }
        };
        shadow.trackComparisonWindows(recorder);
        return new ReadinessWindows(properties, recorder, store, clock);
    }

    @Bean
    LeaseLifecycle shadowReadinessWindowLifecycle(ReadinessWindows windows) {
        return new LeaseLifecycle(windows);
    }

    /** Releases the lease after the web server drains and before Spring Data Redis stops its connections in phase 0. */
    static final class LeaseLifecycle implements SmartLifecycle {
        static final int PHASE = Integer.MAX_VALUE / 2;

        private final ReadinessWindows windows;
        private volatile boolean running;

        LeaseLifecycle(ReadinessWindows windows) {
            this.windows = windows;
        }

        @Override
        public void start() {
            windows.resume();
            running = true;
        }

        @Override
        public void stop() {
            running = false;
            windows.pause();
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public int getPhase() {
            return PHASE;
        }
    }

    /** Stored histories are found by this hash, so its text must not follow a rename in the code. */
    private static String cohort(ReadinessWindowProperties properties) {
        String criteria = "Criteria[minimumValidComparisons=" + properties.minimumValidComparisons()
                + ", minimumCoveragePercent=" + properties.minimumCoveragePercent()
                + ", minimumMatchPercent=" + properties.minimumMatchPercent()
                + ", maximumErrorPercent=" + properties.maximumErrorPercent()
                + ", maximumP95IncreasePercent=" + properties.maximumP95IncreasePercent() + "]";
        String key = properties.deployment() + "|" + new TreeSet<>(properties.expectedInstances()) + "|"
                + new TreeSet<>(properties.operations()) + "|" + properties.window().toMillis() + "|"
                + properties.settlement().toMillis() + "|" + criteria;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.data.redis.core.StringRedisTemplate")
    @ConditionalOnProperty(prefix = "shadow.readiness-windows", name = "backend", havingValue = "REDIS")
    static class RedisStoreConfiguration {
        @Bean
        ReadinessWindowStore.RedisFactory shadowRedisReadinessWindowStore(
                org.springframework.data.redis.core.StringRedisTemplate redis) {
            return (cohort, instance, retention, heartbeat) ->
                    new RedisReadinessWindowStore(redis, cohort, instance, retention, heartbeat);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.binder.MeterBinder")
    static class MetricsConfiguration {
        @Bean
        io.micrometer.core.instrument.binder.MeterBinder shadowReadinessWindowMetrics(ReadinessWindows windows,
                ReadinessWindowProperties properties) {
            return registry -> {
                for (String instance : properties.expectedInstances()) {
                    io.micrometer.core.instrument.Gauge.builder("shadow.readiness.window.coverage.percent", windows,
                            value -> coverage(instance(value, instance)))
                            .tag("shadow_instance", instance).register(registry);
                    for (var decision : local.shadow.CutoverReadiness.Decision.values()) {
                        io.micrometer.core.instrument.Gauge.builder("shadow.readiness.window.instance", windows,
                                value -> instance(value, instance).get("decision") == decision ? 1 : 0)
                                .tag("shadow_instance", instance).tag("state", decision.name()).register(registry);
                    }
                }
                for (var decision : local.shadow.CutoverReadiness.Decision.values()) {
                    io.micrometer.core.instrument.Gauge.builder("shadow.readiness.window.deployment", windows,
                            value -> value.latest().result().decision() == decision ? 1 : 0)
                            .tag("state", decision.name()).register(registry);
                }
            };
        }

        private static Map<?, ?> instance(ReadinessWindows windows, String id) {
            return (Map<?, ?>) windows.latest().result().instances().get(id);
        }

        private static double coverage(Map<?, ?> instance) {
            if ("complete".equals(instance.get("state")) && instance.get("assessment") instanceof Map<?, ?> assessment
                    && assessment.get("metrics") instanceof Map<?, ?> metrics
                    && metrics.get("coverage_percent") instanceof Number value) {
                return value.doubleValue();
            }
            return Double.NaN;
        }
    }
}
