package local.shadow;

import java.util.concurrent.TimeUnit;

// Reservations also count callers still capturing the baseline, before their jobs reach the executor.
final class AdaptiveSampler {
    private static final long PRESSURE_INTERVAL = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long HEALTH_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private final double ceiling;
    private final int queueLimit;
    private final int workers;
    private final long timeoutNanos;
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
    private double expectedAdmissions;
    private double recentDemand;
    private long offers;
    private long firstOffer;
    private long lastOffer;
    private double serviceNanos;
    private long lastCompletion;
    private int admissionLimit;
    private boolean congested;
    private boolean hadPressure;
    private boolean hardPressure;
    private boolean queueLow = true;
    private int healthyWindows;

    AdaptiveSampler(ShadowSettings settings, AdaptiveSampling options) {
        this(settings, options, null);
    }

    AdaptiveSampler(ShadowSettings settings, AdaptiveSampling options, AdaptiveSampling.Feedback feedback) {
        ceiling = settings.sampleRate();
        queueLimit = Math.max(1, settings.queueCapacity() - options.queueReserve());
        workers = settings.workers();
        timeoutNanos = settings.timeout().toNanos();
        admissionLimit = queueLimit;
        this.feedback = feedback;
        target = configured() ? feedback.maxRate() : 1;
    }

    boolean configured() { return feedback != null; }

    double probability(double ceiling) { return Math.min(ceiling, target); }

    void observe(long now, boolean pressure, Boolean error, double ceiling) {
        if (!configured()) {
            return;
        }
        advance(now, ceiling);
        hadPressure |= pressure;
        hardPressure |= pressure;
        if (error != null) {
            results++;
            if (error) {
                errors++;
            }
        }
    }

    void completed(long now, long durationNanos) {
        if (durationNanos > 0) {
            serviceNanos = serviceNanos == 0 ? durationNanos : serviceNanos * 0.875 + durationNanos * 0.125;
            lastCompletion = now;
        }
    }

    void offer(long now, int queued, int unstartedWorkers, double ceiling, double probability, double offeredTarget) {
        if (!configured()) {
            return;
        }
        advance(now, ceiling);
        if (serviceNanos > 0 && now - lastCompletion < 3 * HEALTH_INTERVAL) {
            // Avoid enqueuing work that the observed service time puts beyond its deadline.
            admissionLimit = Math.max(1, Math.min(queueLimit,
                    (int) (workers * (timeoutNanos / serviceNanos - 1) * 0.8)));
        } else {
            admissionLimit = queueLimit;
        }
        long occupied = Math.max(0L, (long) queued + reservations - unstartedWorkers);
        // Work that still fits before the deadline is a burst, not congestion.
        if (occupied >= admissionLimit) {
            if (!congested) {
                congested = true;
                adjust(now, ceiling, true);
            }
            hadPressure = true;
        } else if (occupied <= admissionLimit / 2) {
            congested = false;
        }
        queueLow &= occupied < admissionLimit;
        expectedAdmissions += offeredTarget / probability;
        recentDemand = recentDemand * decay(now - lastOffer) + 1 / probability;
        lastOffer = now;
        if (offers++ == 0) {
            firstOffer = now;
        }
    }

    private void advance(long now, double ceiling) {
        if (!windowOpen) {
            windowOpen = true;
            windowStarted = now;
        }
        long elapsed = now - windowStarted;
        if (elapsed >= HEALTH_INTERVAL || hadPressure && elapsed >= PRESSURE_INTERVAL) {
            adjust(now, ceiling, false);
        }
    }

    private void adjust(long now, double ceiling, boolean firstPressure) {
        double previous = target;
        long elapsed = now - windowStarted;
        double demandPerNano = demandPerNano(now);
        // Estimate the fraction of offered work the workers can complete before the queue grows.
        double capacity = serviceNanos > 0 && now - lastCompletion < HEALTH_INTERVAL && demandPerNano > 0
                ? workers / (serviceNanos * demandPerNano) : 0;
        boolean overloaded = firstPressure || hadPressure;
        boolean errorPressure = results > 0 && (double) errors / results > feedback.targetErrorRate();
        if (overloaded || errorPressure) {
            healthyWindows = 0;
            if (!firstPressure || elapsed >= PRESSURE_INTERVAL || !hadPressure) {
                double current = Math.min(previous, ceiling);
                double reduced;
                if (overloaded && !hardPressure && capacity > 0) {
                    reduced = Math.min(errorPressure ? current * 0.9 : current, capacity * 0.96);
                } else {
                    double factor = expectedAdmissions >= 8 && results > 0 && overloaded
                            ? Math.max(0.25, Math.min(0.9, 0.95 * (results - errors) / expectedAdmissions))
                            : 0.75;
                    reduced = current * factor;
                }
                target = Math.max(feedback.minRate(), reduced);
            }
        } else if (!queueLow || results == 0) {
            healthyWindows = 0;
        } else {
            boolean headroom = errors == 0 && results >= 8 && capacity >= feedback.maxRate() * 1.25;
            if (++healthyWindows >= (headroom ? 2 : 3)) {
                recover(previous, capacity, headroom);
                healthyWindows = 0;
            }
        }
        if (target < previous) {
            decreases++;
        } else if (target > previous) {
            increases++;
        }
        windowStarted = now;
        results = errors = 0;
        expectedAdmissions = 0;
        hadPressure = false;
        hardPressure = false;
        queueLow = true;
    }

    /** Averaging over about a second keeps one burst from looking like lasting demand. */
    private double demandPerNano(long now) {
        long observed = now - firstOffer;
        if (offers < 8 || observed < PRESSURE_INTERVAL) {
            return 0;
        }
        return recentDemand * decay(now - lastOffer) / (HEALTH_INTERVAL * (1 - decay(observed)));
    }

    private static double decay(long nanos) {
        return Math.exp(-(double) nanos / HEALTH_INTERVAL);
    }

    private void recover(double previous, double capacity, boolean headroom) {
        if (headroom) {
            target = Math.min(feedback.maxRate(), previous + feedback.maxRate() * 0.20);
        } else {
            double room = capacity > 0 ? capacity * 0.98 - previous : feedback.maxRate() - previous;
            if (room > (capacity > 0 ? feedback.maxRate() * 0.035 : 0)) {
                double step = capacity > 0 ? 0.12 : 0.08;
                target = Math.min(feedback.maxRate(), previous + Math.min(room,
                        Math.min(feedback.maxRate() * step, previous * 0.3)));
            }
        }
    }

    boolean reserve(int queued, int unstartedWorkers) {
        boolean accepted = (long) queued + reservations < (long) admissionLimit + unstartedWorkers;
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
