package local.shadow;

// Reservations also count callers still capturing the baseline, before their jobs reach the executor.
final class AdaptiveSampler {
    private final double ceiling;
    private final int queueLimit;
    private int reservations;
    private long recentDecisions = -1L;
    private volatile double acceptance = 1;
    private volatile long decreases;
    private volatile long increases;

    AdaptiveSampler(ShadowSettings settings, AdaptiveSampling options) {
        ceiling = settings.sampleRate();
        queueLimit = Math.max(1, settings.queueCapacity() - options.queueReserve());
    }

    boolean reserve(int queued, int unstartedWorkers) {
        boolean accepted = (long) queued + reservations < (long) queueLimit + unstartedWorkers;
        if (accepted) {
            reservations++;
        }
        // The rolling rate is for observation only. Admission can resume on the next request.
        int previous = Long.bitCount(recentDecisions);
        recentDecisions = (recentDecisions << 1) | (accepted ? 1 : 0);
        int current = Long.bitCount(recentDecisions);
        if (current > previous) {
            increases++;
        } else if (current < previous) {
            decreases++;
        }
        acceptance = (double) current / Long.SIZE;
        return accepted;
    }

    void release() { reservations--; }

    double rate() { return rate(ceiling); }

    double rate(double ceiling) { return ceiling * acceptance; }

    long decreases() { return decreases; }

    long increases() { return increases; }
}
