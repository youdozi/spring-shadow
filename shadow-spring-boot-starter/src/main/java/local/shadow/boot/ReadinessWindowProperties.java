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
        name("deployment", deployment);
        name("instance", instance);
        require(expectedInstances != null && !expectedInstances.isEmpty() && expectedInstances.size() <= 16,
                "expected-instances", expectedInstances, "1 to 16 instance names");
        expectedInstances.forEach(id -> name("expected-instances", id));
        require(expectedInstances.contains(instance), "expected-instances", expectedInstances,
                "a list that contains shadow.readiness-windows.instance=" + instance);
        require(backend == Backend.REDIS || expectedInstances.size() == 1, "expected-instances", expectedInstances,
                "only this instance with backend=" + backend + ", or backend=REDIS");
        require(operations != null && !operations.isEmpty() && operations.size() <= 16, "operations", operations,
                "1 to 16 operation IDs");
        operations.forEach(id -> require(ComparisonWindows.validOperation(id), "operations", id,
                "an operation ID of up to 256 letters, digits or _ $ . : # - that starts with a letter, digit, _ or $"
                        + " and is not " + ComparisonWindows.OTHER));
        require(window.compareTo(Duration.ofSeconds(1)) >= 0 && window.compareTo(Duration.ofHours(1)) <= 0,
                "window", window, "1s to 1h");
        require(!settlement.isNegative() && settlement.compareTo(window) <= 0, "settlement", settlement,
                "0s up to shadow.readiness-windows.window=" + window);
        require(refresh.compareTo(Duration.ofMillis(100)) >= 0 && refresh.compareTo(window) < 0, "refresh", refresh,
                "at least 100ms and shorter than shadow.readiness-windows.window=" + window);
        require(historyWindows >= 2 && historyWindows <= 60, "history-windows", historyWindows, "2 to 60");
        require(backend != Backend.FILE || historyDirectory != null, "history-directory", null,
                "a directory when backend=FILE");
        require(minimumValidComparisons >= 1, "minimum-valid-comparisons", minimumValidComparisons, "1 or more");
        require(minimumCoveragePercent > 0 && minimumCoveragePercent <= 100, "minimum-coverage-percent",
                minimumCoveragePercent, "above 0 and up to 100");
        require(minimumMatchPercent >= 0 && minimumMatchPercent <= 100, "minimum-match-percent", minimumMatchPercent,
                "0 to 100");
        require(maximumErrorPercent >= 0 && maximumErrorPercent <= 100, "maximum-error-percent", maximumErrorPercent,
                "0 to 100");
        require(maximumP95IncreasePercent >= -100 && Double.isFinite(maximumP95IncreasePercent),
                "maximum-p95-increase-percent", maximumP95IncreasePercent, "-100 or more");
        expectedInstances = Set.copyOf(expectedInstances);
        operations = Set.copyOf(operations);
    }

    private static void name(String key, String value) {
        require(ComparisonWindows.validName(value), key, value,
                "a name of up to 80 ASCII letters, digits or _ . : - that starts with a letter or digit");
    }

    private static void require(boolean valid, String key, Object value, String expected) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid shadow.readiness-windows." + key + "="
                    + (value == null ? "(not set)" : "'" + value + "'") + ". Expected " + expected + ".");
        }
    }

    CutoverReadiness.Criteria criteria() {
        return new CutoverReadiness.Criteria(minimumValidComparisons, minimumCoveragePercent, minimumMatchPercent,
                maximumErrorPercent, maximumP95IncreasePercent);
    }
}
