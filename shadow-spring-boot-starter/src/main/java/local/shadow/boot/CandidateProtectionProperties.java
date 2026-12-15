package local.shadow.boot;

import java.util.Set;

import local.shadow.CandidateExecution.Boundary;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "shadow.candidate-protection", ignoreUnknownFields = false)
record CandidateProtectionProperties(Set<Boundary> blocked) {
    CandidateProtectionProperties {
        blocked = blocked == null ? Set.of() : Set.copyOf(blocked);
    }
}
