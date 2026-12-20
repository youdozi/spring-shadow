package local.shadow;

public record AdaptiveSampling(boolean enabled, int queueReserve) {
    public static final AdaptiveSampling DISABLED = new AdaptiveSampling(false, 1);

    public AdaptiveSampling {
        if (queueReserve < 1) {
            throw new IllegalArgumentException("Invalid shadow.adaptive-sampling.queue-reserve");
        }
    }

    public record Feedback(double minRate, double maxRate, double targetErrorRate) {
        public Feedback {
            if (!(minRate > 0 && minRate <= maxRate && maxRate <= 1
                    && targetErrorRate >= 0 && targetErrorRate <= 1)) {
                throw new IllegalArgumentException("Invalid shadow.adaptive-sampling rate bounds or error target");
            }
        }
    }
}
