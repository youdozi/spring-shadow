package local.shadow;

import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import local.shadow.Report.BindingReason;
import local.shadow.Report.Key;
import local.shadow.RemoteTrace.MethodBinding;
import local.shadow.Shadow.StepInvocation;

public final class Trace {
    static final Trace DISABLED = new Trace(Map.of(), 0, System::nanoTime);

    private final Map<String, Policy> policies;
    private final int limit;
    private final LongSupplier clock;
    private final Thread owner;
    private final boolean contractPolicies;
    private final Map<String, MethodBinding> bindings;
    private final Shadow.StepRecorder stepRecorder;
    private final ShadowTelemetry telemetry;
    private Map<String, Set<BindingReason>> bindingMismatches;
    private final Map<Key, Observation> observations = new LinkedHashMap<>();
    private int measuredSteps;
    private volatile boolean failed;

    Trace(Map<String, Policy> policies, int limit, LongSupplier clock) {
        this(policies, limit, clock, null);
    }

    Trace(Map<String, Policy> policies, int limit, LongSupplier clock, RemoteTrace.Definition definition) {
        this(policies, limit, clock, definition, ShadowTelemetry.DISABLED);
    }

    Trace(Map<String, Policy> policies, int limit, LongSupplier clock, RemoteTrace.Definition definition,
          ShadowTelemetry telemetry) {
        this.policies = policies;
        this.limit = limit;
        this.clock = clock;
        this.telemetry = telemetry;
        contractPolicies = definition != null;
        bindings = definition == null ? Map.of() : definition.bindings();
        stepRecorder = definition == null ? null : definition.stepRecorder();
        owner = limit == 0 ? null : Thread.currentThread();
    }

    public <T> T step(String stepId, String repeatKey, Supplier<T> calculation) {
        Policy policy = stepId == null ? null : policies.get(stepId);
        if (!telemetry.enabled()) {
            return capture(stepId, repeatKey, policy, null, calculation::get);
        }
        return telemetry.run("shadow.step.explicit", () -> capture(stepId, repeatKey, policy, null, calculation::get));
    }

    <T, E extends Throwable> T annotatedStep(ShadowStep step, Shadow.StepRecorder recorder, MethodBinding actual,
                                            StepInvocation<T, E> invocation) throws E {
        if (!telemetry.enabled()) {
            return captureAnnotated(step, recorder, actual, invocation);
        }
        return telemetry.run("shadow.step.annotated", () -> captureAnnotated(step, recorder, actual, invocation));
    }

    private <T, E extends Throwable> T captureAnnotated(ShadowStep step, Shadow.StepRecorder recorder,
            MethodBinding actual, StepInvocation<T, E> invocation) throws E {
        if (limit == 0 || failed) {
            return invocation.proceed();
        }
        String name = step.name();
        Policy policy = policies.get(name);
        if (policy == null && !contractPolicies) {
            policy = new Policy(step.mode(), Duration.ofMillis(1), 0.20);
        }
        return capture(name, "@ShadowStep", policy, stepRecorder == recorder ? actual : null, invocation);
    }

    private <T, E extends Throwable> T capture(String stepId, String repeatKey, Policy policy, MethodBinding actual,
                                               StepInvocation<T, E> calculation) throws E {
        if (policy == null && contractPolicies) {
            failed = true;
        }
        if (policy == null || policy.mode() == Mode.OFF || failed) {
            return calculation.proceed();
        }
        if (Thread.currentThread() != owner || repeatKey == null || repeatKey.isBlank()
                || stepId.isBlank() || measuredSteps == limit) {
            failed = true;
            return calculation.proceed();
        }
        if (!bindings.isEmpty()) {
            BindingReason reason = mismatch(bindings.get(stepId), actual);
            if (reason != null) {
                if (bindingMismatches == null) {
                    bindingMismatches = new LinkedHashMap<>();
                }
                bindingMismatches.computeIfAbsent(stepId, ignored -> EnumSet.noneOf(BindingReason.class)).add(reason);
                return calculation.proceed();
            }
        }
        measuredSteps++;
        Key key = new Key(stepId, repeatKey);
        long start = policy.mode().timeEnabled() ? clock.getAsLong() : 0;
        T value = null;
        boolean succeeded = false;
        try {
            value = calculation.proceed();
            succeeded = true;
            return value;
        } finally {
            Long nanos = policy.mode().timeEnabled() ? clock.getAsLong() - start : null;
            Object captured = succeeded && policy.mode().valueEnabled() ? value : null;
            Observation previous = observations.get(key);
            observations.put(key, previous == null
                    ? new Observation(policy, 1, captured, nanos, succeeded)
                    : new Observation(previous.policy(), previous.count() + 1, null, null, false));
        }
    }

    Map<Key, Observation> observations() {
        return observations;
    }

    boolean failed() {
        return failed;
    }

    private static BindingReason mismatch(MethodBinding expected, MethodBinding actual) {
        if (!expected.sameMethod(actual)) {
            return BindingReason.METHOD;
        }
        if (expected.beanProxy() == null || expected.beanProxy() == actual.beanProxy()) {
            return null;
        }
        return actual.beanProxy() == null ? BindingReason.BEAN_IDENTITY_UNAVAILABLE : BindingReason.BEAN_INSTANCE;
    }

    Map<String, Set<BindingReason>> bindingMismatches() {
        return bindingMismatches == null ? Map.of() : bindingMismatches;
    }

    record Observation(Policy policy, int count, Object value, Long nanos, boolean succeeded) {
    }
}
