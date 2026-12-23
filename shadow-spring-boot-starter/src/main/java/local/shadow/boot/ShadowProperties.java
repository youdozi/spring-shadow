package local.shadow.boot;

import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

import local.shadow.Internal;
import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.ShadowSettings;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("shadow")
@Internal
public record ShadowProperties(@DefaultValue("false") boolean enabled,
                               @DefaultValue("1.0") double sampleRate,
                               @DefaultValue("250ms") Duration timeout,
                               @DefaultValue("2") int workers,
                               @DefaultValue("32") int queueCapacity,
                               @DefaultValue("1024") int maxMeasuredSteps,
                               @DefaultValue BindingPolicy finalCheck,
                               Map<String, BindingPolicy> steps,
                               Integer reportCapacity,
                               @DefaultValue("5s") Duration reportDrainTimeout,
                               @DefaultValue("0") int reportCaptureCapacity,
                               @DefaultValue("false") boolean dynamicReportAllocation) {
    @ConstructorBinding
    public ShadowProperties {}

    public ShadowProperties(boolean enabled, double sampleRate, Duration timeout, int workers, int queueCapacity,
                            int maxMeasuredSteps, BindingPolicy finalCheck, Map<String, BindingPolicy> steps,
                            Integer reportCapacity, Duration reportDrainTimeout, int reportCaptureCapacity) {
        this(enabled, sampleRate, timeout, workers, queueCapacity, maxMeasuredSteps, finalCheck, steps,
                reportCapacity, reportDrainTimeout, reportCaptureCapacity, false);
    }

    public ShadowProperties(boolean enabled, double sampleRate, Duration timeout, int workers, int queueCapacity,
                            int maxMeasuredSteps, BindingPolicy finalCheck, Map<String, BindingPolicy> steps,
                            Integer reportCapacity, Duration reportDrainTimeout) {
        this(enabled, sampleRate, timeout, workers, queueCapacity, maxMeasuredSteps, finalCheck, steps,
                reportCapacity, reportDrainTimeout, 0);
    }

    @Internal
    public record BindingPolicy(@DefaultValue("VALUE") Mode mode,
                                @DefaultValue("1ms") Duration absoluteTolerance,
                                @DefaultValue("0.20") double relativeTolerance) {
        Policy toPolicy() {
            return new Policy(mode, absoluteTolerance, relativeTolerance);
        }
    }

    ShadowSettings toSettings() {
        Map<String, Policy> policies = steps == null ? Map.of() : steps.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> entry.getValue().toPolicy()));
        return new ShadowSettings(enabled, sampleRate, timeout, workers, queueCapacity, maxMeasuredSteps,
                finalCheck.toPolicy(), policies, reportCapacity == null
                ? ShadowSettings.defaultReportCapacity(queueCapacity) : reportCapacity, reportDrainTimeout,
                reportCaptureCapacity, dynamicReportAllocation);
    }
}
