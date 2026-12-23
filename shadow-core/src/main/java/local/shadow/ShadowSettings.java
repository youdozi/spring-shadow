package local.shadow;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

public record ShadowSettings(boolean enabled, double sampleRate, Duration timeout, int workers, int queueCapacity,
                             int maxMeasuredSteps, Policy finalPolicy, Map<String, Policy> steps,
                             int reportCapacity, Duration reportDrainTimeout, int reportCaptureCapacity,
                             boolean dynamicReportAllocation) {
    public ShadowSettings(boolean enabled, double sampleRate, Duration timeout, int workers, int queueCapacity,
                          int maxMeasuredSteps, Policy finalPolicy, Map<String, Policy> steps,
                          int reportCapacity, Duration reportDrainTimeout, int reportCaptureCapacity) {
        this(enabled, sampleRate, timeout, workers, queueCapacity, maxMeasuredSteps, finalPolicy, steps,
                reportCapacity, reportDrainTimeout, reportCaptureCapacity, false);
    }

    public ShadowSettings(boolean enabled, double sampleRate, Duration timeout, int workers, int queueCapacity,
                          int maxMeasuredSteps, Policy finalPolicy, Map<String, Policy> steps,
                          int reportCapacity, Duration reportDrainTimeout) {
        this(enabled, sampleRate, timeout, workers, queueCapacity, maxMeasuredSteps, finalPolicy, steps,
                reportCapacity, reportDrainTimeout, 0);
    }
    public ShadowSettings(boolean enabled, double sampleRate, Duration timeout, int workers, int queueCapacity,
                          int maxMeasuredSteps, Policy finalPolicy, Map<String, Policy> steps) {
        this(enabled, sampleRate, timeout, workers, queueCapacity, maxMeasuredSteps, finalPolicy, steps,
                defaultReportCapacity(queueCapacity), Duration.ofSeconds(5));
    }

    public static int defaultReportCapacity(int queueCapacity) {
        return Math.addExact(Math.max(16, queueCapacity), 65);
    }

    public ShadowSettings {
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(finalPolicy, "finalPolicy");
        steps = Map.copyOf(steps);
        Objects.requireNonNull(reportDrainTimeout, "reportDrainTimeout");
        if (!(sampleRate >= 0 && sampleRate <= 1)) {
            throw new IllegalArgumentException("Set shadow.sample-rate between 0 and 1, not " + sampleRate);
        }
        if (timeout.isZero() || timeout.isNegative() || reportDrainTimeout.isNegative()) {
            throw new IllegalArgumentException("Set shadow.timeout above zero and shadow.report-drain-timeout "
                    + "at or above zero, using a duration such as 250ms, not " + timeout + " and " + reportDrainTimeout);
        }
        if (workers < 1 || queueCapacity < 1 || maxMeasuredSteps < 1 || reportCapacity < 1) {
            throw new IllegalArgumentException("Set shadow.workers, shadow.queue-capacity, shadow.max-measured-steps "
                    + "and shadow.report-capacity to positive integers, not " + workers + ", " + queueCapacity + ", "
                    + maxMeasuredSteps + " and " + reportCapacity);
        }
        if (reportCaptureCapacity < 0 || dynamicReportAllocation && reportCaptureCapacity == 0
                || reportCaptureCapacity > Integer.MAX_VALUE - reportCapacity) {
            throw new IllegalArgumentException("Set shadow.report-capture-capacity to a nonnegative integer "
                    + "(positive with shadow.dynamic-report-allocation) and keep total report capacity within int range");
        }
        try {
            timeout.toNanos();
            reportDrainTimeout.toNanos();
        } catch (ArithmeticException failure) {
            throw new IllegalArgumentException("Reduce shadow.timeout or shadow.report-drain-timeout to a duration "
                    + "that fits in nanoseconds", failure);
        }
    }
}
