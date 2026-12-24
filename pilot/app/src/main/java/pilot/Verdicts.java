package pilot;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import local.shadow.ComparisonRules;
import local.shadow.Report;
import local.shadow.ValueComparator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import pilot.Model.Summary;

/**
 * Checks each verdict of the comparator that Spring Shadow configured. The test application knows the right one: the candidate
 * is wrong only for customers whose number is a multiple of {@code mismatchEvery}, and never for quotes.
 * {@code pilot.flip-every} reverses every so many verdicts before the check, which proves that the check notices.
 */
@Configuration(proxyBeanMethods = false)
class Verdicts {
    /** Spring Shadow runs a candidate, or prepares its remote request, and then compares on the same thread. */
    private static final ThreadLocal<Integer> CUSTOMER = new ThreadLocal<>();

    static void customer(Integer id) {
        CUSTOMER.set(id);
    }

    @Bean
    static BeanPostProcessor checkedComparator(ObjectProvider<MeterRegistry> meters, ObjectProvider<Candidates.Settings> settings,
                                               @Value("${pilot.flip-every:0}") int flipEvery) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                return bean instanceof ValueComparator comparator
                        ? new Checked(comparator, meters.getObject(), settings.getObject().mismatchEvery(), flipEvery) : bean;
            }
        };
    }

    private static final class Checked implements ValueComparator {
        private final ValueComparator comparator;
        private final int mismatchEvery;
        private final int flipEvery;
        private final AtomicLong calls = new AtomicLong();
        private final Counter match;
        private final Counter mismatch;
        private final Counter wrong;
        private final Counter unknown;

        Checked(ValueComparator comparator, MeterRegistry meters, int mismatchEvery, int flipEvery) {
            this.comparator = comparator;
            this.mismatchEvery = mismatchEvery;
            this.flipEvery = flipEvery;
            match = meters.counter("pilot.verdicts", "verdict", "MATCH");
            mismatch = meters.counter("pilot.verdicts", "verdict", "MISMATCH");
            wrong = meters.counter("pilot.verdicts.wrong");
            unknown = meters.counter("pilot.verdicts.unknown");
        }

        @Override
        public boolean matches(String operation, Report.Key key, Object baseline, Object candidate) throws Exception {
            return check(operation, baseline, candidate, comparator.matches(operation, key, baseline, candidate));
        }

        @Override
        public boolean matches(String operation, Report.Key key, Object baseline, Object candidate,
                               Consumer<ComparisonRules.Applied> applied) throws Exception {
            return check(operation, baseline, candidate, comparator.matches(operation, key, baseline, candidate, applied));
        }

        @Override
        public List<Report.FieldChange> differences(String operation, Object baseline, Object candidate) {
            return comparator.differences(operation, baseline, candidate);
        }

        private boolean check(String operation, Object baseline, Object candidate, boolean verdict) {
            boolean matched = verdict ^ (flipEvery > 0 && calls.incrementAndGet() % flipEvery == 0);
            (matched ? match : mismatch).increment();
            Integer customer = CUSTOMER.get();
            CUSTOMER.remove();
            boolean quote = operation.equals("quote");
            if (!quote && customer == null) {
                unknown.increment();
                return matched;
            }
            boolean expected = quote || mismatchEvery == 0 || customer % mismatchEvery != 0;
            // Results of two different requests must never be compared with each other.
            boolean paired = !(baseline instanceof Summary before && candidate instanceof Summary after)
                    || before.customerId() == customer && after.customerId() == customer;
            if (matched != expected || !paired) {
                wrong.increment();
            }
            return matched;
        }
    }
}
