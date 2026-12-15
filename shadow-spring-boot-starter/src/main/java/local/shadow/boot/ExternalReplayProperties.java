package local.shadow.boot;

import java.time.Duration;

import local.shadow.ExternalReplay;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "shadow.external-replay", ignoreUnknownFields = false)
record ExternalReplayProperties(boolean enabled, boolean remoteEnabled,
                                @DefaultValue("16") int maxRecords, @DefaultValue("4096") int maxBytes,
                                @DefaultValue("30s") Duration maxRecordingAge) {
    ExternalReplayProperties {
        if (remoteEnabled && !enabled) {
            throw new IllegalArgumentException("External remote replay requires external replay");
        }
    }

    ExternalReplay.Settings settings() {
        return enabled ? new ExternalReplay.Settings(maxRecords, maxBytes, remoteEnabled, maxRecordingAge) : null;
    }
}
