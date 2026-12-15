package local.shadow.remote.tobe;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteTargetOperation;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.ContextClosedEvent;

@SpringBootApplication
public class TargetSample {
    public static void main(String[] args) {
        SpringApplication.run(TargetSample.class, args);
    }

    @Bean
    SimpleMeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }

    @Bean
    TargetSteps targetSteps() {
        return new TargetSteps(false);
    }

    @Bean
    TargetSteps targetAlternateSteps() {
        return new TargetSteps(true);
    }

    @Bean
    RemoteTargetOperation<Order, Integer> orderCalculation(@Qualifier("targetSteps") TargetSteps steps,
                                                           @Qualifier("targetAlternateSteps") TargetSteps alternate) {
        RemoteContract contract = new RemoteContract("synthetic-order", 1, Set.of("price", "scenario"),
                Set.of("discount", "points", "shipping", "scenario"));
        return new RemoteTargetOperation<>(contract, TargetSample::decode, (order, trace) -> {
            long scenario = order.scenario();
            if (scenario == 8) {
                throw new IllegalStateException("Synthetic calculation failure");
            }
            if (scenario == 9) {
                Thread.sleep(Duration.ofSeconds(5));
            }
            if (scenario != 7) {
                steps.scenario(scenario);
            }
            int points = steps.points(scenario);
            int discount = switch (Math.toIntExact(scenario)) {
                case 5, 6 -> TargetSteps.discountAmount(scenario, order.price());
                case 11, 12 -> steps.rewardDeduction(order.price());
                case 16, 17 -> alternate.promotionAmount(scenario, order.price());
                default -> steps.promotionAmount(scenario, order.price());
            };
            int payable = order.price() - discount - points + steps.shipping(order.price(), scenario);
            if (scenario >= 14) {
                System.out.printf("DEMO final case=%d amount=%d%n", scenario, payable);
            }
            return payable;
        });
    }

    @Bean
    ApplicationListener<ContextClosedEvent> targetMeters(SimpleMeterRegistry registry) {
        return event -> {
            var captures = registry.find("shadow.remote.target.captures").counter();
            if (captures == null) {
                return;
            }
            System.out.printf("TARGET captures=%.0f%n", captures.count());
            registry.find("shadow.remote.target.execution").timers().forEach(timer ->
                    System.out.printf(java.util.Locale.ROOT, "TARGET scope=%s n=%d mean-ms=%.4f max-ms=%.4f%n",
                            timer.getId().getTag("scope"), timer.count(), timer.mean(TimeUnit.MILLISECONDS),
                            timer.max(TimeUnit.MILLISECONDS)));
        };
    }

    private static Order decode(Map<String, Long> fields) {
        long price = fields.get("price");
        long scenario = fields.get("scenario");
        if (price < 1 || price > 20_000 || scenario < 0 || scenario > 17) {
            throw new IllegalArgumentException("Invalid synthetic order");
        }
        return new Order(Math.toIntExact(price), scenario);
    }

    record Order(int price, long scenario) {
    }
}
