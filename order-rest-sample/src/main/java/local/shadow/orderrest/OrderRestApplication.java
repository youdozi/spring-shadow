package local.shadow.orderrest;

import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteSource;
import local.shadow.boot.RemoteTargetOperation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

import java.util.function.ToLongFunction;

@SpringBootApplication
public class OrderRestApplication {
    private static final Logger LOG = LoggerFactory.getLogger(OrderRestApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(OrderRestApplication.class, args);
    }

    @Bean
    @Profile("!remote-target")
    ToLongFunction<OrderQuoteRequest> quoteCalculation(Shadow shadow, ObjectProvider<RemoteSource> remoteSource,
                                                       ObjectProvider<RemoteContract> contract) {
        RemoteSource source = remoteSource.getIfAvailable();
        if (source != null) {
            var calculation = source.register(contract.getObject(), OrderQuoteRequest::shadowFields,
                    OrderPricing::original);
            return calculation::compare;
        }
        return order -> shadow.compare(OrderPricing.OPERATION, order, OrderPricing::original, OrderPricing::candidate);
    }

    @Bean
    @Profile("remote-target")
    @ConditionalOnProperty(prefix = "shadow", name = "enabled", havingValue = "true")
    RemoteTargetOperation<OrderQuoteRequest, Long> quoteCandidate(RemoteContract contract, Validator validator) {
        return new RemoteTargetOperation<>(contract, fields -> {
            var input = OrderQuoteRequest.fromShadowFields(fields);
            var violations = validator.validate(input);
            if (!violations.isEmpty()) {
                throw new ConstraintViolationException(violations);
            }
            return input;
        }, OrderPricing::candidate);
    }

    @Bean
    ReportCollector quoteReports() {
        return report -> LOG.info("quote-shadow operation={} status={} final={} steps={} remote={}",
                report.operation(), report.status(),
                report.finalCheck() == null ? "-" : report.finalCheck().value(),
                report.steps().stream().map(OrderRestApplication::stepVerdict).sorted().toList(),
                report.comparisonId() != null);
    }

    private static String stepVerdict(Report.Check step) {
        return step.key().stepId() + "=" + step.value();
    }
}
