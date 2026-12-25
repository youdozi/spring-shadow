package pilot;

import java.util.Map;
import java.util.Set;

import local.shadow.Shadow;
import local.shadow.boot.ReadinessWindows;
import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteSource;
import local.shadow.boot.RemoteTargetOperation;
import local.shadow.boot.ShadowProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import pilot.Model.Quote;
import pilot.Model.Summary;

@SpringBootApplication
@EnableConfigurationProperties(Candidates.Settings.class)
public class PilotApplication {
    private static final RemoteContract TOTAL = new RemoteContract("total", 1, Set.of("customer"), Set.of());

    public static void main(String[] args) {
        SpringApplication.run(PilotApplication.class, args);
    }

    /** LOCAL compares all three operations. A REMOTE source compares the total, because REMOTE sends integers only. */
    @Bean
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "SOURCE", matchIfMissing = true)
    Operations operations(Originals originals, Candidates candidates, Shadow shadow, ObjectProvider<RemoteSource> remote) {
        RemoteSource source = remote.getIfAvailable();
        RemoteSource.Calculation<Integer, Long, RuntimeException> remoteTotal = source == null ? null
                : source.register(TOTAL, id -> {
                    Verdicts.customer(id);
                    return Map.of("customer", id.longValue());
                }, (id, trace) -> originals.total(id));
        return new Operations() {
            @Override
            public Summary summary(int customer) {
                return source != null ? originals.summary(customer) : shadow.compare("summary", customer,
                        (id, trace) -> originals.summary(id), (id, trace) -> candidates.summary(id));
            }

            @Override
            public long total(int customer) {
                return source != null ? remoteTotal.compare(customer) : shadow.compare("total", customer,
                        (id, trace) -> originals.total(id), (id, trace) -> candidates.total(id));
            }

            @Override
            public long quote(Quote quote) {
                return source != null ? originals.quote(quote) : shadow.compare("quote", quote,
                        (input, trace) -> originals.quote(input), (input, trace) -> candidates.quote(input));
            }
        };
    }

    @Bean
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "TARGET")
    RemoteTargetOperation<Integer, Long> totalCandidate(Candidates candidates) {
        return new RemoteTargetOperation<>(TOTAL, fields -> Math.toIntExact(fields.get("customer")),
                (id, trace) -> candidates.total(id));
    }

    /** The target needs no customer API, but the shared controller asks for this bean. */
    @Bean
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "TARGET")
    Operations noOperations() {
        return new Operations() {
            @Override
            public Summary summary(int customer) {
                throw new UnsupportedOperationException();
            }

            @Override
            public long total(int customer) {
                throw new UnsupportedOperationException();
            }

            @Override
            public long quote(Quote quote) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @RestController
    static class Admin {
        private final Shadow shadow;
        private final ObjectProvider<ReadinessWindows> readiness;
        private final ShadowProperties settings;

        Admin(Shadow shadow, ObjectProvider<ReadinessWindows> readiness, ShadowProperties settings) {
            this.shadow = shadow;
            this.readiness = readiness;
            this.settings = settings;
        }

        /** The number of workers that Spring Shadow was given, so that a day can prove its setting. */
        @GetMapping("/pilot/workers")
        String workers() {
            return Integer.toString(settings.workers());
        }

        @GetMapping(value = "/pilot/readiness", produces = "application/json")
        String readiness(@RequestParam(required = false) Long start) {
            return start == null ? readiness.getObject().latestJson() : readiness.getObject().historyJson(start);
        }

        @PostMapping("/pilot/runtime")
        String runtime(@RequestParam boolean enabled, @RequestParam double rate) {
            shadow.configureRuntime(new Shadow.RuntimeConfiguration(enabled, rate));
            return shadow.runtimeConfiguration().toString();
        }
    }
}
