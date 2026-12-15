package local.shadow.sample;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.Report;
import local.shadow.Report.Check;
import local.shadow.Report.Status;
import local.shadow.Report.Structure;
import local.shadow.Report.Timing;
import local.shadow.Report.Verdict;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.Trace;
import local.shadow.ValueComparator;
import local.shadow.boot.ShadowProperties;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

@SpringBootApplication
public class OrderSample {
    private static final int WARMUP = 5;
    private static final int RUNS = 50;

    public static void main(String[] args) {
        SpringApplication.run(OrderSample.class, args).close();
    }

    @Bean
    SimpleMeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }

    @Bean
    ArrayBlockingQueue<Report> sampleReports() {
        return new ArrayBlockingQueue<>(1);
    }

    @Bean
    ReportCollector orderCollector(ArrayBlockingQueue<Report> sampleReports) {
        return sampleReports::add;
    }

    @Bean
    ArrayBlockingQueue<Prices> samplePrices() {
        return new ArrayBlockingQueue<>(1);
    }

    @Bean
    ValueComparator orderComparator(ArrayBlockingQueue<Prices> samplePrices) {
        return (operation, key, baseline, candidate) -> {
            if (key == null) {
                samplePrices.add(new Prices((Integer) baseline, (Integer) candidate));
            }
            return ValueComparator.DEEP_EQUALS.matches(operation, key, baseline, candidate);
        };
    }

    @Bean
    OrderSteps targetOrderSteps() {
        return new OrderSteps();
    }

    @Bean
    ApplicationRunner orders(Shadow shadow, ShadowProperties properties, ArrayBlockingQueue<Report> sampleReports,
                             ArrayBlockingQueue<Prices> samplePrices, SimpleMeterRegistry registry,
                             @Qualifier("orderSteps") OrderSteps steps,
                             @Qualifier("targetOrderSteps") OrderSteps targetSteps, Environment environment) {
        return args -> {
            Order order = new Order(10_000);
            if (!properties.enabled()) {
                if (AopUtils.isAopProxy(steps) || AopUtils.isAopProxy(targetSteps)) {
                    throw new IllegalStateException("Unexpected Spring proxy for OrderSteps with Shadow disabled");
                }
                System.out.println("OrderSteps Spring proxy=none");
                int explicit = disabled(shadow, order, OrderSample::baseline);
                int annotated = disabled(shadow, order, (input, trace) -> annotated(input, steps, Scenario.SAME));
                if (explicit != 8_500 || annotated != explicit) {
                    throw new IllegalStateException("Unexpected AS-IS payable with Shadow disabled");
                }
                if (!sampleReports.isEmpty() || !samplePrices.isEmpty()) {
                    throw new IllegalStateException("Unexpected report with Shadow disabled");
                }
                System.out.printf("shadow disabled, AS-IS payable explicit=%d annotated=%d%n", explicit, annotated);
                return;
            }

            if (!AopUtils.isAopProxy(steps)) {
                throw new IllegalStateException("Expected a Spring proxy for OrderSteps with Shadow enabled");
            }
            System.out.printf("OrderSteps Spring proxy=%s%n", AopUtils.isCglibProxy(steps) ? "CGLIB" : "JDK");
            if (environment.getProperty("sample.sampling-demo", Boolean.class, false)) {
                for (double rate : new double[]{0, 0.1, 0.5, 1}) {
                    Order example = new Order(10_000, rate);
                    var decision = new AtomicReference<Shadow.SamplingObservation>();
                    int payable = shadow.compare("order", example, new Shadow.Sampling(example.rate(), decision::set),
                            OrderSample::baseline, (input, trace) -> candidate(input, trace, Scenario.SAME));
                    var observed = decision.get();
                    Report report = observed.selected() ? sampleReports.poll(5, TimeUnit.SECONDS) : null;
                    if (payable != 8_500 || (observed.selected() && report == null)) {
                        throw new IllegalStateException("Unexpected sampling demo result");
                    }
                    samplePrices.clear();
                    System.out.printf(Locale.ROOT, "requested=%.1f probability=%.2f admission=%s outcome=%s%n",
                            observed.requestedRate(), observed.effectiveProbability(), observed.admission(),
                            report == null ? "SKIPPED" : report.status());
                }
                return;
            }
            if (environment.containsProperty("shadow.contract-location")) {
                LocalContractOrders.run(shadow, steps, targetSteps, sampleReports, samplePrices, registry);
                return;
            }
            for (Scenario scenario : Scenario.values()) {
                runScenario(shadow, sampleReports, samplePrices, order, scenario, "explicit",
                        OrderSample::baseline, (input, trace) -> candidate(input, trace, scenario));
            }
            for (Scenario scenario : Scenario.values()) {
                runScenario(shadow, sampleReports, samplePrices, order, scenario, "annotated",
                        (input, trace) -> annotated(input, steps, Scenario.SAME),
                        (input, trace) -> annotated(input, steps, scenario));
            }
            double compared = registry.get("shadow.outcomes").tag("status", "COMPARED").functionCounter().count();
            long queueCount = registry.get("shadow.queue").tag("started", "true").timer().count();
            System.out.printf(Locale.ROOT, "%nMicrometer (including warmup) compared=%.0f queueSamples=%d collectionFailures=%d%n",
                    compared, queueCount, shadow.collectionFailureCount());
        };
    }

    private static int disabled(Shadow shadow, Order order, Shadow.Operation<Order, Integer, RuntimeException> baseline) {
        return shadow.compare("order", order, baseline, (input, trace) -> {
            throw new AssertionError("disabled candidate");
        });
    }

    private static void runScenario(Shadow shadow, BlockingQueue<Report> reports, BlockingQueue<Prices> prices,
                                    Order order, Scenario scenario, String style,
                                    Shadow.Operation<Order, Integer, RuntimeException> baseline,
                                    Shadow.Operation<Order, Integer, RuntimeException> candidate) throws InterruptedException {
        String operation = style + "." + scenario;
        Map<String, Latencies> timings = new LinkedHashMap<>();
        Map<String, Integer> regressions = new LinkedHashMap<>();
        for (int iteration = -WARMUP; iteration < RUNS; iteration++) {
            int payable = shadow.compare(operation, order, baseline, candidate);
            Report report = reports.poll(5, TimeUnit.SECONDS);
            if (report == null || report.status() != Status.COMPARED || !operation.equals(report.operation())) {
                throw new IllegalStateException("Expected a completed comparison for " + operation);
            }
            Prices actual = prices.remove();
            verify(report, actual, payable, scenario);
            if (iteration == 0) {
                show(report, actual);
            }
            if (iteration >= 0) {
                add(timings, regressions, "final", report.finalCheck());
                for (Check step : report.steps()) {
                    add(timings, regressions, step.key().stepId(), step);
                }
                timings.computeIfAbsent("queue", ignored -> new Latencies()).candidate().add(report.queueNanos());
            }
        }
        System.out.print("  regressions");
        regressions.forEach((scope, count) -> System.out.printf(" %s=%d/%d", scope, count, RUNS));
        System.out.println();
        System.out.println("  latency unit=ms, excluding warmup");
        for (Map.Entry<String, Latencies> entry : timings.entrySet()) {
            Latencies pair = entry.getValue();
            if (!pair.baseline().isEmpty()) {
                printStats(entry.getKey() + " AS-IS", pair.baseline());
            }
            printStats(entry.getKey() + (pair.baseline().isEmpty() ? "" : " TO-BE"), pair.candidate());
        }
    }

    private static void show(Report report, Prices prices) {
        System.out.printf("%n%s AS-IS payable=%d TO-BE payable=%d%n",
                report.operation(), prices.baseline(), prices.candidate());
        Check fin = report.finalCheck();
        System.out.printf("  final value=%s time=%s%n", fin.value(), fin.time());
        for (Check step : report.steps()) {
            System.out.printf("  %s value=%s time=%s%n", step.key().stepId(), step.value(), step.time());
        }
        System.out.printf("  comparable/excluded value=%d/%d time=%d/%d%n", report.valueCounts().comparable(),
                report.valueCounts().excluded(), report.timeCounts().comparable(), report.timeCounts().excluded());
    }

    private static void verify(Report report, Prices prices, int payable, Scenario scenario) {
        List<String> mismatches = report.steps().stream().filter(step -> step.value() == Verdict.MISMATCH)
                .map(step -> step.key().stepId()).toList();
        List<String> expected = switch (scenario) {
            case OFFSET -> List.of("discount", "points");
            case FINAL_MISMATCH -> List.of("discount");
            default -> List.of();
        };
        int expectedCandidate = scenario == Scenario.FINAL_MISMATCH ? 8_600 : 8_500;
        Verdict expectedFinal = scenario == Scenario.FINAL_MISMATCH ? Verdict.MISMATCH : Verdict.MATCH;
        if (!mismatches.equals(expected) || payable != 8_500 || prices.baseline() != payable
                || prices.candidate() != expectedCandidate || report.finalCheck().value() != expectedFinal
                || !report.steps().stream().map(step -> step.key().stepId()).sorted().toList()
                        .equals(List.of("discount", "points", "shipping"))
                || report.steps().stream().anyMatch(step -> step.structure() != Structure.MATCHED
                        || (step.value() != Verdict.MATCH && step.value() != Verdict.MISMATCH) || step.timing() == null)
                || report.finalCheck().timing() == null) {
            throw new IllegalStateException("Unexpected comparison for " + report.operation());
        }
    }

    private static int baseline(Order order, Trace trace) {
        int discount = trace.step("discount", "order", () -> OrderSteps.discountFor(Scenario.SAME));
        int points = trace.step("points", "order", () -> OrderSteps.pointsFor(Scenario.SAME));
        int shipping = trace.step("shipping", "order", () -> OrderSteps.shippingFor(order.price(), Scenario.SAME));
        return order.price() - discount - points + shipping;
    }

    private static int candidate(Order order, Trace trace, Scenario scenario) {
        int points = trace.step("points", "order", () -> OrderSteps.pointsFor(scenario));
        int discount = trace.step("discount", "order", () -> OrderSteps.discountFor(scenario));
        int shipping = trace.step("shipping", "order", () -> OrderSteps.shippingFor(order.price(), scenario));
        return order.price() - discount - points + shipping;
    }

    private static int annotated(Order order, OrderSteps steps, Scenario scenario) {
        int discount = steps.discount(scenario);
        int points = steps.points(scenario);
        int shipping = steps.shipping(order.price(), scenario);
        return order.price() - discount - points + shipping;
    }

    private static void add(Map<String, Latencies> timings, Map<String, Integer> regressions, String label, Check check) {
        Timing timing = check.timing();
        Latencies pair = timings.computeIfAbsent(label, ignored -> new Latencies());
        pair.baseline().add(timing.baselineNanos());
        pair.candidate().add(timing.candidateNanos());
        regressions.merge(label, check.time() == Verdict.REGRESSION ? 1 : 0, Integer::sum);
    }

    private static void printStats(String label, List<Long> samples) {
        List<Long> sorted = samples.stream().sorted().toList();
        double mean = samples.stream().mapToLong(Long::longValue).average().orElseThrow();
        System.out.printf(Locale.ROOT, "    %-16s n=%d mean=%.4f p50=%.4f p95=%.4f p99=%.4f%n",
                label, sorted.size(), mean / 1_000_000, percentile(sorted, 0.50),
                percentile(sorted, 0.95), percentile(sorted, 0.99));
    }

    private static double percentile(List<Long> sorted, double fraction) {
        int index = (int) Math.ceil(fraction * sorted.size()) - 1;
        return sorted.get(index) / 1_000_000.0;
    }

    enum Scenario {
        SAME, OFFSET, SLOW_SHIPPING, FINAL_MISMATCH
    }

    private record Order(int price, Double rate) {
        Order(int price) {
            this(price, null);
        }
    }

    record Prices(int baseline, int candidate) {
    }

    private record Latencies(List<Long> baseline, List<Long> candidate) {
        Latencies() {
            this(new ArrayList<>(), new ArrayList<>());
        }
    }
}
