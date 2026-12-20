package local.shadow;

import java.util.concurrent.TimeUnit;

// Reservations also count callers still capturing the baseline, before their jobs reach the executor.
final class AdaptiveSampler {
    private final double ceiling;
    private final int queueLimit;
    private final AdaptiveSampling.Feedback feedback;
    private int reservations;
    private long recentDecisions = -1L;
    private volatile double acceptance = 1;
    private volatile long decreases;
    private volatile long increases;
    private volatile double target;
    private long windowStarted;
    private boolean windowOpen;
    private long results;
    private long errors;
    private boolean pressured;
    private int healthyWindows;

    AdaptiveSampler(ShadowSettings settings, AdaptiveSampling options) {
        this(settings, options, null);
    }

    AdaptiveSampler(ShadowSettings settings, AdaptiveSampling options, AdaptiveSampling.Feedback feedback) {
        ceiling = settings.sampleRate();
        queueLimit = Math.max(1, settings.queueCapacity() - options.queueReserve());
        this.feedback = feedback;
        target = configured() ? feedback.maxRate() : 1;
    }

    boolean configured() { return feedback != null; }

    double probability(double ceiling) { return Math.min(ceiling, target); }

    void observe(long now, boolean pressure, Boolean error, double ceiling) {
        if (!configured()) {
            return;
        }
        if (!windowOpen || now - windowStarted >= TimeUnit.SECONDS.toNanos(1)) {
            if (windowOpen) {
                adjust(ceiling);
            }
            windowOpen = true;
            windowStarted = now;
            results = errors = 0;
            pressured = false;
        }
        pressured |= pressure;
        if (error != null) {
            results++;
            if (error) {
                errors++;
            }
        }
    }

    private void adjust(double ceiling) {
        double previous = probability(ceiling);
        if (pressured || results > 0 && (double) errors / results > feedback.targetErrorRate()) {
            healthyWindows = 0;
            target = Math.max(Math.min(ceiling, feedback.minRate()), previous * 0.75);
        } else if (results > 0 && ++healthyWindows == 3) {
            target = Math.min(feedback.maxRate(), target + feedback.maxRate() * 0.05);
            healthyWindows = 0;
        }
        if (probability(ceiling) < previous) {
            decreases++;
        } else if (probability(ceiling) > previous) {
            increases++;
        }
    }

    boolean reserve(int queued, int unstartedWorkers) {
        boolean accepted = (long) queued + reservations < (long) queueLimit + unstartedWorkers;
        if (accepted) {
            reservations++;
        }
        if (configured()) {
            return accepted;
        }
        // The legacy rolling rate is for observation only.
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

    double rate(double ceiling) { return configured() ? probability(ceiling) : ceiling * acceptance; }

    long decreases() { return decreases; }

    long increases() { return increases; }
}
