package local.shadow;

public record AdaptiveSampling(boolean enabled, int queueReserve) {
    public static final AdaptiveSampling DISABLED = new AdaptiveSampling(false, 1);

    public AdaptiveSampling {
        if (queueReserve < 1) {
            throw new IllegalArgumentException("Invalid shadow.adaptive-sampling.queue-reserve=" + queueReserve
                    + ". Expected 1 or more");
        }
    }

    public record Feedback(double minRate, double maxRate, double targetErrorRate) {
        public Feedback {
            if (!(minRate > 0 && minRate <= maxRate && maxRate <= 1
                    && targetErrorRate >= 0 && targetErrorRate <= 1)) {
                throw new IllegalArgumentException("Invalid shadow.adaptive-sampling rates. Expected 0 < min-rate="
                        + minRate + " <= max-rate=" + maxRate + " <= 1 and target-error-rate=" + targetErrorRate
                        + " between 0 and 1");
            }
        }
    }
}
