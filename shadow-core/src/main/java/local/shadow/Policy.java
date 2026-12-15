package local.shadow;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

public record Policy(Mode mode, Duration absoluteTolerance, double relativeTolerance) {
    public static final Policy OFF = new Policy(Mode.OFF, Duration.ZERO, 0);

    public Policy {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(absoluteTolerance, "absoluteTolerance");
        if (absoluteTolerance.isNegative() || !Double.isFinite(relativeTolerance) || relativeTolerance < 0) {
            throw new IllegalArgumentException("Tolerances must be finite and non-negative");
        }
        absoluteTolerance.toNanos();
    }

    boolean regressed(long baselineNanos, long candidateNanos) {
        long increase = candidateNanos - baselineNanos;
        if (increase <= absoluteTolerance.toNanos()) {
            return false;
        }
        BigDecimal relativeBudget = BigDecimal.valueOf(baselineNanos).multiply(BigDecimal.valueOf(relativeTolerance));
        return BigDecimal.valueOf(increase).compareTo(relativeBudget) > 0;
    }
}
