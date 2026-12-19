package local.shadow;

import java.util.List;

@FunctionalInterface
public interface ReportCollector {
    void collect(Report report) throws Exception;

    default void collect(Report report, List<Report.FieldChange> differences) throws Exception {
        collect(report);
    }

    /** Receives both the ordinary report and any sanitized final-value differences. */
    @FunctionalInterface
    interface Detailed extends ReportCollector {
        @Override
        void collect(Report report, List<Report.FieldChange> differences) throws Exception;

        @Override
        default void collect(Report report) throws Exception {
            collect(report, List.of());
        }
    }
}
