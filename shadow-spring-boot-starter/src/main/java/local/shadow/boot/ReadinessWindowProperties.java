package local.shadow.boot;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;

import local.shadow.ComparisonWindows;
import local.shadow.CutoverReadiness;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("shadow.readiness-windows")
record ReadinessWindowProperties(String deployment, String instance, Set<String> expectedInstances, Set<String> operations,
        @DefaultValue("MEMORY") Backend backend, Path historyDirectory,
        @DefaultValue("1m") Duration window, @DefaultValue("5s") Duration settlement,
        @DefaultValue("1s") Duration refresh, @DefaultValue("10") int historyWindows,
        @DefaultValue("100") long minimumValidComparisons, @DefaultValue("95") double minimumCoveragePercent,
        @DefaultValue("100") double minimumMatchPercent, @DefaultValue("0") double maximumErrorPercent,
        @DefaultValue("0") double maximumP95IncreasePercent) {
    enum Backend { MEMORY, FILE, REDIS }

    ReadinessWindowProperties {
        if (!ComparisonWindows.validName(deployment) || !ComparisonWindows.validName(instance)
                || expectedInstances == null || !expectedInstances.contains(instance) || expectedInstances.size() > 16
                || expectedInstances.stream().anyMatch(id -> !ComparisonWindows.validName(id))
                || operations == null || historyWindows < 2 || historyWindows > 60
                || refresh.toMillis() < 100 || refresh.compareTo(window) >= 0
                || backend != Backend.REDIS && expectedInstances.size() != 1
                || backend == Backend.FILE && historyDirectory == null) {
            throw new IllegalArgumentException("Invalid shadow.readiness-windows settings");
        }
        expectedInstances = Set.copyOf(expectedInstances);
        operations = Set.copyOf(operations);
    }

    CutoverReadiness.Criteria criteria() {
        return new CutoverReadiness.Criteria(minimumValidComparisons, minimumCoveragePercent, minimumMatchPercent,
                maximumErrorPercent, maximumP95IncreasePercent);
    }
}
