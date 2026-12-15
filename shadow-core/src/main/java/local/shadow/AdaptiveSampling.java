package local.shadow;

public record AdaptiveSampling(boolean enabled, int queueReserve) {
    public static final AdaptiveSampling DISABLED = new AdaptiveSampling(false, 1);

    public AdaptiveSampling {
        if (queueReserve < 1) {
            throw new IllegalArgumentException("Invalid shadow.adaptive-sampling.queue-reserve");
        }
    }
}
