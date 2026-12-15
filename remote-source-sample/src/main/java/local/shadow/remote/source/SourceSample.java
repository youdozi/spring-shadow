package local.shadow.remote.source;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ValueComparator;
import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
public class SourceSample {
    public static void main(String[] args) {
        SpringApplication.run(SourceSample.class, args);
    }

    @Bean
    SimpleMeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }

    @Bean
    SampleResults sampleResults() {
        return new SampleResults();
    }

    @Bean
    ReportCollector collector(SampleResults results) {
        return results.reports::add;
    }

    @Bean
    ValueComparator comparator(SampleResults results) {
        return (operation, key, baseline, candidate) -> {
            String scope = key == null ? "final" : key.stepId();
            results.prices.put(scope, new Prices((Long) baseline, (Long) candidate));
            return ValueComparator.DEEP_EQUALS.matches(operation, key, baseline, candidate);
        };
    }

    @Bean({"sourceSteps", "sourceStepsAlias"})
    SourceSteps sourceSteps() {
        return new SourceSteps(false);
    }

    @Bean
    SourceSteps sourceAlternateSteps() {
        return new SourceSteps(true);
    }

    @Bean
    RemoteSource.Calculation<Order, Integer, RuntimeException> orderCalculation(
            RemoteSource source, @Qualifier("sourceStepsAlias") SourceSteps steps,
            @Qualifier("sourceAlternateSteps") SourceSteps alternate) {
        RemoteContract contract = new RemoteContract("synthetic-order", 1, Set.of("price", "scenario"),
                Set.of("discount", "points", "shipping", "scenario"));
        return source.register(contract, order -> Map.of("price", (long) order.price(), "scenario", order.scenario().code),
                Order::sampling,
                (order, trace) -> {
                    Scenario scenario = order.scenario();
                    if (scenario != Scenario.OPTIONAL_SKIPPED) {
                        steps.scenario(scenario);
                    }
                    int discount = switch (scenario) {
                        case SOURCE_SKIPPED, BOTH_SKIPPED -> SourceSteps.discountAmount(order.price(), scenario);
                        case SOURCE_WRONG_STEP, BOTH_WRONG_STEP -> steps.loyaltyCredit(order.price());
                        case SOURCE_WRONG_BEAN, BOTH_WRONG_BEAN -> alternate.discount(order.price(), scenario);
                        default -> steps.discount(order.price(), scenario);
                    };
                    int payable = order.price() - discount - steps.points() + steps.shipping(order.price());
                    if (scenario.code >= 14) {
                        System.out.printf("DEMO final case=%d amount=%d%n", scenario.code, payable);
                    }
                    return payable;
                });
    }

    enum Scenario {
        SAME(0), OFFSET(1), SLOW_SHIPPING(2), FINAL_MISMATCH(3),
        SOURCE_SKIPPED(4), TARGET_SKIPPED(5), BOTH_SKIPPED(6), OPTIONAL_SKIPPED(7), TARGET_FAILED(8),
        TARGET_TIMEOUT(9), SOURCE_WRONG_STEP(10), TARGET_WRONG_STEP(11), BOTH_WRONG_STEP(12), RULE_BUG(13),
        SAME_BEAN(14), SOURCE_WRONG_BEAN(15), TARGET_WRONG_BEAN(16), BOTH_WRONG_BEAN(17);

        final long code;

        Scenario(long code) {
            this.code = code;
        }
    }

    record Order(int price, Scenario scenario, Shadow.Sampling sampling) {
    }

    record Prices(long asIs, long toBe) {
    }

    record SampleReport(Report report, Map<String, Prices> prices) {
    }

    static class SampleResults {
        final AtomicBoolean inFlight = new AtomicBoolean();
        final ArrayBlockingQueue<Report> reports = new ArrayBlockingQueue<>(1);
        final Map<String, Prices> prices = new ConcurrentHashMap<>();
    }

    @RestController
    static class Demo {
        private final RemoteSource.Calculation<Order, Integer, RuntimeException> calculation;
        private final SampleResults results;
        private final SimpleMeterRegistry registry;

        Demo(RemoteSource.Calculation<Order, Integer, RuntimeException> calculation, SampleResults results,
             SimpleMeterRegistry registry) {
            this.calculation = calculation;
            this.results = results;
            this.registry = registry;
        }

        @GetMapping("/demo/ready")
        String ready() {
            return "ready";
        }

        @PostMapping("/demo/order/{scenario}")
        Map<String, Integer> order(@PathVariable Scenario scenario, @RequestParam int price) {
            if (price < 1 || price > 20_000) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            if (!results.inFlight.compareAndSet(false, true)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            return Map.of("payable", calculation.compare(new Order(price, scenario, null)));
        }

        @PostMapping("/demo/sampling")
        synchronized List<SamplingResult> sampling() throws InterruptedException {
            if (!results.inFlight.compareAndSet(false, true)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            try {
                var rows = new ArrayList<SamplingResult>();
                for (double rate : new double[]{0, 0.1, 0.5, 1}) {
                    var decision = new AtomicReference<Shadow.SamplingObservation>();
                    int payable = calculation.compare(new Order(10_000, Scenario.SAME, new Shadow.Sampling(rate, decision::set)));
                    var observed = decision.get();
                    Report report = observed.selected() ? results.reports.poll(5, TimeUnit.SECONDS) : null;
                    if (observed.selected() && report == null) {
                        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
                    }
                    rows.add(new SamplingResult(observed, payable, report == null ? null : report.status()));
                    results.prices.clear();
                }
                return rows;
            } finally {
                results.inFlight.set(false);
            }
        }

        @GetMapping("/demo/report")
        synchronized SampleReport report() throws InterruptedException {
            Report report = results.reports.poll(5, TimeUnit.SECONDS);
            if (report == null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
            Map<String, Prices> prices = Map.copyOf(results.prices);
            results.prices.clear();
            results.inFlight.set(false);
            return new SampleReport(report, prices);
        }

        @GetMapping("/demo/meters")
        Object meters() {
            return registry.getMeters().stream()
                    .filter(meter -> meter.getId().getName().startsWith("shadow."))
                    .map(meter -> Map.of("name", meter.getId().getName(), "tags", meter.getId().getTags(),
                            "measurements", meter.measure()))
                    .toList();
        }
    }

    record SamplingResult(Shadow.SamplingObservation sampling, int payable, Report.Status outcome) {
    }
}
