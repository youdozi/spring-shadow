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
        if (!(sampleRate >= 0 && sampleRate <= 1) || timeout.toNanos() <= 0
                || workers < 1 || queueCapacity < 1 || maxMeasuredSteps < 1
                || reportCapacity < 1 || reportCaptureCapacity < 0
                || dynamicReportAllocation && reportCaptureCapacity == 0
                || reportCaptureCapacity > Integer.MAX_VALUE - reportCapacity || reportDrainTimeout.toNanos() < 0) {
            throw new IllegalArgumentException("Invalid shadow execution limits or sample rate");
        }
    }
}
