package local.shadow.sample;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Statistic;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.Report;
import local.shadow.Shadow;
import local.shadow.sample.OrderSample.Prices;
import local.shadow.sample.OrderSample.Scenario;

final class LocalContractOrders {
    private LocalContractOrders() {
    }

    static void run(Shadow shadow, OrderSteps source, OrderSteps target, BlockingQueue<Report> reports,
                    BlockingQueue<Prices> prices, SimpleMeterRegistry registry) throws InterruptedException {
        for (Case example : Case.values()) {
            int payable = shadow.compare("local-order", 10_000,
                    (price, trace) -> price(example, "SOURCE", price, source, target,
                            example.source), (price, trace) -> price(example, "TARGET", price, target, source,
                            example.target));
            Report report = reports.poll(5, TimeUnit.SECONDS);
            if (report == null || payable != 8_500) {
                throw new IllegalStateException("Unexpected result for " + example);
            }
            Prices compared = prices.poll();
            System.out.printf("RESULT %s status=%s final=%s steps=%s value=%d/%d time=%d/%d%n",
                    example, report.status(), report.finalCheck() == null ? "none" : report.finalCheck().value(),
                    report.steps().stream().map(step -> step.key().stepId() + "=" + step.structure()).sorted().toList(),
                    report.valueCounts().comparable(), report.valueCounts().excluded(),
                    report.timeCounts().comparable(), report.timeCounts().excluded());
            report.requiredStepGaps().forEach(gap ->
                    System.out.printf("GAP %s %s %s%n", example, gap.stepId(), gap.missingSide()));
            report.stepBindingMismatches().forEach(mismatch ->
                    System.out.printf("BINDING %s %s %s source=%s target=%s%n", example, mismatch.stepId(),
                            mismatch.side(), mismatch.sourceReasons(), mismatch.targetReasons()));
            if (compared != null && (compared.baseline() != 8_500 || compared.candidate() != 8_500)) {
                throw new IllegalStateException("Unexpected compared prices for " + example);
            }
        }
        for (Meter meter : registry.getMeters()) {
            Meter.Id id = meter.getId();
            if (id.getName().equals("shadow.outcomes") || id.getName().equals("shadow.execution")
                    || id.getName().equals("shadow.checks") || id.getName().equals("shadow.required.missing")
                    || id.getName().startsWith("shadow.binding") || id.getName().equals("shadow.collection.failures")) {
                for (var measurement : meter.measure()) {
                    if (measurement.getStatistic() == Statistic.COUNT) {
                        System.out.printf("METER %s%s count=%d%n", id.getName(), id.getTags(),
                                (long) measurement.getValue());
                    }
                }
            }
        }
    }

    private static int price(Case example, String role, int price, OrderSteps expected, OrderSteps other, Call call) {
        int discount = switch (call) {
            case EXPECTED -> expected.discount(Scenario.SAME);
            case WRONG_BEAN -> other.discount(Scenario.SAME);
            case OMITTED -> OrderSteps.discountFor(Scenario.SAME);
        };
        int payable = price - discount - expected.points(Scenario.SAME) + OrderSteps.shippingFor(price, Scenario.SAME);
        System.out.printf("CALL %s %s %s discount=%d payable=%d%n", example, role, call, discount, payable);
        return payable;
    }

    private enum Call { EXPECTED, WRONG_BEAN, OMITTED }

    private enum Case {
        NORMAL(Call.EXPECTED, Call.EXPECTED),
        WRONG_SOURCE(Call.WRONG_BEAN, Call.EXPECTED),
        WRONG_TARGET(Call.EXPECTED, Call.WRONG_BEAN),
        WRONG_BOTH(Call.WRONG_BEAN, Call.WRONG_BEAN),
        MISSING_SOURCE(Call.OMITTED, Call.EXPECTED),
        MISSING_TARGET(Call.EXPECTED, Call.OMITTED),
        MISSING_BOTH(Call.OMITTED, Call.OMITTED);

        final Call source;
        final Call target;

        Case(Call source, Call target) {
            this.source = source;
            this.target = target;
        }
    }
}
