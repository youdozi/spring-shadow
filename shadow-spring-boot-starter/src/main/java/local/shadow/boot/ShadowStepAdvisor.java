package local.shadow.boot;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import local.shadow.Shadow;
import local.shadow.ShadowStep;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.ProxyMethodInvocation;
import org.springframework.aop.config.AopConfigUtils;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.StaticMethodMatcherPointcutAdvisor;
import org.springframework.aop.target.SingletonTargetSource;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.ImportBeanDefinitionRegistrar;
import org.springframework.context.annotation.Role;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.core.type.AnnotationMetadata;
import org.springframework.util.ClassUtils;

final class ShadowStepAdvisor extends StaticMethodMatcherPointcutAdvisor {
    private static final ClassValue<ConcurrentMap<Method, StepMethod>> STEPS = new ClassValue<>() {
        @Override
        protected ConcurrentMap<Method, StepMethod> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private final Shadow.StepRecorder recorder = new Shadow.StepRecorder();

    ShadowStepAdvisor() {
        setAdvice((MethodInterceptor) invocation -> {
            Class<?> targetClass = ClassUtils.getUserClass(AopUtils.getTargetClass(invocation.getThis()));
            StepMethod step = stepMethod(invocation.getMethod(), targetClass);
            Object proxy = invocation instanceof ProxyMethodInvocation springInvocation ? springInvocation.getProxy() : null;
            return step.annotation() == null ? invocation.proceed()
                    : recorder.record(step.annotation(), targetClass, step.method(),
                            singletonTarget(proxy) == invocation.getThis() ? proxy : null, invocation::proceed);
        });
    }

    static Object singletonTarget(Object proxy) {
        if (proxy instanceof Advised advised && advised.getTargetSource() instanceof SingletonTargetSource source
                && !AopUtils.isAopProxy(source.getTarget())) {
            return source.getTarget();
        }
        return null;
    }

    Shadow.StepRecorder recorder() {
        return recorder;
    }

    @Override
    public boolean matches(Method method, Class<?> targetClass) {
        int modifiers = method.getModifiers();
        return Modifier.isPublic(modifiers) && !Modifier.isStatic(modifiers)
                && stepMethod(method, targetClass).annotation() != null;
    }

    private static StepMethod stepMethod(Method method, Class<?> targetClass) {
        return STEPS.get(targetClass).computeIfAbsent(method, called -> {
            Method target = AopUtils.getMostSpecificMethod(called, targetClass);
            return new StepMethod(target, AnnotatedElementUtils.findMergedAnnotation(target, ShadowStep.class));
        });
    }

    private record StepMethod(Method method, ShadowStep annotation) {
    }

    @Configuration(proxyBeanMethods = false)
    @Conditional(Enabled.class)
    @Import(ProxyRegistrar.class)
    static class ProxyConfiguration {
        @Bean
        @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
        static ShadowStepAdvisor shadowStepAdvisor() {
            return new ShadowStepAdvisor();
        }
    }

    private static class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var binder = Binder.get(context.getEnvironment());
            return ShadowAutoConfiguration.runtimeControlEnabled(binder)
                    || binder.bind("shadow.enabled", Boolean.class).orElse(false);
        }
    }

    static class ProxyRegistrar implements ImportBeanDefinitionRegistrar {
        @Override
        public void registerBeanDefinitions(AnnotationMetadata metadata, BeanDefinitionRegistry registry) {
            AopConfigUtils.registerAutoProxyCreatorIfNecessary(registry);
        }
    }
}
