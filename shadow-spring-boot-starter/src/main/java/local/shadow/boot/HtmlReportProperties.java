package local.shadow.boot;

import java.util.Map;

import local.shadow.HtmlValidationReport;
import local.shadow.Mode;
import local.shadow.QualityGate;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("shadow.html-report")
record HtmlReportProperties(@DefaultValue("Shadow") String work, @DefaultValue("미지정") String baselineVersion,
                            @DefaultValue("미지정") String candidateVersion, @DefaultValue("10000") int timingCapacity,
                            @DefaultValue("BOTH") Mode finalMode, Map<String, Mode> steps,
                            @DefaultValue("30") int minimumSamples, @DefaultValue("100") double minimumMatchPercent,
                            @DefaultValue("0") double maximumRegressionPercent,
                            @DefaultValue("0") double minimumFinalP95ImprovementPercent,
                            @DefaultValue Gate qualityGate) {
    record Gate(boolean enabled, @DefaultValue("30") long minimumValidComparisons,
                @DefaultValue("100") double minimumMatchPercent, @DefaultValue("0") double maximumErrorPercent,
                @DefaultValue("0") double maximumP95IncreasePercent, @DefaultValue("0") double maximumMissingPercent) {
        QualityGate.Criteria criteria() {
            return enabled ? new QualityGate.Criteria(minimumValidComparisons, minimumMatchPercent,
                    maximumErrorPercent, maximumP95IncreasePercent, maximumMissingPercent) : null;
        }
    }

    HtmlValidationReport collector(String mode) {
        return new HtmlValidationReport(work, baselineVersion, candidateVersion, mode,
                new HtmlValidationReport.Criteria(minimumSamples, minimumMatchPercent, maximumRegressionPercent,
                        minimumFinalP95ImprovementPercent), timingCapacity, finalMode, steps == null ? Map.of() : steps,
                qualityGate.criteria());
    }
}
