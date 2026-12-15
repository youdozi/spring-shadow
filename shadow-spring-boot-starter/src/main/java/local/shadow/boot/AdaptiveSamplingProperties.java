package local.shadow.boot;

import local.shadow.AdaptiveSampling;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("shadow.adaptive-sampling")
record AdaptiveSamplingProperties(@DefaultValue("false") boolean enabled,
                                  @DefaultValue("1") int queueReserve) {
    AdaptiveSampling toSettings() {
        return new AdaptiveSampling(enabled, queueReserve);
    }
}
