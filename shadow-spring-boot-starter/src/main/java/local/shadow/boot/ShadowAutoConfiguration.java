package local.shadow.boot;

import java.util.HashMap;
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
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Role;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotatedTypeMetadata;

@AutoConfiguration
@EnableConfigurationProperties({ShadowProperties.class, RemoteProperties.class, AdaptiveSamplingProperties.class,
        HtmlReportProperties.class, CandidateProtectionProperties.class, ExternalReplayProperties.class,
        DifferenceProperties.class, ComparisonProperties.class})
@Import({ShadowStepAdvisor.ProxyConfiguration.class, ShadowAutoConfiguration.LocalMethodConfiguration.class})
public class ShadowAutoConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(ShadowAutoConfiguration.class);

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "shadow", name = "mode", havingValue = "LOCAL", matchIfMissing = true)
    @Conditional(LocalMethodsEnabled.class)
    @Import(ShadowStepAdvisor.ProxyRegistrar.class)
    static class LocalMethodConfiguration {
        @Bean
        @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
        static ShadowMethodAdvisor shadowMethodAdvisor(ObjectProvider<Shadow> shadow) {
            return new ShadowMethodAdvisor(shadow);
        }
    }

    static class LocalMethodsEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var binder = Binder.get(context.getEnvironment());
            return runtimeControlEnabled(binder) || binder.bind("shadow.enabled", Boolean.class).orElse(true);
        }
    }

    static boolean runtimeControlEnabled(Binder binder) {
        return binder.bind("shadow.runtime-control.enabled", Boolean.class).orElse(false);
    }

    @Bean
    @ConditionalOnMissingBean
    ValueComparator shadowValueComparator(DifferenceProperties differences, ComparisonProperties comparison) {
        return new RecordValueComparator(differences, comparison.comparator());
    }

    @Bean
    @ConditionalOnMissingBean(ReportCollector.class)
    ReportCollector.WithRules shadowReportCollector() {
        return (report, differences, appliedRules) -> {
            LOG.info(
                    "shadow status={} valueCompared={} valueExcluded={} mismatches={} timeCompared={} timeExcluded={} regressions={} requiredStepGaps={} stepBindingMismatches={} externalReplay={} differences={}",
                    report.status(), report.valueCounts().comparable(), report.valueCounts().excluded(),
                    count(report, Verdict.MISMATCH), report.timeCounts().comparable(), report.timeCounts().excluded(),
                    count(report, Verdict.REGRESSION), report.requiredStepGaps().size(), report.stepBindingMismatches().size(),
                    report.externalReplay(), differences);
            if (!appliedRules.isEmpty()) {
                LOG.info("shadow appliedRules={}", appliedRules);
            }
        };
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
                                           ObjectProvider<ShadowStepAdvisor> advisor, Environment environment) {
        boolean configured = settings.enabled() || runtimeControlEnabled(Binder.get(environment));
        String location = configured && properties.mode() == RemoteProperties.ExecutionMode.LOCAL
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
                  CandidateProtectionProperties protection, ExternalReplayProperties replay, Environment environment,
                  AutoConfiguredShadow own) {
        boolean local = remote.mode() == RemoteProperties.ExecutionMode.LOCAL;
        ShadowMetrics metrics = meters.getIfAvailable();
        HtmlReportObserver observer = htmlReport.getIfAvailable();
        ReportCollector reporting = metrics == null && observer == null ? collector
                : (ReportCollector.WithRules) (report, differences, appliedRules) -> {
                    try {
                        try {
                            if (metrics != null) {
                                metrics.collect(report);
                            }
                        } finally {
                            collector.collect(report, differences, appliedRules);
                        }
                    } finally {
                        if (observer != null) {
                            observer.collect(report, differences, appliedRules);
                        }
                    }
                };
        OpenTelemetry api = tracing ? telemetry.getIfUnique() : null;
        var localCircuits = new HashMap<String, RemoteCircuitBreaker>();
        var binder = Binder.get(environment);
        if (local && binder.bind("shadow.circuit-breaker.local-operations", Bindable.listOf(String.class)).isBound()) {
            var breaker = binder.bind("shadow.circuit-breaker", RemoteCircuitBreaker.Settings.class).get();
            if (breaker.enabled()) {
                for (String operation : breaker.localOperations()) {
                    localCircuits.put(operation, new RemoteCircuitBreaker(breaker, System::nanoTime));
                }
            }
        }
        var settings = properties.toSettings();
        boolean annotationsByDefault = !binder.bind("shadow.enabled", Boolean.class).isBound();
        var feedback = adaptive.toFeedback();
        if (binder.bind("shadow.diagnostics.enabled", Boolean.class).orElse(false)) {
            double ceiling = adaptive.enabled() && feedback != null
                    ? Math.min(settings.sampleRate(), feedback.maxRate()) : settings.sampleRate();
            LOG.info("Shadow settings mode={} enabled={} annotationComparisons={} sampleCeiling={} adaptive={} workers={} queueCapacity={} "
                            + "timeout={} reportCapacity={} reportCaptureCapacity={} reportDrainTimeout={}",
                    remote.mode(), settings.enabled(), local && (settings.enabled() || annotationsByDefault), ceiling, adaptive.enabled(), settings.workers(),
                    settings.queueCapacity(), settings.timeout(), settings.reportCapacity(), settings.reportCaptureCapacity(),
                    settings.reportDrainTimeout());
        }
        Shadow shadow = new Shadow(settings, comparator, reporting, local,
                contract.configured() ? contract : null, adaptive.toSettings(),
                api == null ? null : new ShadowTelemetry(api), protection.blocked(), replay.settings(),
                annotationsByDefault, localCircuits, feedback);
        if (metrics != null) {
            metrics.bind(shadow);
            localCircuits.forEach(metrics::bindLocalCircuit);
        }
        own.engine = shadow;
        return shadow;
    }

    /** Tells the engine built here apart from one an application registers. */
    static final class AutoConfiguredShadow {
        private volatile Shadow engine;
    }

    @Bean
    static AutoConfiguredShadow autoConfiguredShadow() {
        return new AutoConfiguredShadow();
    }

    @Bean
    static BeanPostProcessor shadowCandidateProtectionCheck(ObjectProvider<CandidateProtectionProperties> protection,
                                                             ObjectProvider<ExternalReplayProperties> replay,
                                                             ObjectProvider<AutoConfiguredShadow> own) {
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
                if (bean instanceof Shadow && bean != own.getObject().engine) {
                    LOG.warn("Bean '{}' replaces the auto-configured Shadow. Metrics, HTML reports, the LOCAL contract and "
                            + "circuit breakers are not connected to it. Replacing the Shadow bean is deprecated since "
                            + "0.10.0 and keeps working in 1.x; use shadow.* settings with ValueComparator and "
                            + "ReportCollector beans instead.", name);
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

        default void bindLocalCircuit(String operation, RemoteCircuitBreaker circuit) {
        }

        default void bindTargetReplays(ReplayStore replays) {
        }
    }
}
