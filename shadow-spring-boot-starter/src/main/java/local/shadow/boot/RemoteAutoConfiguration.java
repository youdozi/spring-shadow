package local.shadow.boot;

import java.io.IOException;
import java.util.List;

import local.shadow.Shadow;
import local.shadow.boot.ShadowAutoConfiguration.ShadowMetrics;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotatedTypeMetadata;

@AutoConfiguration(after = ShadowAutoConfiguration.class)
@Conditional(RemoteAutoConfiguration.EnabledRemote.class)
@EnableConfigurationProperties(RemoteProperties.class)
public class RemoteAutoConfiguration {
    static final class EnabledRemote extends AllNestedConditions {
        EnabledRemote() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @Conditional(EnabledOrRuntimeSource.class)
        static class Enabled {}

        @ConditionalOnProperty(prefix = "shadow", name = "mode", havingValue = "REMOTE")
        static class RemoteMode {}
    }

    static class EnabledOrRuntimeSource implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Binder binder = Binder.get(context.getEnvironment());
            return binder.bind("shadow.enabled", Boolean.class).orElse(false)
                    || ShadowAutoConfiguration.runtimeControlEnabled(binder)
                    && binder.bind("shadow.role", RemoteProperties.Role.class).orElse(null) == RemoteProperties.Role.SOURCE;
        }
    }

    @Bean
    @Lazy(false)
    RemoteProperties.Role shadowRemoteRole(RemoteProperties properties) {
        if (properties.role() == null) {
            throw new IllegalArgumentException("Configure shadow.role=SOURCE or TARGET");
        }
        return properties.role();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "shadow", name = "contract-location")
    static class ContractConfiguration {
        @Bean
        ShadowContract shadowRemoteContractDefinition(RemoteProperties properties, ResourceLoader resources) {
            return ShadowContract.load(properties.contractLocation(), resources);
        }

        @Bean
        @ConditionalOnMissingBean
        RemoteContract shadowRemoteContract(ShadowContract definition) {
            return definition.remoteContract();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "SOURCE")
    @EnableConfigurationProperties(RemoteCircuitBreaker.Settings.class)
    static class SourceConfiguration {
        @Bean(destroyMethod = "close")
        RemoteSource shadowRemoteSource(RemoteProperties properties, ShadowProperties settings, Shadow shadow,
                                        ResourceLoader resources, HierarchicalBeanFactory beans, ShadowStepAdvisor advisor,
                                        RemoteCircuitBreaker.Settings breaker, ObjectProvider<ShadowMetrics> metrics,
                                        ExternalHttp externalHttp, ObjectProvider<ShadowContract> contract) {
            return new RemoteSource(properties, settings, shadow,
                    contract.getIfAvailable(() -> ShadowContract.load(properties.contractLocation(), resources)),
                    resources.getClassLoader(), beans, advisor.recorder(), breaker, metrics.getIfAvailable(), externalHttp);
        }
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "TARGET")
    RemoteTarget shadowRemoteTarget(RemoteProperties properties, ShadowProperties settings, Shadow shadow,
                                    List<RemoteTargetOperation<?, ?>> operations, ObjectProvider<ShadowMetrics> metrics,
                                    ResourceLoader resources, HierarchicalBeanFactory beans, ShadowStepAdvisor advisor,
                                    ExternalHttp externalHttp, ObjectProvider<ShadowContract> contract)
            throws IOException {
        return new RemoteTarget(properties, settings, shadow, operations, metrics.getIfAvailable(),
                contract.getIfAvailable(() -> ShadowContract.load(properties.contractLocation(), resources)),
                resources.getClassLoader(), beans,
                advisor.recorder(), externalHttp);
    }
}
