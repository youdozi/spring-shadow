package local.shadow.boot;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Stream;

import io.opentelemetry.api.OpenTelemetry;
import local.shadow.CandidateExecution;
import local.shadow.HtmlValidationReport;
import local.shadow.RemoteTrace;
import local.shadow.Report;
import local.shadow.Report.Check;
import local.shadow.Report.Verdict;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowTelemetry;
import local.shadow.ValueComparator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.io.ResourceLoader;

@AutoConfiguration
@EnableConfigurationProperties({ShadowProperties.class, RemoteProperties.class, AdaptiveSamplingProperties.class,
        HtmlReportProperties.class, CandidateProtectionProperties.class, ExternalReplayProperties.class})
@Import(ShadowStepAdvisor.ProxyConfiguration.class)
public class ShadowAutoConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(ShadowAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    ValueComparator shadowValueComparator() {
        return ValueComparator.DEEP_EQUALS;
    }

    @Bean
    @ConditionalOnMissingBean
    ReportCollector shadowReportCollector() {
        return report -> LOG.info(
                "shadow status={} valueCompared={} valueExcluded={} mismatches={} timeCompared={} timeExcluded={} regressions={} requiredStepGaps={} stepBindingMismatches={} externalReplay={}",
                report.status(), report.valueCounts().comparable(), report.valueCounts().excluded(),
                count(report, Verdict.MISMATCH), report.timeCounts().comparable(), report.timeCounts().excluded(),
                count(report, Verdict.REGRESSION), report.requiredStepGaps().size(), report.stepBindingMismatches().size(),
                report.externalReplay());
    }

    @Bean(destroyMethod = "close")
    ExternalHttp shadowExternalHttp(ExternalReplayProperties replay, RemoteProperties remote,
                                    ObjectProvider<ExternalHttp.Registration> registrations) {
        if (replay.remoteEnabled() && remote.mode() != RemoteProperties.ExecutionMode.REMOTE) {
            throw new IllegalArgumentException("External remote replay requires REMOTE mode");
        }
        List<ExternalHttp.Registration> rules = registrations.orderedStream().toList();
        return new ExternalHttp(replay.settings(), rules);
    }

    @Bean
    @ConditionalOnProperty(prefix = "shadow.html-report", name = "enabled", havingValue = "true")
    HtmlReportObserver shadowHtmlReportObserver(HtmlReportProperties properties, RemoteProperties remote) {
        return new HtmlReportObserver(properties.collector(remote.mode().name()));
    }

    @Bean
    @Lazy(false)
    LocalShadowContract localShadowContract(ShadowProperties settings, RemoteProperties properties,
                                           ResourceLoader resources, HierarchicalBeanFactory beans,
                                           ObjectProvider<ShadowStepAdvisor> advisor) {
        String location = settings.enabled() && properties.mode() == RemoteProperties.ExecutionMode.LOCAL
                ? properties.contractLocation() : null;
        return new LocalShadowContract(ShadowContract.load(location, resources), resources.getClassLoader(), beans, advisor);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    Shadow shadow(ShadowProperties properties, AdaptiveSamplingProperties adaptive, ValueComparator comparator,
                  ReportCollector collector,
                  ObjectProvider<ShadowMetrics> meters, RemoteProperties remote, LocalShadowContract contract,
                  ObjectProvider<HtmlReportObserver> htmlReport,
                  ObjectProvider<OpenTelemetry> telemetry, @Value("${shadow.tracing.enabled:false}") boolean tracing,
                  CandidateProtectionProperties protection, ExternalReplayProperties replay) {
        boolean local = remote.mode() == RemoteProperties.ExecutionMode.LOCAL;
        ShadowMetrics metrics = meters.getIfAvailable();
        ReportCollector reporting = metrics == null ? collector : report -> {
            try {
                metrics.collect(report);
            } finally {
                collector.collect(report);
            }
        };
        HtmlReportObserver observer = htmlReport.getIfAvailable();
        ReportCollector reportingWithHtml = observer == null ? reporting : report -> {
            try {
                reporting.collect(report);
            } finally {
                observer.collect(report);
            }
        };
        OpenTelemetry api = tracing ? telemetry.getIfUnique() : null;
        Shadow shadow = new Shadow(properties.toSettings(), comparator, reportingWithHtml, local,
                contract.configured() ? contract : null, adaptive.toSettings(),
                api == null ? null : new ShadowTelemetry(api), protection.blocked(), replay.settings());
        if (metrics != null) {
            metrics.bind(shadow);
        }
        return shadow;
    }

    @Bean
    static BeanPostProcessor shadowCandidateProtectionCheck(ObjectProvider<CandidateProtectionProperties> protection,
                                                             ObjectProvider<ExternalReplayProperties> replay) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String name) {
                if (bean instanceof Shadow shadow
                        && !shadow.blockedCandidateBoundaries().containsAll(protection.getObject().blocked())) {
                    throw new IllegalStateException("Custom Shadow does not enforce shadow.candidate-protection.blocked");
                }
                if (bean instanceof Shadow shadow && !Objects.equals(shadow.externalReplaySettings(),
                        replay.getObject().settings())) {
                    throw new IllegalStateException("Custom Shadow does not enforce shadow.external-replay settings");
                }
                return bean;
            }
        };
    }

    private static long count(Report report, Verdict verdict) {
        Stream<Check> checks = report.steps().stream();
        if (report.finalCheck() != null) {
            checks = Stream.concat(Stream.of(report.finalCheck()), checks);
        }
        return checks.filter(check -> check.value() == verdict || check.time() == verdict).count();
    }

    interface ShadowMetrics {
        void collect(Report report);

        void bind(Shadow shadow);

        void capture(RemoteTrace trace);

        default void externalReplayCapture() {
        }

        default void candidateBlocked(CandidateExecution.Boundary boundary) {
        }

        default void bindRemoteAttempts(String operation, LongAdder attempts) {
        }

        default void bindRemoteCircuit(String operation, RemoteCircuitBreaker circuit) {
        }

        default void bindTargetReplays(ReplayStore replays) {
        }
    }
}
