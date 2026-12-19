package local.shadow.boot;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Future;
import java.util.stream.BaseStream;

import local.shadow.CandidateExecution;
import local.shadow.Shadow;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.ProxyMethodInvocation;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.StaticMethodMatcherPointcutAdvisor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ClassUtils;

final class ShadowMethodAdvisor extends StaticMethodMatcherPointcutAdvisor {
    private static final ClassValue<ConcurrentMap<Method, Binding>> BINDINGS = new ClassValue<>() {
        @Override
        protected ConcurrentMap<Method, Binding> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    ShadowMethodAdvisor(ObjectProvider<Shadow> engine) {
        setAdvice((MethodInterceptor) invocation -> {
            if (CandidateExecution.currentMode() != null) {
                return invocation.proceed();
            }
            var springInvocation = (ProxyMethodInvocation) invocation;
            var proxy = springInvocation.getProxy();
            var targetClass = ClassUtils.getUserClass(AopUtils.getTargetClass(invocation.getThis()));
            var binding = binding(invocation.getMethod(), targetClass);
            Method candidate = invocableCandidate(binding.candidate(), proxy.getClass());
            try {
                return engine.getObject().compareAnnotated(binding.operation(), invocation.getArguments().clone(),
                        (arguments, trace) -> invoke(invocation::proceed),
                        (arguments, trace) -> invoke(() -> AopUtils.invokeJoinpointUsingReflection(proxy, candidate, arguments)));
            } catch (InvocationFailure failure) {
                throw failure.getCause();
            }
        });
    }

    @Override
    public boolean matches(Method method, Class<?> targetClass) {
        return binding(method, ClassUtils.getUserClass(targetClass)).candidate() != null;
    }

    private static Binding binding(Method invoked, Class<?> type) {
        return BINDINGS.get(type).computeIfAbsent(invoked, method -> {
            Method baseline = AopUtils.getMostSpecificMethod(method, type);
            var annotation = AnnotatedElementUtils.findMergedAnnotation(baseline, local.shadow.boot.annotation.Shadow.class);
            if (annotation == null && !baseline.equals(method)) {
                annotation = AnnotatedElementUtils.findMergedAnnotation(method, local.shadow.boot.annotation.Shadow.class);
            }
            if (annotation == null) {
                return new Binding(null, null);
            }
            requireProxyable(baseline);
            if (Modifier.isFinal(type.getModifiers()) && type.getInterfaces().length == 0) {
                throw invalid(baseline, "make the Bean class non-final so Spring can proxy it");
            }
            Method candidate = ClassUtils.getMethodIfAvailable(type, annotation.target(), baseline.getParameterTypes());
            if (candidate == null || candidate.equals(baseline)) {
                throw invalid(baseline, "declare a distinct public target '" + annotation.target()
                        + "' on the same Bean with identical parameter types");
            }
            requireProxyable(candidate);
            if (!ClassUtils.isAssignable(baseline.getReturnType(), candidate.getReturnType())
                    || AnnotatedElementUtils.hasAnnotation(candidate, local.shadow.boot.annotation.Shadow.class)) {
                throw invalid(baseline, "use a compatible target return type and remove @Shadow from the target");
            }
            String operation = annotation.operation().isBlank()
                    ? type.getName() + "#" + baseline.getName() : annotation.operation();
            return new Binding(candidate, operation);
        });
    }

    private static void requireProxyable(Method method) {
        int modifiers = method.getModifiers();
        Class<?> result = method.getReturnType();
        if (!Modifier.isPublic(modifiers) || Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)
                || Modifier.isAbstract(modifiers)) {
            throw invalid(method, "make the method public, non-static and non-final on a Spring Bean");
        }
        if (result == void.class || Future.class.isAssignableFrom(result)
                || CompletionStage.class.isAssignableFrom(result) || BaseStream.class.isAssignableFrom(result)
                || result.getName().equals("org.reactivestreams.Publisher")
                || ClassUtils.getAllInterfacesForClassAsSet(result).stream()
                        .anyMatch(type -> type.getName().equals("org.reactivestreams.Publisher"))) {
            throw invalid(method, "return a synchronous value");
        }
    }

    private static Method invocableCandidate(Method candidate, Class<?> proxy) {
        try {
            return AopUtils.selectInvocableMethod(candidate, proxy);
        } catch (IllegalStateException failure) {
            throw invalid(candidate, "declare the target on the proxy interface or enable class-based proxying");
        }
    }

    private static IllegalStateException invalid(Method method, String remedy) {
        return new IllegalStateException("Invalid @Shadow configuration for " + method.toGenericString() + ": " + remedy);
    }

    private static Object invoke(Shadow.StepInvocation<Object, Throwable> invocation) throws Exception {
        try {
            return invocation.proceed();
        } catch (Exception | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new InvocationFailure(failure);
        }
    }

    private record Binding(Method candidate, String operation) {
    }

    private static final class InvocationFailure extends Exception {
        InvocationFailure(Throwable cause) {
            super(cause);
        }
    }
}
