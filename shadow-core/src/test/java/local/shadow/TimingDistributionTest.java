package local.shadow;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.util.Arrays;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimingDistributionTest {
    @Test
    void matchesSortedLedgerBeforeTransitionAndBoundsItAfterward() {
        int capacity = 10_000;
        var distribution = new TimingDistribution();
        var random = new SplittableRandom(7523);
        long[] ledger = new long[450_001];
        BigInteger sum = BigInteger.ZERO;
        for (int index = 0; index < ledger.length; index++) {
            long value = switch (index % 7) {
                case 0 -> 0;
                case 1 -> Long.MAX_VALUE;
                case 2 -> 320;
                default -> random.nextLong(1, Long.MAX_VALUE);
            };
            ledger[index] = value;
            sum = sum.add(BigInteger.valueOf(value));
            distribution.add(value, capacity);
            int count = index + 1;
            if (count >= capacity - 1 && count <= capacity + 1 || count == ledger.length) {
                long[] ordered = Arrays.copyOf(ledger, count);
                Arrays.sort(ordered);
                var snapshot = distribution.copy().stats();
                assertEquals(count > capacity, snapshot.approximate());
                assertEquals(ordered[count - 1], snapshot.max());
                assertEquals(new BigDecimal(sum).divide(BigDecimal.valueOf(count), MathContext.DECIMAL128)
                        .doubleValue(), snapshot.mean());
                int[] percentages = {50, 95, 99};
                for (int percentile = 0; percentile < percentages.length; percentile++) {
                    long exact = ordered[(count * percentages[percentile] + 99) / 100 - 1];
                    var quantile = snapshot.quantiles()[percentile];
                    assertTrue(quantile.lower() <= exact && exact <= quantile.upper());
                    if (count <= capacity) {
                        assertEquals(exact, quantile.estimate());
                    } else {
                        assertTrue(Math.abs(quantile.estimate() - exact) <= exact * 0.00782);
                    }
                }
            }
        }
    }

    @Test
    void zerosIdenticalValuesAndMaximumAreExactAfterTransition() {
        for (long value : new long[]{0, 1, 127, 128, 129, 1023, 1024, Long.MAX_VALUE}) {
            var distribution = new TimingDistribution();
            distribution.add(value, 1);
            assertFalse(distribution.copy().stats().approximate());
            for (int index = 0; index < 100; index++) {
                distribution.add(value, 1);
            }
            var stats = distribution.copy().stats();
            assertEquals((double) value, stats.mean());
            assertEquals(value, stats.max());
            for (var quantile : stats.quantiles()) {
                assertEquals(new TimingDistribution.Quantile(value, value, value), quantile);
            }
        }
    }
}
