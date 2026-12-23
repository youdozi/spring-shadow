package local.shadow.boot;

import java.time.Duration;
import java.util.List;
import java.util.function.LongSupplier;

import local.shadow.RemoteTrace.Attempt;
import local.shadow.RemoteTrace.Circuit;
import local.shadow.RemoteTrace.Health;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

final class RemoteCircuitBreaker implements Circuit {
    enum State { CLOSED, OPEN, HALF_OPEN }

    @ConfigurationProperties("shadow.circuit-breaker")
    record Settings(@DefaultValue("false") boolean enabled, @DefaultValue("3") int failureThreshold,
                    @DefaultValue("1s") Duration openDuration, List<String> localOperations) {
        Settings(boolean enabled, int failureThreshold, Duration openDuration) {
            this(enabled, failureThreshold, openDuration, List.of());
        }

        @ConstructorBinding
        Settings {
            localOperations = localOperations == null ? List.of() : List.copyOf(localOperations);
            if (localOperations.size() > 64 || localOperations.stream().anyMatch(
                    operation -> operation.isBlank() || operation.length() > 256)
                    || localOperations.stream().distinct().count() != localOperations.size()) {
                throw new IllegalArgumentException("Set shadow.circuit-breaker.local-operations to up to 64 distinct operation IDs");
            }
            if (failureThreshold < 1 || openDuration.isZero() || openDuration.isNegative()
                    || openDuration.compareTo(Duration.ofNanos(Long.MAX_VALUE)) > 0) {
                throw new IllegalArgumentException("Invalid shadow.circuit-breaker settings. Set failure-threshold="
                        + failureThreshold + " to 1 or more and open-duration=" + openDuration + " above 0s");
            }
        }
    }

    private final LongSupplier clock;
    private final int threshold;
    private final long openNanos;
    private final long[][] transitions = new long[State.values().length][State.values().length];
    private State state = State.CLOSED;
    private long generation;
    private long openedAt;
    private long blocked;
    private int failures;
    private boolean probing;

    RemoteCircuitBreaker(Settings settings, LongSupplier clock) {
        this.clock = clock;
        threshold = settings.failureThreshold();
        openNanos = settings.openDuration().toNanos();
    }

    @Override
    public synchronized boolean rejectAdmission() {
        return reject();
    }

    @Override
    public synchronized boolean bypassAdaptiveSampling() {
        return state != State.CLOSED;
    }

    @Override
    public synchronized Attempt acquire() {
        if (reject()) {
            return null;
        }
        if (state == State.OPEN) {
            transition(State.HALF_OPEN);
        }
        probing = state == State.HALF_OPEN;
        return new Permit(generation);
    }

    private boolean reject() {
        if ((state == State.OPEN && clock.getAsLong() - openedAt < openNanos) || probing) {
            blocked++;
            return true;
        }
        return false;
    }

    private void transition(State next) {
        transitions[state.ordinal()][next.ordinal()]++;
        state = next;
        generation++;
        if (next == State.OPEN) {
            openedAt = clock.getAsLong();
        }
    }

    synchronized State state() {
        return state;
    }

    synchronized long blocked() {
        return blocked;
    }

    synchronized long transitions(State from, State to) {
        return transitions[from.ordinal()][to.ordinal()];
    }

    private final class Permit implements Attempt {
        private final long acquiredGeneration;
        private boolean completed;

        Permit(long acquiredGeneration) {
            this.acquiredGeneration = acquiredGeneration;
        }

        @Override
        public void complete(Health health) {
            synchronized (RemoteCircuitBreaker.this) {
                if (completed || generation != acquiredGeneration) {
                    return;
                }
                completed = true;
                if (state == State.HALF_OPEN) {
                    probing = false;
                    if (health == Health.FAILURE) {
                        transition(State.OPEN);
                    } else if (health == Health.SUCCESS) {
                        failures = 0;
                        transition(State.CLOSED);
                    }
                } else if (health == Health.SUCCESS) {
                    failures = 0;
                } else if (health == Health.FAILURE && ++failures >= threshold) {
                    transition(State.OPEN);
                }
            }
        }
    }
}
