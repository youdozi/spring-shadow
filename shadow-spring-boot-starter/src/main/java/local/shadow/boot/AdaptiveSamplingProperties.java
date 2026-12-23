package local.shadow.boot;

import local.shadow.AdaptiveSampling;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("shadow.adaptive-sampling")
record AdaptiveSamplingProperties(@DefaultValue("false") boolean enabled,
                                  @DefaultValue("1") int queueReserve, Double minRate, Double maxRate,
                                  Double targetErrorRate) {
    AdaptiveSampling toSettings() {
        return new AdaptiveSampling(enabled, queueReserve);
    }

    AdaptiveSampling.Feedback toFeedback() {
        if (!enabled && minRate == null && maxRate == null && targetErrorRate == null) {
            return null;
        }
        return new AdaptiveSampling.Feedback(minRate == null ? 0.01 : minRate,
                maxRate == null ? 1.0 : maxRate, targetErrorRate == null ? 0.01 : targetErrorRate);
    }
}
