package local.shadow.sample.distributed;

import java.util.Map;
import java.util.Set;

import io.opentelemetry.exporter.logging.LoggingSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import local.shadow.boot.HttpConnectionPreparation;
import local.shadow.Shadow;
import local.shadow.boot.ReadinessWindows;
import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteSource;
import local.shadow.boot.RemoteTargetOperation;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
public class DistributedSample {
    private static final RemoteContract QUOTE = new RemoteContract("distributed-quote", 1, Set.of("amount"), Set.of());

    public static void main(String[] args) {
        SpringApplication.run(DistributedSample.class, args);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "shadow.tracing", name = "enabled", havingValue = "true")
    OpenTelemetrySdk telemetry() {
        var processor = BatchSpanProcessor.builder(LoggingSpanExporter.create()).build();
        return OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(processor).build()).build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "TARGET")
    RemoteTargetOperation<Long, Long> quoteCandidate() {
        return new RemoteTargetOperation<>(QUOTE, fields -> fields.get("amount"), (amount, trace) -> amount + 3);
    }

    @RestController
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "SOURCE")
    static class QuoteController {
        private final RemoteSource source;
        private final RemoteSource.Calculation<Long, Long, RuntimeException> quote;

        QuoteController(RemoteSource source) {
            this.source = source;
            quote = source.register(QUOTE, amount -> Map.of("amount", amount), (amount, trace) -> amount + 5);
        }

        @GetMapping("/quote")
        Map<String, Long> quote(@RequestParam long amount) {
            if (amount < 1 || amount > 10_000) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "amount must be between 1 and 10000");
            }
            return Map.of("total", quote.compare(amount));
        }

        @GetMapping("/demo/preflight")
        HttpConnectionPreparation.Result preflight() {
            return source.connectionPreparation();
        }
    }

    @RestController
    @ConditionalOnProperty(prefix = "shadow.demo", name = "readiness", havingValue = "true")
    static class ReadinessDemo {
        private final Shadow shadow;
        private final ReadinessWindows readiness;
        private final boolean mismatch;

        ReadinessDemo(Shadow shadow, ReadinessWindows readiness,
                      @Value("${shadow.demo.candidate-mismatch:false}") boolean mismatch) {
            this.shadow = shadow;
            this.readiness = readiness;
            this.mismatch = mismatch;
        }

        @GetMapping("/demo/comparison")
        Map<String, Long> compare(@RequestParam long amount) {
            long result = shadow.compare("demo-quote", amount, (input, trace) -> input + 5,
                    (input, trace) -> input + (mismatch ? 4 : 5));
            return Map.of("total", result);
        }

        @GetMapping(value = "/demo/readiness", produces = "application/json")
        String readiness(@RequestParam(required = false) Long start) {
            return start == null ? readiness.latestJson() : readiness.historyJson(start);
        }
    }
}
