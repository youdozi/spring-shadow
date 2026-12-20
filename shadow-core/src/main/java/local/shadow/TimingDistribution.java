package local.shadow;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.util.Arrays;

final class TimingDistribution {
    private static final int PRECISION_BITS = 6;
    private static final int SUB_BUCKETS = 1 << PRECISION_BITS;
    static final int BUCKETS = (Long.SIZE - PRECISION_BITS) * SUB_BUCKETS;

    record Quantile(long estimate, long lower, long upper) {
    }

    record Stats(double mean, Quantile p50, Quantile p95, Quantile p99, long max, boolean approximate) {
        double[] values() { return new double[]{mean, p50.estimate, p95.estimate, p99.estimate, max}; }
        Quantile[] quantiles() { return new Quantile[]{p50, p95, p99}; }
    }

    private long[] exact;
    private long[] histogram;
    private long count;
    private long sumLow;
    private long sumHigh;
    private long min = Long.MAX_VALUE;
    private long max;

    void add(long value, int capacity) {
        if (histogram == null && count == capacity) {
            histogram = new long[BUCKETS];
            for (long sample : exact) {
                histogram[bucket(sample)]++;
            }
            exact = null;
        }
        if (histogram == null) {
            if (exact == null || count == exact.length) {
                int length = exact == null ? 16 : exact.length * 2;
                exact = exact == null ? new long[Math.min(capacity, length)]
                        : Arrays.copyOf(exact, Math.min(capacity, length));
            }
            exact[(int) count] = value;
        } else {
            histogram[bucket(value)]++;
        }
        count++;
        long previous = sumLow;
        sumLow += value;
        if (Long.compareUnsigned(sumLow, previous) < 0) {
            sumHigh++;
        }
        min = Math.min(min, value);
        max = Math.max(max, value);
    }

    TimingDistribution copy() {
        TimingDistribution copy = new TimingDistribution();
        copy.exact = exact == null ? null : Arrays.copyOf(exact, (int) count);
        copy.histogram = histogram == null ? null : histogram.clone();
        copy.count = count;
        copy.sumLow = sumLow;
        copy.sumHigh = sumHigh;
        copy.min = min;
        copy.max = max;
        return copy;
    }

    Stats stats() {
        if (exact != null) {
            Arrays.sort(exact, 0, (int) count);
        }
        BigInteger sum = BigInteger.valueOf(sumHigh).shiftLeft(Long.SIZE)
                .add(new BigInteger(Long.toUnsignedString(sumLow)));
        double mean = new BigDecimal(sum).divide(BigDecimal.valueOf(count), MathContext.DECIMAL128).doubleValue();
        return new Stats(mean, quantile(50), quantile(95), quantile(99), max, histogram != null);
    }

    private Quantile quantile(int percent) {
        long rank = count / 100 * percent + (count % 100 * percent + 99) / 100;
        if (histogram == null) {
            long value = exact[(int) rank - 1];
            return new Quantile(value, value, value);
        }
        for (int index = 0; index < histogram.length; index++) {
            rank -= histogram[index];
            if (rank <= 0) {
                var bounds = bounds(index);
                long low = Math.max(min, bounds.lower());
                long high = Math.min(max, bounds.upper());
                return new Quantile(low + (high - low) / 2, low, high);
            }
        }
        throw new IllegalStateException("Missing quantile bucket");
    }

    static Quantile bounds(int index) {
        int shift = Math.max(0, index / SUB_BUCKETS - 1);
        long unscaled = index < 2 * SUB_BUCKETS ? index : SUB_BUCKETS + index % SUB_BUCKETS;
        long low = unscaled << shift;
        long high = low | ((1L << shift) - 1);
        return new Quantile(low + (high - low) / 2, low, high);
    }

    static int bucket(long value) {
        int shift = Math.max(0, Long.SIZE - Long.numberOfLeadingZeros(value) - 1 - PRECISION_BITS);
        return shift * SUB_BUCKETS + (int) (value >>> shift);
    }
}
