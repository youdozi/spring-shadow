package local.shadow.boot;

import java.util.Map;

import local.shadow.HtmlValidationReport;
import local.shadow.CutoverReadiness;
import local.shadow.Mode;
import local.shadow.QualityGate;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("shadow.html-report")
record HtmlReportProperties(@DefaultValue("Shadow") String work, @DefaultValue("unspecified") String baselineVersion,
                            @DefaultValue("unspecified") String candidateVersion, @DefaultValue("10000") int timingCapacity,
                            @DefaultValue("BOTH") Mode finalMode, Map<String, Mode> steps,
                            @DefaultValue("30") int minimumSamples, @DefaultValue("100") double minimumMatchPercent,
                            @DefaultValue("0") double maximumRegressionPercent,
                            @DefaultValue("0") double minimumFinalP95ImprovementPercent,
                            @DefaultValue Gate qualityGate, @DefaultValue Readiness readiness) {
    record Gate(boolean enabled, @DefaultValue("30") long minimumValidComparisons,
                @DefaultValue("100") double minimumMatchPercent, @DefaultValue("0") double maximumErrorPercent,
                @DefaultValue("0") double maximumP95IncreasePercent, @DefaultValue("0") double maximumMissingPercent) {
        QualityGate.Criteria criteria() {
            return enabled ? new QualityGate.Criteria(minimumValidComparisons, minimumMatchPercent,
                    maximumErrorPercent, maximumP95IncreasePercent, maximumMissingPercent) : null;
        }
    }

    record Readiness(boolean enabled, @DefaultValue("100") long minimumValidComparisons,
                     @DefaultValue("100") double minimumCoveragePercent, @DefaultValue("100") double minimumMatchPercent,
                     @DefaultValue("0") double maximumErrorPercent,
                     @DefaultValue("0") double maximumP95IncreasePercent) {
        CutoverReadiness.Criteria criteria() {
            return enabled ? new CutoverReadiness.Criteria(minimumValidComparisons, minimumCoveragePercent,
                    minimumMatchPercent, maximumErrorPercent, maximumP95IncreasePercent) : null;
        }
    }

    HtmlValidationReport collector(String mode) {
        return new HtmlValidationReport(work, baselineVersion, candidateVersion, mode,
                new HtmlValidationReport.Criteria(minimumSamples, minimumMatchPercent, maximumRegressionPercent,
                        minimumFinalP95ImprovementPercent), timingCapacity, finalMode, steps == null ? Map.of() : steps,
                qualityGate.criteria(), readiness.criteria());
    }
}
