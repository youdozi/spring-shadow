package local.shadow;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import local.shadow.Report.BindingReason;
import local.shadow.Report.Key;
import local.shadow.Report.Status;

@Internal
public record RemoteTrace(Sample result, Map<Key, Sample> steps, Map<String, Set<BindingReason>> bindingReasons) {
    public RemoteTrace(Sample result, Map<Key, Sample> steps) {
        this(result, steps, Map.of());
    }

    public RemoteTrace(Sample result, Map<Key, Sample> steps, Set<String> bindingMismatches) {
        this(result, steps, bindingMismatches.stream().collect(Collectors.toUnmodifiableMap(
                id -> id, id -> Set.of(BindingReason.METHOD))));
    }

    public RemoteTrace {
        if (bindingReasons.isEmpty()) {
            bindingReasons = Map.of();
            if (result == null || result.count() != 1 || !result.succeeded()) {
                throw new IllegalArgumentException("Invalid final observation");
            }
        } else {
            bindingReasons = bindingReasons.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                    Map.Entry::getKey, entry -> Set.copyOf(entry.getValue())));
            if (bindingReasons.values().stream().anyMatch(Set::isEmpty) || result != null || !steps.isEmpty()) {
                throw new IllegalArgumentException("Invalid final observation");
            }
        }
        steps = Collections.unmodifiableMap(new LinkedHashMap<>(steps));
    }

    public Set<String> bindingMismatches() {
        return bindingReasons.keySet();
    }

    @Internal
    public record Sample(Policy policy, int count, Long value, Long nanos, boolean succeeded) {
        public Sample {
            Objects.requireNonNull(policy);
            if (count < 1 || (count > 1 && (succeeded || nanos != null))
                    || (value != null && (!succeeded || !policy.mode().valueEnabled()))
                    || (nanos != null && (nanos < 0 || !policy.mode().timeEnabled()))
                    || (count == 1 && policy.mode().timeEnabled() != (nanos != null))) {
                throw new IllegalArgumentException("Invalid remote observation");
            }
        }
    }

    @Internal
    public interface Projection {
        void checkStep(Key key);

        Long value(Key key, Object value);
    }

    @Internal
    public record Definition(Policy finalPolicy, Map<String, Policy> steps, Set<String> requiredSteps,
                             Map<String, MethodBinding> bindings, Shadow.StepRecorder stepRecorder) {
        public Definition(Policy finalPolicy, Map<String, Policy> steps, Set<String> requiredSteps) {
            this(finalPolicy, steps, requiredSteps, Map.of(), null);
        }

        public Definition {
            Objects.requireNonNull(finalPolicy);
            steps = Map.copyOf(steps);
            requiredSteps = Set.copyOf(requiredSteps);
            bindings = Map.copyOf(bindings);
            if (!steps.keySet().containsAll(requiredSteps) || finalPolicy.mode() == Mode.OFF
                    || (bindings.isEmpty() ? stepRecorder != null
                    : stepRecorder == null || !bindings.keySet().equals(steps.keySet()))
                    || steps.values().stream().anyMatch(policy -> policy.mode() == Mode.OFF)) {
                throw new IllegalArgumentException("Invalid remote comparison policies");
            }
        }
    }

    @Internal
    public record MethodBinding(Class<?> targetClass, Method method, Object beanProxy) {
        public MethodBinding(Class<?> targetClass, Method method) {
            this(targetClass, method, null);
        }

        public MethodBinding {
            Objects.requireNonNull(targetClass);
            Objects.requireNonNull(method);
        }

        public boolean sameMethod(MethodBinding other) {
            return other != null && targetClass == other.targetClass && method.equals(other.method);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof MethodBinding binding && sameMethod(binding) && beanProxy == binding.beanProxy;
        }

        @Override
        public int hashCode() {
            return Objects.hash(targetClass, method, System.identityHashCode(beanProxy));
        }

        @Override
        public String toString() {
            return targetClass.getName() + "#" + method.getName();
        }
    }

    @FunctionalInterface
    @Internal
    public interface Exchange<I> {
        Reply execute(UUID id, I input) throws Exception;
    }

    @FunctionalInterface
    @Internal
    public interface TransportExchange<I> {
        Reply execute(UUID id, I input, Transmission transmission) throws Exception;
    }

    @FunctionalInterface
    @Internal
    public interface AsyncTransportExchange<I> {
        CompletionStage<Reply> execute(UUID id, I input, Transmission transmission);
    }

    /**
     * Calls completion once the exchange settles, including after cancellation when it had already started.
     * An exchange that ignores cancellation retains its concurrency slot until completion.
     */
    @FunctionalInterface
    @Internal
    public interface AsyncDispatch<I> {
        void execute(UUID id, I input, Transmission transmission, BiConsumer<Reply, Throwable> completion);
    }

    @Internal
    public interface Transmission {
        /** Starts a non-blocking dispatch, or returns null if this job has already terminated. */
        <T> T begin(Supplier<T> dispatch);

        /** Starts one HTTP leg and lets the job cancel its latest leg on timeout or shutdown. */
        default <T> CompletableFuture<T> beginAsync(Supplier<CompletableFuture<T>> dispatch) {
            return begin(dispatch);
        }

        /** Submits a cancellable exchange without waiting for its HTTP response. */
        default void beginTask(Supplier<Future<?>> dispatch) {
            begin(dispatch);
        }

        default ExternalReplay.Payload externalReplay() {
            return null;
        }
    }

    @Internal
    public enum Health { SUCCESS, FAILURE, IGNORED }

    @Internal
    public interface Circuit {
        boolean rejectAdmission();

        /** Allows the next selected request to reach the circuit without adaptive thinning. */
        default boolean bypassAdaptiveSampling() {
            return false;
        }

        /** Returns null when a send is denied. */
        Attempt acquire();
    }

    @FunctionalInterface
    @Internal
    public interface Attempt {
        void complete(Health health);
    }

    @Internal
    public record Reply(RemoteTrace trace, Status failure, Long httpNanos) {
        public Reply {
            if ((trace == null) == (failure == null) || (httpNanos != null && httpNanos < 0)) {
                throw new IllegalArgumentException("Invalid remote reply");
            }
        }
    }
}
