package local.shadow;

import java.util.EnumSet;
import java.util.Set;

public final class CandidateExecution {
    public enum Mode { LOCAL, REMOTE_TARGET }

    public enum Boundary { DATABASE, HTTP, MESSAGE }

    public static final class Blocked extends IllegalStateException {
        private final Boundary boundary;

        private Blocked(Boundary boundary) {
            super("Shadow candidate access blocked: " + boundary);
            this.boundary = boundary;
        }

        public Boundary boundary() {
            return boundary;
        }
    }

    @FunctionalInterface
    interface Action<T, E extends Exception> {
        T run() throws E;
    }

    private static final ThreadLocal<CandidateExecution> CURRENT = new ThreadLocal<>();

    private final Mode mode;
    private final Set<Boundary> blocked;
    private Blocked violation;
    private ExternalReplay.Failure replayViolation;

    private CandidateExecution(Mode mode, Set<Boundary> blocked) {
        this.mode = mode;
        this.blocked = blocked;
    }

    /** Returns the candidate mode on this thread, or null outside a candidate. */
    public static Mode currentMode() {
        CandidateExecution current = CURRENT.get();
        return current == null ? null : current.mode;
    }

    /** Call immediately before delegating to a protected external resource. */
    public static void check(Boundary boundary) {
        CandidateExecution current = CURRENT.get();
        if (current != null && current.blocked.contains(boundary)) {
            Blocked failure = new Blocked(boundary);
            if (current.violation == null) {
                current.violation = failure;
            }
            throw failure;
        }
    }

    @Internal
    public static ExternalReplay.Failure replayFailure(Report.Status status) {
        ExternalReplay.Failure failure = new ExternalReplay.Failure(status);
        CandidateExecution current = CURRENT.get();
        if (current != null && current.replayViolation == null) {
            current.replayViolation = failure;
        }
        return failure;
    }

    static <T, E extends Exception> T run(Mode mode, Set<Boundary> blocked, Action<T, E> action) throws E {
        CandidateExecution previous = CURRENT.get();
        if (previous != null && !blocked.containsAll(previous.blocked)) {
            var inherited = EnumSet.copyOf(previous.blocked);
            inherited.addAll(blocked);
            blocked = inherited;
        }
        CandidateExecution current = new CandidateExecution(mode, blocked);
        CURRENT.set(current);
        try {
            return action.run();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
                if (previous.violation == null) {
                    previous.violation = current.violation;
                }
                if (previous.replayViolation == null) {
                    previous.replayViolation = current.replayViolation;
                }
            }
            if (current.violation != null) {
                throw current.violation;
            }
            if (current.replayViolation != null) {
                throw current.replayViolation;
            }
        }
    }
}
