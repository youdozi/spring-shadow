package local.shadow.boot;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import local.shadow.ComparisonRules;
import local.shadow.HtmlValidationReport;
import local.shadow.Report;
import local.shadow.Shadow;

public final class HtmlReportObserver {
    private final HtmlValidationReport collector;

    HtmlReportObserver(HtmlValidationReport collector) {
        this.collector = collector;
    }

    void collect(Report report, List<Report.FieldChange> differences, List<ComparisonRules.Applied> appliedRules) {
        collector.collect(report, differences, appliedRules);
    }

    /** Call on an administrative or batch thread after the comparison workload has settled. */
    public HtmlValidationReport.Decision write(Path output, Shadow shadow) throws IOException {
        return collector.write(output, shadow);
    }
    /** Writes aggregate JSON on an administrative or batch thread after the workload has settled. */
    public HtmlValidationReport.Decision writeJson(Path output, Shadow shadow) throws IOException {
        return collector.writeJson(output, shadow);
    }

    /** Serve this complete text as one Prometheus scrape response on an administrative endpoint. */
    public String prometheusSnapshot() {
        return collector.prometheusSnapshot();
    }
}

