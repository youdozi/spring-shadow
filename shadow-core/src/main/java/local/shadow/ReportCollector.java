package local.shadow;

@FunctionalInterface
public interface ReportCollector {
    void collect(Report report) throws Exception;
}
