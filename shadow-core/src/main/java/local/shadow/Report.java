package local.shadow;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

public record Report(String operation, Status status, Long queueNanos, boolean candidateStarted, Check finalCheck, List<Check> steps,
                     UUID comparisonId, Long httpNanos, List<RequiredStepGap> requiredStepGaps,
                     List<StepBindingMismatch> stepBindingMismatches, boolean externalReplay) {
    public Report {
        steps = List.copyOf(steps);
        requiredStepGaps = List.copyOf(requiredStepGaps);
        stepBindingMismatches = List.copyOf(stepBindingMismatches);
    }

    public Report(String operation, Status status, Long queueNanos, boolean candidateStarted,
                  Check finalCheck, List<Check> steps, UUID comparisonId, Long httpNanos,
                  List<RequiredStepGap> requiredStepGaps, List<StepBindingMismatch> stepBindingMismatches) {
        this(operation, status, queueNanos, candidateStarted, finalCheck, steps, comparisonId, httpNanos,
                requiredStepGaps, stepBindingMismatches, false);
    }

    public Report(String operation, Status status, Long queueNanos, boolean candidateStarted,
                  Check finalCheck, List<Check> steps, UUID comparisonId, Long httpNanos,
                  List<RequiredStepGap> requiredStepGaps) {
        this(operation, status, queueNanos, candidateStarted, finalCheck, steps, comparisonId, httpNanos,
                requiredStepGaps, List.of());
    }

    public Report(String operation, Status status, Long queueNanos, boolean candidateStarted,
                  Check finalCheck, List<Check> steps, UUID comparisonId, Long httpNanos) {
        this(operation, status, queueNanos, candidateStarted, finalCheck, steps, comparisonId, httpNanos, List.of());
    }

    public Report(String operation, Status status, Long queueNanos, boolean candidateStarted,
                  Check finalCheck, List<Check> steps) {
        this(operation, status, queueNanos, candidateStarted, finalCheck, steps, null, null);
    }

    public enum Status {
        COMPARED, SATURATED, TIMED_OUT, CANDIDATE_FAILED, COMPARATOR_FAILED, COLLECTION_FAILED, CLOSED,
        REMOTE_PROTOCOL_FAILED, REMOTE_TRANSPORT_FAILED, REMOTE_CONTRACT_MISMATCH, REQUIRED_STEPS_MISSING,
        STEP_BINDING_MISMATCH, REMOTE_CIRCUIT_OPEN, REMOTE_CIRCUIT_FAILED, CANDIDATE_SIDE_EFFECT_BLOCKED,
        REPLAY_MISSING, REPLAY_EXTRA_CALL, REPLAY_DUPLICATE, REPLAY_REQUEST_CHANGED, REPLAY_ORDER_CHANGED,
        REPLAY_UNCONSUMED, REPLAY_INVALID_KEY, REPLAY_LIMIT_EXCEEDED, REPLAY_UNSUPPORTED_RESPONSE,
        REPLAY_SOURCE_CALL_FAILED, REPLAY_EXPIRED, REPLAY_CONTRACT_MISMATCH, LOCAL_CIRCUIT_OPEN, LOCAL_CIRCUIT_FAILED,
        REMOTE_AUTHENTICATION_FAILED
    }

    public enum Structure {
        MATCHED, MISSING, EXTRA, DUPLICATE
    }

    public enum MissingSide {
        SOURCE, TARGET, BOTH
    }

    public record RequiredStepGap(String stepId, MissingSide missingSide, Mode mode) {
    }

    public enum BindingSide {
        SOURCE, TARGET, BOTH
    }

    public enum BindingReason {
        METHOD, BEAN_INSTANCE, BEAN_IDENTITY_UNAVAILABLE
    }

    public record StepBindingMismatch(String stepId, BindingSide side, Mode mode,
                                      Set<BindingReason> sourceReasons, Set<BindingReason> targetReasons) {
        public StepBindingMismatch {
            sourceReasons = Set.copyOf(sourceReasons);
            targetReasons = Set.copyOf(targetReasons);
        }

        public StepBindingMismatch(String stepId, BindingSide side, Mode mode) {
            this(stepId, side, mode, side == BindingSide.TARGET ? Set.of() : Set.of(BindingReason.METHOD),
                    side == BindingSide.SOURCE ? Set.of() : Set.of(BindingReason.METHOD));
        }
    }

    public enum Verdict {
        DISABLED, EXCLUDED, ERROR, MATCH, MISMATCH, WITHIN_TOLERANCE, REGRESSION
    }

    public record Key(String stepId, String repeatKey) {
        public Key {
            if (stepId == null || stepId.isBlank() || repeatKey == null || repeatKey.isBlank()) {
                throw new IllegalArgumentException("Step ID and repeat key must be nonblank");
            }
        }
    }

    public record Timing(long baselineNanos, long candidateNanos) {
    }

    /**
     * A changed field in the final result. A null preview means the value was withheld or is unsupported.
     * An explicitly shared null value is represented by the text "null".
     */
    public record FieldChange(String path, String before, String after) {
        @Override
        public String toString() {
            return "FieldChange[path=" + path + ", before=" + Objects.toString(before, "<withheld>")
                    + ", after=" + Objects.toString(after, "<withheld>") + "]";
        }
    }

    public record Check(Key key, Structure structure, int baselineCount, int candidateCount,
                        Verdict value, Verdict time, Timing timing) {
    }

    public record Counts(long comparable, long excluded) {
    }

    public Counts valueCounts() {
        return counts(Stream.concat(checks().map(Check::value), excludedChecks(true)));
    }

    public Counts timeCounts() {
        return counts(Stream.concat(checks().map(Check::time), excludedChecks(false)));
    }

    /** Exclusions without a corresponding step check. One-sided gaps already have a step check. */
    public void forEachStructuralExclusion(BiConsumer<String, Check> consumer) {
        requiredStepGaps.stream().filter(gap -> gap.missingSide() == MissingSide.BOTH)
                .forEach(gap -> consumer.accept(gap.stepId(), excluded(gap.mode())));
        stepBindingMismatches.forEach(mismatch -> consumer.accept(mismatch.stepId(), excluded(mismatch.mode())));
    }

    private static Check excluded(Mode mode) {
        return new Check(null, Structure.MISSING, 0, 0,
                mode.valueEnabled() ? Verdict.EXCLUDED : Verdict.DISABLED,
                mode.timeEnabled() ? Verdict.EXCLUDED : Verdict.DISABLED, null);
    }

    private Stream<Verdict> excludedChecks(boolean valueAxis) {
        Stream.Builder<Verdict> verdicts = Stream.builder();
        forEachStructuralExclusion((step, check) -> verdicts.add(valueAxis ? check.value() : check.time()));
        return verdicts.build();
    }

    private Stream<Check> checks() {
        return finalCheck == null ? steps.stream() : Stream.concat(Stream.of(finalCheck), steps.stream());
    }

    private static Counts counts(Stream<Verdict> verdicts) {
        long[] counts = new long[2];
        verdicts.forEach(verdict -> {
            switch (verdict) {
                case DISABLED -> { }
                case EXCLUDED, ERROR -> counts[1]++;
                default -> counts[0]++;
            }
        });
        return new Counts(counts[0], counts[1]);
    }
}
