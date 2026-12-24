package local.shadow;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import io.opentelemetry.context.Context;
import local.shadow.RemoteTrace.Health;
import local.shadow.Report.Check;
import local.shadow.Report.BindingReason;
import local.shadow.Report.BindingSide;
import local.shadow.Report.Key;
import local.shadow.Report.MissingSide;
import local.shadow.Report.RequiredStepGap;
import local.shadow.Report.Status;
import local.shadow.Report.StepBindingMismatch;
import local.shadow.Report.Structure;
import local.shadow.Report.Timing;
import local.shadow.Report.Verdict;
import local.shadow.Trace.Observation;

public final class Shadow implements AutoCloseable {
    private static final long REPORT_STOP_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    /** Bounds the work under the gate when many candidates wait. */
    private static final int MAX_WAITING_CHECKED = 32;

    @FunctionalInterface
    public interface Operation<I, O, E extends Exception> {
        O run(I input, Trace trace) throws E;
    }

    @FunctionalInterface
    public interface StepInvocation<T, E extends Throwable> {
        T proceed() throws E;
    }

    @Internal
    public record LocalContract(String operation, RemoteTrace.Definition source, RemoteTrace.Definition target) {
        public LocalContract {
            Objects.requireNonNull(operation);
            Objects.requireNonNull(source);
            Objects.requireNonNull(target);
            if (operation.isBlank() || !source.finalPolicy().equals(target.finalPolicy())
                    || !source.steps().equals(target.steps()) || !source.requiredSteps().equals(target.requiredSteps())
                    || !source.bindings().keySet().equals(target.bindings().keySet())) {
                throw new IllegalArgumentException("Invalid local comparison contract");
            }
        }
    }

    public enum SamplingDecision { SELECTED, FIXED_SKIP, ADAPTIVE_SKIP, REPORT_CAPACITY_SKIP }

    public record Sampling(Double requestedRate, Consumer<SamplingObservation> observer) {
        public Sampling(double requestedRate) {
            this(requestedRate, null);
        }
    }

    public record SamplingObservation(Double requestedRate, double effectiveProbability, Admission admission) {
        public boolean selected() {
            return admission == Admission.SELECTED;
        }
    }

    /** Comparison admission policy. A rate of zero selects no requests. */
    public record RuntimeConfiguration(boolean enabled, double sampleRate) {
        public RuntimeConfiguration {
            if (!(sampleRate >= 0 && sampleRate <= 1)) {
                throw new IllegalArgumentException("Set the Shadow sample rate between 0 and 1");
            }
        }
    }

    public enum Admission { SELECTED, FIXED_SKIP, ADAPTIVE_SKIP, DISABLED, INVALID_RATE, REPORT_CAPACITY_SKIP }

    private enum Selection {
        DISABLED, INVALID_RATE, FIXED_SKIP, ADAPTIVE_RATE_SKIP, ADAPTIVE_SKIP, REPORT_CAPACITY_SKIP, SELECTED,
        RESERVED, PROBE, CIRCUIT_FAILED;

        boolean selected() {
            return this == SELECTED || this == RESERVED || this == PROBE || this == CIRCUIT_FAILED;
        }
    }

    private static final ThreadLocal<Trace> CURRENT_TRACE = new ThreadLocal<>();

    private final ShadowSettings settings;
    private final boolean localComparisons;
    private final RuntimeConfiguration startupConfiguration;
    private final RuntimeConfiguration startupAnnotationConfiguration;
    private volatile RuntimeConfiguration runtimeConfiguration;
    private final Map<String, RemoteTrace.Circuit> localCircuits;
    private final Supplier<LocalContract> localContract;
    private final ValueComparator comparator;
    private final ReportCollector collector;
    private final LongSupplier clock;
    private final DoubleSupplier sampler;
    private final ThreadPoolExecutor candidates;
    /** Guarded by gate. */
    private final CandidateRunTimes runTimes = new CandidateRunTimes();
    /** Workers held by a running candidate, including one that timed out but has not returned. Guarded by gate. */
    private int busyWorkers;
    private final ThreadPoolExecutor reports;
    private final ScheduledThreadPoolExecutor deadlines;
    private final long timeoutNanos;
    private final AdaptiveSampler adaptive;
    private volatile ComparisonWindows comparisonWindows;
    private final ShadowTelemetry telemetry;
    private final Set<CandidateExecution.Boundary> blockedCandidateBoundaries;
    private final ExternalReplay.Settings externalReplay;
    private final Trace unmeasured;
    // Candidate queueing, dispatch and settlement share one lock.
    private final Object gate = new Object();
    private final Set<Job> pending = new LinkedHashSet<>();
    private final ArrayDeque<Job> waitingAsync = new ArrayDeque<>();
    private ScheduledFuture<?> candidateExpiration;
    private long nextCandidateExpiration;
    private int activeAsync;
    private boolean drainingAsync;
    private final Set<ExternalReplay.Tape> activeReplayTapes = new HashSet<>();
    private final Map<Status, LongAdder> outcomes = new EnumMap<>(Status.class);
    private final Map<SamplingDecision, LongAdder> samplingDecisions = new EnumMap<>(SamplingDecision.class);
    private final LongAdder comparisonTargets = new LongAdder();
    private final LongAdder adaptiveRateExclusions = new LongAdder();
    private final LongAdder invalidSampleRates = new LongAdder();
    private final LongAdder deliveredValidComparisons = new LongAdder();
    private final LongAdder sampledBaselineFailures = new LongAdder();
    private final LongAdder candidateSubmissions = new LongAdder();
    private final LongAdder collectorFailures = new LongAdder();
    private final LongAdder deliveredReports = new LongAdder();
    private final LongAdder reportDrainTimeouts = new LongAdder();
    // Adaptive admission and shutdown acquire gate before admission.
    private final Object admission = new Object();
    private volatile int outstandingReports;
    private final ReportAllocation reportAllocation;
    private final int totalReportCapacity;
    private int totalReportHighWater;
    private int downstreamReportHighWater;
    private int reportProducers;
    private int baselineReports;
    private int baselineReportHighWater;
    private int candidateReportHighWater;
    private int deliveryReportHighWater;
    private long captureCapacitySkips;
    private long totalCapacitySkips;
    private long reportCapacitySkips;
    private long maxDeliveryWaitNanos;
    private long maxCollectionNanos;
    private long timedDeliveries;
    private long totalDeliveryNanos;
    private long maxEndToEndDeliveryNanos;
    private int shutdownUndeliveredReports;
    private boolean reportsStopped;
    private int discardedReports;
    private volatile Thread reportThread;
    private volatile boolean closed;

    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector) {
        this(settings, comparator, collector, true);
    }

    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons) {
        this(settings, comparator, collector, localComparisons, AdaptiveSampling.DISABLED);
    }

    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons, AdaptiveSampling adaptiveSampling) {
        this(settings, comparator, collector, System::nanoTime, () -> ThreadLocalRandom.current().nextDouble(),
                localComparisons, null, adaptiveSampling);
    }

    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons, AdaptiveSampling adaptiveSampling, AdaptiveSampling.Feedback feedback) {
        this(settings, comparator, collector, localComparisons, null, adaptiveSampling, null,
                Set.of(), null, false, Map.of(), feedback);
    }

    /** The supplier returns the resolved contract once the container has initialized its proxies. */
    @Internal
    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  Supplier<LocalContract> contract) {
        this(settings, comparator, collector, contract, AdaptiveSampling.DISABLED);
    }

    @Internal
    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  Supplier<LocalContract> contract, AdaptiveSampling adaptiveSampling) {
        this(settings, comparator, collector, System::nanoTime, () -> ThreadLocalRandom.current().nextDouble(),
                true, Objects.requireNonNull(contract), adaptiveSampling);
    }

    Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
           LongSupplier clock, DoubleSupplier sampler) {
        this(settings, comparator, collector, clock, sampler, AdaptiveSampling.DISABLED);
    }

    Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
           LongSupplier clock, DoubleSupplier sampler, AdaptiveSampling adaptiveSampling) {
        this(settings, comparator, collector, clock, sampler, true, null, adaptiveSampling);
    }

    Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector, LongSupplier clock,
           DoubleSupplier sampler, AdaptiveSampling adaptiveSampling, AdaptiveSampling.Feedback feedback) {
        this(settings, comparator, collector, clock, sampler, true, null, adaptiveSampling,
                null, Set.of(), null, false, Map.of(), feedback);
    }

    private Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                   LongSupplier clock, DoubleSupplier sampler, boolean localComparisons,
                   Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling) {
        this(settings, comparator, collector, clock, sampler, localComparisons, localContract, adaptiveSampling, null);
    }

    @Internal
    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons, Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling,
                  ShadowTelemetry telemetry) {
        this(settings, comparator, collector, localComparisons, localContract, adaptiveSampling, telemetry, Set.of());
    }

    @Internal
    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons, Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling,
                  ShadowTelemetry telemetry, Set<CandidateExecution.Boundary> blockedCandidateBoundaries) {
        this(settings, comparator, collector, localComparisons, localContract, adaptiveSampling, telemetry,
                blockedCandidateBoundaries, null);
    }

    @Internal
    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons, Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling,
                  ShadowTelemetry telemetry, Set<CandidateExecution.Boundary> blockedCandidateBoundaries,
                  ExternalReplay.Settings externalReplay) {
        this(settings, comparator, collector, localComparisons, localContract, adaptiveSampling, telemetry,
                blockedCandidateBoundaries, externalReplay, false);
    }

    /**
     * Creates the starter engine with independently enabled annotation comparisons when there is no global override.
     * Existing programmatic entry points still use {@link ShadowSettings#enabled()}.
     */
    @Internal
    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons, Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling,
                  ShadowTelemetry telemetry, Set<CandidateExecution.Boundary> blockedCandidateBoundaries,
                  ExternalReplay.Settings externalReplay, boolean annotationEnabledByDefault) {
        this(settings, comparator, collector, localComparisons, localContract, adaptiveSampling, telemetry,
                blockedCandidateBoundaries, externalReplay, annotationEnabledByDefault, Map.of());
    }

    /** Associates circuit breakers with the configured LOCAL operation IDs. */
    @Internal
    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons, Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling,
                  ShadowTelemetry telemetry, Set<CandidateExecution.Boundary> blockedCandidateBoundaries,
                  ExternalReplay.Settings externalReplay, boolean annotationEnabledByDefault,
                  Map<String, ? extends RemoteTrace.Circuit> localCircuits) {
        this(settings, comparator, collector, localComparisons, localContract, adaptiveSampling, telemetry,
                blockedCandidateBoundaries, externalReplay, annotationEnabledByDefault, localCircuits, null);
    }

    @Internal
    public Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                  boolean localComparisons, Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling,
                  ShadowTelemetry telemetry, Set<CandidateExecution.Boundary> blockedCandidateBoundaries,
                  ExternalReplay.Settings externalReplay, boolean annotationEnabledByDefault,
                  Map<String, ? extends RemoteTrace.Circuit> localCircuits, AdaptiveSampling.Feedback feedback) {
        this(settings, comparator, collector, System::nanoTime, () -> ThreadLocalRandom.current().nextDouble(),
                localComparisons, localContract, adaptiveSampling, telemetry, blockedCandidateBoundaries, externalReplay,
                annotationEnabledByDefault, localCircuits, feedback);
    }

    private Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
                   LongSupplier clock, DoubleSupplier sampler, boolean localComparisons,
                   Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling, ShadowTelemetry telemetry) {
        this(settings, comparator, collector, clock, sampler, localComparisons, localContract, adaptiveSampling,
                telemetry, Set.of(), null, false, Map.of(), null);
    }

    Shadow(ShadowSettings settings, ValueComparator comparator, ReportCollector collector,
           LongSupplier clock, DoubleSupplier sampler, boolean localComparisons,
           Supplier<LocalContract> localContract, AdaptiveSampling adaptiveSampling, ShadowTelemetry telemetry,
           Set<CandidateExecution.Boundary> blockedCandidateBoundaries, ExternalReplay.Settings externalReplay,
           boolean annotationEnabledByDefault, Map<String, ? extends RemoteTrace.Circuit> localCircuits,
           AdaptiveSampling.Feedback feedback) {
        this.localCircuits = Map.copyOf(localCircuits);
        this.localComparisons = localComparisons;
        this.localContract = localContract;
        this.settings = Objects.requireNonNull(settings);
        startupConfiguration = new RuntimeConfiguration(settings.enabled(), settings.sampleRate());
        startupAnnotationConfiguration = annotationEnabledByDefault && !settings.enabled()
                ? new RuntimeConfiguration(true, settings.sampleRate()) : startupConfiguration;
        this.comparator = Objects.requireNonNull(comparator);
        this.collector = Objects.requireNonNull(collector);
        this.clock = clock;
        this.sampler = sampler;
        this.telemetry = telemetry == null ? ShadowTelemetry.DISABLED : telemetry;
        this.blockedCandidateBoundaries = Set.copyOf(blockedCandidateBoundaries);
        this.externalReplay = externalReplay;
        unmeasured = telemetry == null ? Trace.DISABLED : new Trace(Map.of(), 0, clock, null, telemetry);
        timeoutNanos = settings.timeout().toNanos();
        Objects.requireNonNull(adaptiveSampling, "adaptiveSampling");
        adaptive = adaptiveSampling.enabled()
                ? new AdaptiveSampler(settings, adaptiveSampling, feedback) : null;
        candidates = pool(settings.workers(), settings.queueCapacity(), "shadow-candidate-");
        totalReportCapacity = settings.reportCapacity() + settings.reportCaptureCapacity();
        reportAllocation = settings.dynamicReportAllocation() ? new ReportAllocation(settings) : null;
        ThreadFactory reportThreads = threads("shadow-report-");
        reports = new ThreadPoolExecutor(1, 1, 0, TimeUnit.NANOSECONDS,
                new ArrayBlockingQueue<>(reportAllocation == null ? settings.reportCapacity()
                        : reportAllocation.maxReportLimit()), runnable -> {
                    Thread thread = reportThreads.newThread(runnable);
                    reportThread = thread;
                    return thread;
                });
        deadlines = new ScheduledThreadPoolExecutor(1, threads("shadow-deadline-"));
        deadlines.setRemoveOnCancelPolicy(true);
        for (Status status : Status.values()) {
            outcomes.put(status, new LongAdder());
        }
        for (SamplingDecision decision : SamplingDecision.values()) {
            samplingDecisions.put(decision, new LongAdder());
        }
    }

    @Internal
    public void prestartRemoteWorkers() {
        if (localComparisons || !settings.enabled() || settings.sampleRate() == 0) {
            return;
        }
        // Adaptive admission depends on the number of candidate threads created on demand.
        if (adaptive == null && settings.queueCapacity() >= settings.workers()) {
            candidates.prestartAllCoreThreads();
        }
        deadlines.prestartCoreThread();
        reports.prestartCoreThread();
    }

    /** Updates admission for future comparisons on this engine. Already admitted work can settle. */
    public void configureRuntime(RuntimeConfiguration configuration) {
        runtimeConfiguration = Objects.requireNonNull(configuration, "configuration");
    }

    /** Returns programmatic admission settings. Annotations can have a separate default until the first update. */
    public RuntimeConfiguration runtimeConfiguration() {
        return configuration(false);
    }

    private RuntimeConfiguration configuration(boolean annotated) {
        RuntimeConfiguration current = runtimeConfiguration;
        return current != null ? current : annotated ? startupAnnotationConfiguration : startupConfiguration;
    }

    @Internal
    public ExternalReplay.Settings externalReplaySettings() {
        return externalReplay;
    }

    /** Compares two local calculations that capture only immutable input. */
    public <O, E extends Exception> O compare(String operation, StepInvocation<O, E> baseline,
                                             StepInvocation<O, ? extends Exception> candidate) throws E {
        return compare(operation, null, (input, trace) -> baseline.proceed(), (input, trace) -> candidate.proceed());
    }

    public <I, O, E extends Exception> O compare(String operation, I immutableInput, Operation<I, O, E> baseline,
                                                Operation<I, O, ? extends Exception> candidate) throws E {
        return compare(operation, immutableInput, null, baseline, candidate);
    }

    public <I, O, E extends Exception> O compare(String operation, I immutableInput, Sampling sampling,
                                                Operation<I, O, E> baseline,
                                                Operation<I, O, ? extends Exception> candidate) throws E {
        return compareWithAdmission(operation, immutableInput, sampling, baseline, candidate, false);
    }

    /** Compares a synchronous invocation selected by the starter's method advisor. */
    @Internal
    public <I, O, E extends Exception> O compareAnnotated(String operation, I immutableInput,
            Operation<I, O, E> baseline, Operation<I, O, ? extends Exception> candidate) throws E {
        Trace active = CURRENT_TRACE.get();
        if (active != null) {
            return baseline.run(immutableInput, active);
        }
        return compareWithAdmission(operation, immutableInput, null, baseline, candidate, true);
    }

    private <I, O, E extends Exception> O compareWithAdmission(String operation, I immutableInput, Sampling sampling,
            Operation<I, O, E> baseline, Operation<I, O, ? extends Exception> candidate, boolean annotated) throws E {
        if (!telemetry.enabled()) {
            return compareRequest(operation, immutableInput, sampling, baseline, candidate, annotated);
        }
        return telemetry.run("shadow.request", () ->
                compareRequest(operation, immutableInput, sampling, baseline, candidate, annotated));
    }

    private <I, O, E extends Exception> O compareRequest(String operation, I immutableInput, Sampling sampling,
            Operation<I, O, E> baseline, Operation<I, O, ? extends Exception> candidate, boolean annotated) throws E {
        RuntimeConfiguration configuration = configuration(annotated);
        double probability = localComparisons ? probability(sampling, configuration.sampleRate()) : 0;
        RemoteTrace.Circuit circuit = localCircuits.isEmpty() || operation == null ? null : localCircuits.get(operation);
        double target = adaptiveProbability(probability);
        var ticket = windowTicket(operation, localComparisons && configuration.enabled());
        Selection selection = localComparisons ? select(circuit, probability, target, false, configuration.enabled()) : Selection.DISABLED;
        probability = selection == Selection.PROBE || selection == Selection.CIRCUIT_FAILED ? probability : target;
        try (ReportSlot slot = selection.selected() ? new ReportSlot(sampling, probability, selection, ticket) : null) {
            if (slot == null ? !observe(sampling, probability, selection) : !slot.begin()) {
                return executeSkipped(immutableInput, baseline, ticket, selection);
            }
            if (selection == Selection.CIRCUIT_FAILED) {
                O result = executeBaseline(slot, () -> executeUnmeasured(immutableInput, baseline));
                if (slot.accepted) {
                    slot.publish(failure(operation, Status.LOCAL_CIRCUIT_FAILED, null, false));
                }
                return result;
            }
            return compareLocal(operation, immutableInput, baseline, candidate, slot, circuit);
        }
    }

    private <I, O, E extends Exception> O compareLocal(String operation, I immutableInput, Operation<I, O, E> baseline,
            Operation<I, O, ? extends Exception> candidate, ReportSlot slot, RemoteTrace.Circuit circuit) throws E {
        LocalContract contract = localContract == null ? null : localContract.get();
        if (localContract != null && (contract == null || !contract.operation().equals(operation))) {
            O result = executeBaseline(slot, () -> executeUnmeasured(immutableInput, baseline));
            if (slot.accepted) {
                slot.publish(failure(operation, Status.COLLECTION_FAILED, null, false));
            }
            return result;
        }
        RemoteTrace.Definition source = contract == null ? null : contract.source();
        RemoteTrace.Definition target = contract == null ? null : contract.target();
        Policy policy = finalPolicy(source);
        var tape = externalReplay == null ? null : new ExternalReplay.Tape(externalReplay);
        Execution<O> original = executeReplayBaseline(slot, tape, immutableInput, baseline, source);
        if (!slot.accepted) {
            if (tape != null) {
                tape.close();
            }
            return original.result();
        }
        if (tape != null && tape.recordingFailure() != null) {
            slot.publish(failure(operation, tape.recordingFailure(), null, false));
            return original.result();
        }
        boolean replayed = tape != null && tape.seal();
        Map<String, Set<BindingReason>> sourceReasons = original.trace().bindingMismatches();
        if (sourceReasons.isEmpty() && original.trace().failed()) {
            if (tape != null) {
                tape.close();
            }
            slot.publish(failure(operation, Status.COLLECTION_FAILED, null, false));
        } else {
            Snapshot baselineSnapshot = snapshot(original, policy);
            submit(new Job(operation, null, bindingMismatches(source, sourceReasons, Map.of()), tape, circuit) {
                @Override
                Delivery runCandidate() {
                    Execution<O> alternative;
                    try {
                        alternative = CandidateExecution.run(CandidateExecution.Mode.LOCAL, blockedCandidateBoundaries,
                                () -> ExternalReplay.play(tape,
                                        () -> execute("shadow.to_be", immutableInput, candidate, target)));
                    } catch (CandidateExecution.Blocked failure) {
                        return new Delivery(failure(operation, Status.CANDIDATE_SIDE_EFFECT_BLOCKED, queueNanos, true));
                    } catch (ExternalReplay.Failure failure) {
                        return new Delivery(failure(operation, failure.status(), queueNanos, true));
                    } catch (Throwable failure) {
                        return new Delivery(failure(operation, Status.CANDIDATE_FAILED, queueNanos, true));
                    }
                    Map<String, Set<BindingReason>> targetMismatches = alternative.trace().bindingMismatches();
                    if (targetMismatches.isEmpty() && alternative.trace().failed()) {
                        return new Delivery(failure(operation, Status.COLLECTION_FAILED, queueNanos, true));
                    }
                    if (!sourceReasons.isEmpty() || !targetMismatches.isEmpty()) {
                        return new Delivery(bindingFailure(operation, queueNanos, source, sourceReasons, targetMismatches));
                    }
                    return compareResult(baselineSnapshot, snapshot(alternative, policy), source, replayed);
                }
            }, slot);
        }
        return original.result();
    }

    @Internal
    public <I, O, E extends Exception> O compareRemote(String operation, I immutableInput,
                                                      Operation<I, O, E> baseline, RemoteTrace.Exchange<I> exchange,
                                                      RemoteTrace.Projection projection) throws E {
        return compareRemote(operation, immutableInput, baseline, exchange, projection, null);
    }

    @Internal
    public <I, O, E extends Exception> O compareRemote(String operation, I immutableInput,
                                                      Operation<I, O, E> baseline, RemoteTrace.Exchange<I> exchange,
                                                      RemoteTrace.Projection projection,
                                                      RemoteTrace.Definition definition) throws E {
        return compareRemote(operation, immutableInput, baseline, (id, input, transmission) -> exchange.execute(id, input),
                projection, definition, null);
    }

    @Internal
    public <I, O, E extends Exception> O compareRemote(String operation, I immutableInput,
                                                      Operation<I, O, E> baseline, RemoteTrace.TransportExchange<I> exchange,
                                                      RemoteTrace.Projection projection, RemoteTrace.Definition definition,
                                                      RemoteTrace.Circuit circuit) throws E {
        return compareRemote(operation, immutableInput, null, baseline, exchange, projection, definition, circuit);
    }

    @Internal
    public <I, O, E extends Exception> O compareRemote(String operation, I immutableInput, Sampling sampling,
            Operation<I, O, E> baseline, RemoteTrace.TransportExchange<I> exchange, RemoteTrace.Projection projection,
            RemoteTrace.Definition definition, RemoteTrace.Circuit circuit) throws E {
        return compareRemote(operation, immutableInput, sampling, baseline, exchange, null, projection, definition, circuit);
    }

    @Internal
    public <I, O, E extends Exception> O compareRemoteAsync(String operation, I immutableInput, Sampling sampling,
            Operation<I, O, E> baseline, RemoteTrace.AsyncTransportExchange<I> exchange, RemoteTrace.Projection projection,
            RemoteTrace.Definition definition, RemoteTrace.Circuit circuit) throws E {
        Objects.requireNonNull(exchange);
        return compareRemoteDispatched(operation, immutableInput, sampling, baseline,
                (id, input, transmission, completion) -> exchange.execute(id, input, transmission).whenComplete(completion),
                projection, definition, circuit);
    }

    @Internal
    public <I, O, E extends Exception> O compareRemoteDispatched(String operation, I immutableInput, Sampling sampling,
            Operation<I, O, E> baseline, RemoteTrace.AsyncDispatch<I> exchange, RemoteTrace.Projection projection,
            RemoteTrace.Definition definition, RemoteTrace.Circuit circuit) throws E {
        return compareRemote(operation, immutableInput, sampling, baseline, null, Objects.requireNonNull(exchange),
                projection, definition, circuit);
    }

    private <I, O, E extends Exception> O compareRemote(String operation, I immutableInput, Sampling sampling,
            Operation<I, O, E> baseline, RemoteTrace.TransportExchange<I> exchange, RemoteTrace.AsyncDispatch<I> asyncExchange,
            RemoteTrace.Projection projection, RemoteTrace.Definition definition, RemoteTrace.Circuit circuit) throws E {
        if (!telemetry.enabled()) {
            return compareRemoteRequest(operation, immutableInput, sampling, baseline, exchange, asyncExchange, projection, definition, circuit);
        }
        return telemetry.run("shadow.request", () ->
                compareRemoteRequest(operation, immutableInput, sampling, baseline, exchange, asyncExchange, projection, definition, circuit));
    }

    private <I, O, E extends Exception> O compareRemoteRequest(String operation, I immutableInput, Sampling sampling,
            Operation<I, O, E> baseline, RemoteTrace.TransportExchange<I> exchange, RemoteTrace.AsyncDispatch<I> asyncExchange,
            RemoteTrace.Projection projection, RemoteTrace.Definition definition, RemoteTrace.Circuit circuit) throws E {
        RuntimeConfiguration configuration = configuration(false);
        double probability = probability(sampling, configuration.sampleRate());
        double target = adaptiveProbability(probability);
        var ticket = windowTicket(operation, configuration.enabled());
        Selection selection = select(circuit, probability, target, asyncExchange != null, configuration.enabled());
        probability = selection == Selection.PROBE || selection == Selection.CIRCUIT_FAILED ? probability : target;
        try (ReportSlot slot = selection.selected() ? new ReportSlot(sampling, probability, selection, ticket) : null) {
            if (slot == null ? !observe(sampling, probability, selection) : !slot.begin()) {
                return executeSkipped(immutableInput, baseline, ticket, selection);
            }
            if (selection == Selection.CIRCUIT_FAILED) {
                O result = executeBaseline(slot, () -> executeUnmeasured(immutableInput, baseline));
                if (slot.accepted) {
                    slot.publish(failure(operation, Status.REMOTE_CIRCUIT_FAILED, null, false), new AtomicReference<>());
                }
                return result;
            }
            return compareSelectedRemote(operation, immutableInput, baseline, exchange, asyncExchange, projection, definition, circuit, slot);
        }
    }

    private <I, O, E extends Exception> O compareSelectedRemote(String operation, I immutableInput,
            Operation<I, O, E> baseline, RemoteTrace.TransportExchange<I> exchange, RemoteTrace.AsyncDispatch<I> asyncExchange,
            RemoteTrace.Projection projection, RemoteTrace.Definition definition, RemoteTrace.Circuit circuit, ReportSlot slot) throws E {
        var tape = externalReplay != null && externalReplay.remoteEnabled()
                ? new ExternalReplay.Tape(externalReplay) : null;
        Execution<O> original = executeReplayBaseline(slot, tape, immutableInput, baseline, definition);
        if (!slot.accepted) {
            if (tape != null) {
                tape.close();
            }
            return original.result();
        }
        Policy finalPolicy = finalPolicy(definition);
        var id = new AtomicReference<UUID>();
        if (tape != null && tape.recordingFailure() != null) {
            slot.publish(failure(operation, tape.recordingFailure(), null, false), id);
            return original.result();
        }
        boolean replayed = tape != null && tape.seal();
        RemoteTrace local;
        try {
            local = toRemoteTrace(original, projection, finalPolicy);
        } catch (Throwable invalid) {
            if (tape != null) {
                tape.close();
            }
            slot.publish(failure(operation, Status.COLLECTION_FAILED, null, false), id);
            return original.result();
        }
        var job = new RemoteJob(operation, id, bindingMismatches(definition, local.bindingReasons(), Map.of()), circuit, tape) {
            @Override
            Delivery runCandidate() {
                try {
                    return validate(exchange.execute(comparisonId(id), immutableInput, this));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return new Delivery(transportFailure());
                } catch (Throwable invalid) {
                    return new Delivery(transportFailure());
                }
            }

            @Override
            void startAsync() {
                try {
                    asyncExchange.execute(comparisonId(id), immutableInput, this, (reply, invalid) -> {
                        try (var ignored = ShadowTelemetry.restore(context)) {
                            if (invalid != null) {
                                settle(transportFailure());
                            } else {
                                settle(validate(reply));
                            }
                        } catch (Throwable failed) {
                            settle(transportFailure());
                        }
                    });
                } catch (Throwable failed) {
                    settle(transportFailure());
                }
            }

            private Report transportFailure() {
                return failure(operation, Status.REMOTE_TRANSPORT_FAILED, queueNanos, true);
            }

            private Delivery validate(RemoteTrace.Reply reply) {
                httpNanos = reply.httpNanos();
                if (reply.failure() != null) {
                    complete(switch (reply.failure()) {
                        case TIMED_OUT, REMOTE_TRANSPORT_FAILED -> Health.FAILURE;
                        default -> Health.IGNORED;
                    });
                    return new Delivery(failure(operation, reply.failure(), queueNanos, true));
                }
                Map<String, Set<BindingReason>> targetMismatches = reply.trace().bindingReasons();
                if (!targetMismatches.isEmpty()
                        && (definition == null || !definition.bindings().keySet().containsAll(targetMismatches.keySet()))) {
                    complete(Health.IGNORED);
                    return new Delivery(failure(operation, Status.REMOTE_PROTOCOL_FAILED, queueNanos, true));
                }
                if (targetMismatches.isEmpty() && (!finalPolicy.equals(reply.trace().result().policy())
                        || (definition != null && reply.trace().steps().entrySet().stream()
                        .anyMatch(entry -> !entry.getValue().policy().equals(
                                definition.steps().get(entry.getKey().stepId())))))) {
                    complete(Health.IGNORED);
                    return new Delivery(failure(operation, Status.REMOTE_PROTOCOL_FAILED, queueNanos, true));
                }
                complete(Health.SUCCESS);
                if (!local.bindingMismatches().isEmpty() || !targetMismatches.isEmpty()) {
                    return new Delivery(bindingFailure(operation, queueNanos, definition, local.bindingReasons(), targetMismatches));
                }
                return compareResult(fromRemoteTrace(local), fromRemoteTrace(reply.trace()), definition, replayed);
            }
        };
        job.async = asyncExchange != null;
        submit(job, slot);
        return original.result();
    }

    @Internal
    public <I, O, E extends Exception> RemoteTrace captureRemote(I immutableInput, Operation<I, O, E> operation,
                                                                 RemoteTrace.Projection projection) throws E {
        return captureRemote(immutableInput, operation, projection, null);
    }

    @Internal
    public <I, O, E extends Exception> RemoteTrace captureRemote(I immutableInput, Operation<I, O, E> operation,
                                                                 RemoteTrace.Projection projection,
                                                                 RemoteTrace.Definition definition) throws E {
        return captureRemoteFrom(() -> immutableInput, operation, projection, definition);
    }

    @Internal
    public <I, O, E extends Exception> RemoteTrace captureRemoteFrom(Supplier<I> decode, Operation<I, O, E> operation,
                                                                      RemoteTrace.Projection projection,
                                                                      RemoteTrace.Definition definition) throws E {
        return captureRemoteFrom(decode, operation, projection, definition, null);
    }

    @Internal
    public <I, O, E extends Exception> RemoteTrace captureRemoteFrom(Supplier<I> decode, Operation<I, O, E> operation,
                                                                     RemoteTrace.Projection projection,
                                                                     RemoteTrace.Definition definition,
                                                                     ExternalReplay.Payload payload) throws E {
        ExternalReplay.Tape tape;
        ScheduledFuture<?> expiry;
        synchronized (admission) {
            if (closed || !settings.enabled()) {
                throw new IllegalStateException("Remote capture disabled");
            }
            boolean remoteReplay = externalReplay != null && externalReplay.remoteEnabled();
            if (remoteReplay != (payload != null)) {
                throw new ExternalReplay.Failure(Status.REPLAY_CONTRACT_MISMATCH);
            }
            tape = payload == null ? null : ExternalReplay.Tape.received(externalReplay, payload);
            expiry = tape == null ? null : deadlines.schedule(tape::close, timeoutNanos, TimeUnit.NANOSECONDS);
            if (tape != null) {
                activeReplayTapes.add(tape);
            }
        }
        try (tape) {
            return CandidateExecution.run(CandidateExecution.Mode.REMOTE_TARGET, blockedCandidateBoundaries,
                    () -> ExternalReplay.play(tape, () -> toRemoteTrace(
                            execute("shadow.to_be", decode.get(), operation, definition), projection, finalPolicy(definition))));
        } finally {
            if (expiry != null) {
                expiry.cancel(false);
                synchronized (admission) {
                    activeReplayTapes.remove(tape);
                }
            }
        }
    }

    @Internal
    public ShadowTelemetry telemetry() {
        return telemetry;
    }

    @Internal
    public Set<CandidateExecution.Boundary> blockedCandidateBoundaries() {
        return blockedCandidateBoundaries;
    }

    private static double probability(Sampling sampling, double rate) {
        Double requested = sampling == null ? null : sampling.requestedRate();
        if (requested == null) {
            return rate;
        }
        return requested >= 0 && requested <= 1 ? Math.min(rate, requested) : Double.NaN;
    }

    private double adaptiveProbability(double probability) {
        return adaptive != null && adaptive.configured() ? adaptive.probability(probability) : probability;
    }

    /** Attaches an optional in-memory recorder before serving requests. */
    @Internal
    public void trackComparisonWindows(ComparisonWindows windows) {
        synchronized (admission) {
            if (comparisonWindows != null || comparisonTargets.sum() != 0 || closed) {
                throw new IllegalStateException("Comparison windows must be attached before comparisons start");
            }
            comparisonWindows = Objects.requireNonNull(windows);
        }
    }

    private ComparisonWindows.Ticket windowTicket(String operation, boolean enabled) {
        var windows = comparisonWindows;
        return windows != null && enabled && !closed ? windows.open(operation) : null;
    }

    private <I, O, E extends Exception> O executeSkipped(I input, Operation<I, O, E> baseline,
            ComparisonWindows.Ticket ticket, Selection selection) throws E {
        if (ticket == null) {
            return executeUnmeasured(input, baseline);
        }
        var count = switch (selection) {
            case FIXED_SKIP -> ComparisonWindows.Count.FIXED_SKIP;
            case INVALID_RATE -> ComparisonWindows.Count.INVALID_RATE;
            case ADAPTIVE_RATE_SKIP -> ComparisonWindows.Count.ADAPTIVE_RATE_SKIP;
            case ADAPTIVE_SKIP -> ComparisonWindows.Count.ADAPTIVE_QUEUE_SKIP;
            case REPORT_CAPACITY_SKIP -> ComparisonWindows.Count.CAPACITY_SKIP;
            default -> ComparisonWindows.Count.BLOCKED;
        };
        try {
            return executeUnmeasured(input, baseline);
        } catch (Exception | Error failure) {
            ticket.end(ComparisonWindows.Count.SKIPPED_BASELINE_ERROR);
            throw failure;
        } finally {
            ticket.end(count);
        }
    }

    private void adaptiveFeedback(boolean pressure, Boolean error) {
        if (adaptive != null && adaptive.configured()) {
            double ceiling = Math.max(configuration(true).sampleRate(), configuration(false).sampleRate());
            adaptive.observe(clock.getAsLong(), pressure, error, ceiling);
        }
    }

    private Selection select(RemoteTrace.Circuit circuit, double probability, double target,
                             boolean asynchronous, boolean enabled) {
        if (closed || !enabled) {
            return Selection.DISABLED;
        }
        comparisonTargets.increment();
        if (Double.isNaN(probability)) {
            invalidSampleRates.increment();
        }
        double draw = probability > 0 && probability < 1 ? sampler.getAsDouble() : 0;
        if (Double.isNaN(probability) || probability == 0 || draw >= probability) {
            samplingDecisions.get(SamplingDecision.FIXED_SKIP).increment();
            return Double.isNaN(probability) ? Selection.INVALID_RATE : Selection.FIXED_SKIP;
        }
        if (adaptive == null) {
            return reserveReportSlot(circuit, asynchronous, probability, target, draw);
        }
        synchronized (gate) {
            return reserveReportSlot(circuit, asynchronous, probability, target, draw);
        }
    }

    private Selection reserveReportSlot(RemoteTrace.Circuit circuit, boolean asynchronous, double probability,
                                        double target, double draw) {
        synchronized (admission) {
            if (closed) {
                return Selection.DISABLED;
            }
            if (reportAllocation != null) {
                reportAllocation.observeCapture(System.nanoTime(), baselineReports + 1);
            }
            boolean captureFull = settings.reportCaptureCapacity() > 0
                    && baselineReports >= captureLimit();
            if (captureFull || outstandingReports >= totalReportCapacity) {
                adaptiveFeedback(true, null);
                if (outstandingReports >= totalReportCapacity) {
                    totalCapacitySkips++;
                }
                if (captureFull) {
                    captureCapacitySkips++;
                } else {
                    reportCapacitySkips++;
                }
                samplingDecisions.get(SamplingDecision.REPORT_CAPACITY_SKIP).increment();
                return Selection.REPORT_CAPACITY_SKIP;
            }
            Selection selection = Selection.SELECTED;
            boolean applyAdaptive = adaptive != null;
            if (applyAdaptive && circuit != null) {
                try {
                    applyAdaptive = !circuit.bypassAdaptiveSampling();
                    if (!applyAdaptive) {
                        selection = Selection.PROBE;
                    }
                } catch (RuntimeException | LinkageError | AssertionError failure) {
                    applyAdaptive = false;
                    selection = Selection.CIRCUIT_FAILED;
                }
            }
            if (applyAdaptive) {
                int availableWorkers = asynchronous ? settings.workers() - activeAsync
                        : settings.workers() - candidates.getPoolSize();
                int queued = asynchronous ? waitingAsync.size() : candidates.getQueue().size() + waitingAsync.size();
                if (adaptive.configured()) {
                    double ceiling = Math.max(configuration(true).sampleRate(), configuration(false).sampleRate());
                    adaptive.offer(clock.getAsLong(), queued, availableWorkers, ceiling, probability, target);
                }
                if (target < probability && (probability == 1 ? sampler.getAsDouble() : draw) >= target) {
                    adaptiveRateExclusions.increment();
                    samplingDecisions.get(SamplingDecision.ADAPTIVE_SKIP).increment();
                    return Selection.ADAPTIVE_RATE_SKIP;
                }
                if (!adaptive.reserve(queued, availableWorkers)) {
                    samplingDecisions.get(SamplingDecision.ADAPTIVE_SKIP).increment();
                    return Selection.ADAPTIVE_SKIP;
                }
                selection = Selection.RESERVED;
            }
            totalReportHighWater = Math.max(totalReportHighWater, ++outstandingReports);
            baselineReportHighWater = Math.max(baselineReportHighWater, ++baselineReports);
            if (settings.reportCaptureCapacity() == 0) {
                downstreamReportHighWater = totalReportHighWater;
                reportProducers++;
                samplingDecisions.get(SamplingDecision.SELECTED).increment();
            }
            return selection;
        }
    }

    private static boolean observe(Sampling sampling, double probability, Selection selection) {
        boolean selected = selection.selected();
        if (sampling == null || sampling.observer() == null) {
            return selected;
        }
        Admission admission = switch (selection) {
            case SELECTED, RESERVED, PROBE, CIRCUIT_FAILED -> Admission.SELECTED;
            case FIXED_SKIP -> Admission.FIXED_SKIP;
            case ADAPTIVE_SKIP, ADAPTIVE_RATE_SKIP -> Admission.ADAPTIVE_SKIP;
            case REPORT_CAPACITY_SKIP -> Admission.REPORT_CAPACITY_SKIP;
            case DISABLED -> Admission.DISABLED;
            case INVALID_RATE -> Admission.INVALID_RATE;
        };
        double effective = admission == Admission.DISABLED || admission == Admission.INVALID_RATE ? 0 : probability;
        try {
            sampling.observer().accept(new SamplingObservation(sampling.requestedRate(), effective, admission));
        } catch (RuntimeException | LinkageError | AssertionError ignored) {
            // The observer cannot change the comparison decision or AS-IS result.
        }
        return selected;
    }

    @FunctionalInterface
    private interface Baseline<T, E extends Exception> {
        T execute() throws E;
    }

    private <T, E extends Exception> T executeBaseline(ReportSlot slot, Baseline<T, E> baseline) throws E {
        T result;
        try {
            result = baseline.execute();
        } catch (Exception | Error failure) {
            slot.baselineFinished(true);
            if (slot.accepted) {
                sampledBaselineFailures.increment();
                if (slot.ticket != null) {
                    slot.ticket.end(ComparisonWindows.Count.BASELINE_ERROR);
                }
            }
            throw failure;
        }
        slot.baselineFinished(false);
        return result;
    }

    private <I, O, E extends Exception> Execution<O> executeReplayBaseline(
            ReportSlot slot, ExternalReplay.Tape tape, I input, Operation<I, O, E> baseline, RemoteTrace.Definition definition) throws E {
        ScheduledFuture<?> expiry = null;
        if (tape != null) {
            synchronized (admission) {
                if (closed) {
                    tape.expireRecording();
                } else {
                    expiry = deadlines.schedule(tape::expireRecording, externalReplay.maxRecordingAge().toNanos(),
                            TimeUnit.NANOSECONDS);
                    activeReplayTapes.add(tape);
                }
            }
        }
        try {
            return executeBaseline(slot, () -> ExternalReplay.record(tape, () -> execute("shadow.as_is", input, baseline, definition)));
        } catch (Exception | Error failure) {
            if (tape != null) {
                tape.close();
            }
            throw failure;
        } finally {
            if (expiry != null) {
                expiry.cancel(false);
                synchronized (admission) {
                    activeReplayTapes.remove(tape);
                }
            }
        }
    }

    private RemoteTrace toRemoteTrace(Execution<?> execution, RemoteTrace.Projection projection, Policy finalPolicy) {
        if (!execution.trace().bindingMismatches().isEmpty()) {
            return new RemoteTrace(null, Map.of(), execution.trace().bindingMismatches());
        }
        if (execution.trace().failed()) {
            throw new IllegalStateException("Remote trace exceeded capture constraints");
        }
        Snapshot snapshot = snapshot(execution, finalPolicy);
        Map<Key, RemoteTrace.Sample> steps = new LinkedHashMap<>();
        snapshot.steps().forEach((key, value) -> steps.put(key, toSample(key, value, projection)));
        return new RemoteTrace(toSample(null, snapshot.result(), projection), steps);
    }

    private static RemoteTrace.Sample toSample(Key key, Observation observation, RemoteTrace.Projection projection) {
        if (key != null) {
            projection.checkStep(key);
        }
        Long value = observation.succeeded() && observation.policy().mode().valueEnabled()
                ? projection.value(key, observation.value()) : null;
        return new RemoteTrace.Sample(observation.policy(), observation.count(), value, observation.nanos(),
                observation.succeeded());
    }

    private static Snapshot fromRemoteTrace(RemoteTrace trace) {
        Map<Key, Observation> steps = new LinkedHashMap<>();
        trace.steps().forEach((key, value) -> steps.put(key, fromSample(value)));
        return new Snapshot(fromSample(trace.result()), steps);
    }

    private static Observation fromSample(RemoteTrace.Sample value) {
        return new Observation(value.policy(), value.count(), value.value(), value.nanos(), value.succeeded());
    }

    private static Report withComparisonMetadata(Report report, UUID id, Long nanos,
                                                 List<StepBindingMismatch> sourceMismatches) {
        return new Report(report.operation(), report.status(), report.queueNanos(), report.candidateStarted(),
                report.finalCheck(), report.steps(), id, nanos, report.requiredStepGaps(),
                report.stepBindingMismatches().isEmpty() ? sourceMismatches : report.stepBindingMismatches(),
                report.externalReplay());
    }

    private static Report bindingFailure(String operation, long queueNanos, RemoteTrace.Definition definition,
                                         Map<String, Set<BindingReason>> source, Map<String, Set<BindingReason>> target) {
        return new Report(operation, Status.STEP_BINDING_MISMATCH, queueNanos, true, null, List.of(), null, null,
                List.of(), bindingMismatches(definition, source, target));
    }

    private static List<StepBindingMismatch> bindingMismatches(RemoteTrace.Definition definition,
                                                               Map<String, Set<BindingReason>> source,
                                                               Map<String, Set<BindingReason>> target) {
        if (source.isEmpty() && target.isEmpty()) {
            return List.of();
        }
        Set<String> affected = new HashSet<>(source.keySet());
        affected.addAll(target.keySet());
        return affected.stream().sorted().map(step -> {
            BindingSide side = source.containsKey(step)
                    ? target.containsKey(step) ? BindingSide.BOTH : BindingSide.SOURCE
                    : BindingSide.TARGET;
            return new StepBindingMismatch(step, side, definition.steps().get(step).mode(),
                    source.getOrDefault(step, Set.of()), target.getOrDefault(step, Set.of()));
        }).toList();
    }

    public long outcomeCount(Status status) {
        return outcomes.get(status).sum();
    }

    public long collectionFailureCount() {
        return collectorFailureCount();
    }

    /** Retained for monitoring callers. Capacity is now checked before comparison. */
    public long reportRejectionCount() {
        return 0;
    }

    public long collectorFailureCount() {
        return collectorFailures.sum();
    }

    public long reportDeliveryCount() {
        return deliveredReports.sum();
    }

    public int outstandingReportCount() {
        return outstandingReports;
    }

    public record ReportPressure(int baseline, int candidates, int delivery, int baselineHighWater,
                                 int candidateHighWater, int deliveryHighWater,
                                 long captureCapacitySkips, long reportCapacitySkips,
                                 long maxDeliveryWaitNanos, long maxCollectionNanos) {}

    public ReportPressure reportPressure() {
        synchronized (admission) {
            int producers = candidateReportCount();
            return new ReportPressure(baselineReports, producers, outstandingReports - baselineReports - producers,
                    baselineReportHighWater, candidateReportHighWater, deliveryReportHighWater,
                    captureCapacitySkips, reportCapacitySkips, maxDeliveryWaitNanos, maxCollectionNanos);
        }
    }

    public record ReportDelivery(long timedDeliveries, long totalDeliveryNanos, long maxDeliveryNanos,
                                 long lostReports, int undeliveredAtShutdown) {}

    /** Measures submitted comparisons through successful collector return. */
    public ReportDelivery reportDelivery() {
        synchronized (admission) {
            return new ReportDelivery(timedDeliveries, totalDeliveryNanos, maxEndToEndDeliveryNanos,
                    captureCapacitySkips + reportCapacitySkips + collectorFailures.sum(), shutdownUndeliveredReports);
        }
    }

    @Internal
    public record ReportAllocationPressure(int capacity, int captureLimit, int reportLimit,
                                           int outstandingHighWater, int downstreamHighWater,
                                           long limitChanges, long collectionEstimateNanos,
                                           long deliveryWaitEstimateNanos, long lastLimitChangeNanos,
                                           long totalCapacitySkips) {}

    @Internal
    public ReportAllocationPressure reportAllocationPressure() {
        synchronized (admission) {
            return new ReportAllocationPressure(totalReportCapacity, captureLimit(), reportLimit(),
                    totalReportHighWater, downstreamReportHighWater,
                    reportAllocation == null ? 0 : reportAllocation.limitChanges,
                    reportAllocation == null ? 0 : reportAllocation.collectionEstimateNanos,
                    reportAllocation == null ? 0 : reportAllocation.deliveryWaitEstimateNanos,
                    reportAllocation == null ? 0 : reportAllocation.lastLimitChangeNanos,
                    totalCapacitySkips);
        }
    }

    private int captureLimit() {
        return reportAllocation == null ? settings.reportCaptureCapacity() : totalReportCapacity - reportAllocation.reportLimit;
    }

    private int reportLimit() {
        return reportAllocation == null ? settings.reportCapacity() : reportAllocation.reportLimit;
    }

    private int candidateReportCount() {
        return reportProducers - (settings.reportCaptureCapacity() == 0 ? baselineReports : 0);
    }

    public int reportQueueDepth() {
        return reports.getQueue().size();
    }

    public long reportDrainTimeoutCount() {
        return reportDrainTimeouts.sum();
    }

    public double currentSampleRate() {
        RuntimeConfiguration configuration = configuration(false);
        return !configuration.enabled() || closed ? 0 : adaptive == null
                ? configuration.sampleRate() : adaptive.rate(configuration.sampleRate());
    }

    public long samplingDecisionCount(SamplingDecision decision) {
        return samplingDecisions.get(decision).sum();
    }

    public long samplingAdjustmentCount(boolean increase) {
        return adaptive == null ? 0 : increase ? adaptive.increases() : adaptive.decreases();
    }

    public long comparisonTargetCount() {
        return comparisonTargets.sum();
    }

    public long adaptiveRateExclusionCount() {
        return adaptiveRateExclusions.sum();
    }

    public long invalidSampleRateCount() {
        return invalidSampleRates.sum();
    }

    public long deliveredValidComparisonCount() {
        return deliveredValidComparisons.sum();
    }

    public long sampledBaselineFailureCount() {
        return sampledBaselineFailures.sum();
    }

    public long candidateSubmissionCount() {
        return candidateSubmissions.sum();
    }

    public int candidateQueueDepth() {
        synchronized (gate) {
            return candidates.getQueue().size() + waitingAsync.size();
        }
    }

    public int activeCandidateCount() {
        synchronized (gate) {
            if (activeAsync == 0) {
                return candidates.getActiveCount();
            }
            int active = activeAsync;
            for (Job job : pending) {
                if (!job.async && job.queueNanos != null) {
                    active++;
                }
            }
            return active;
        }
    }

    public static <T, E extends Throwable> T recordStep(ShadowStep step, StepInvocation<T, E> invocation) throws E {
        Trace trace = CURRENT_TRACE.get();
        return trace == null ? invocation.proceed() : trace.annotatedStep(step, null, null, invocation);
    }

    /** A binding definition accepts invocation metadata only from its configured interceptor's recorder. */
    @Internal
    public static final class StepRecorder {
        public <T, E extends Throwable> T record(ShadowStep step, Class<?> targetClass, Method method,
                                                 StepInvocation<T, E> invocation) throws E {
            return record(step, targetClass, method, null, invocation);
        }

        public <T, E extends Throwable> T record(ShadowStep step, Class<?> targetClass, Method method, Object beanProxy,
                                                 StepInvocation<T, E> invocation) throws E {
            Trace trace = CURRENT_TRACE.get();
            return trace == null ? invocation.proceed()
                    : trace.annotatedStep(step, this, new RemoteTrace.MethodBinding(targetClass, method, beanProxy), invocation);
        }
    }

    private <I, O, E extends Exception> Execution<O> execute(String span, I input, Operation<I, O, E> stage,
                                                            RemoteTrace.Definition definition) throws E {
        if (!telemetry.enabled()) {
            return execute(input, stage, definition);
        }
        return telemetry.run(span, () -> {
            try {
                return execute(input, stage, definition);
            } finally {
                ExternalReplay.Tape tape = ExternalReplay.active();
                if (tape != null && tape.hasEntries()) {
                    telemetry.markExternalReplay();
                }
            }
        });
    }

    private <I, O, E extends Exception> O executeUnmeasured(I input, Operation<I, O, E> baseline) throws E {
        return ExternalReplay.record(null, () -> telemetry.enabled()
                ? telemetry.run("shadow.as_is", () -> runStage(input, baseline, unmeasured))
                : runStage(input, baseline, unmeasured));
    }

    private <I, O, E extends Exception> Execution<O> execute(I input, Operation<I, O, E> stage,
                                                            RemoteTrace.Definition definition) throws E {
        Map<String, Policy> policies = definition == null ? settings.steps() : definition.steps();
        Trace trace = new Trace(policies, settings.maxMeasuredSteps(), clock, definition, telemetry);
        Mode mode = finalPolicy(definition).mode();
        long start = mode.timeEnabled() ? clock.getAsLong() : 0;
        O result = runStage(input, stage, trace);
        Long nanos = mode.timeEnabled() ? clock.getAsLong() - start : null;
        return new Execution<>(trace, result, nanos);
    }

    private Policy finalPolicy(RemoteTrace.Definition definition) {
        return definition == null ? settings.finalPolicy() : definition.finalPolicy();
    }

    private static <I, O, E extends Exception> O runStage(I input, Operation<I, O, E> stage, Trace trace) throws E {
        Trace previous = CURRENT_TRACE.get();
        CURRENT_TRACE.set(trace);
        try {
            return stage.run(input, trace);
        } finally {
            if (previous == null) {
                CURRENT_TRACE.remove();
            } else {
                CURRENT_TRACE.set(previous);
            }
        }
    }

    private void submit(Job job, ReportSlot slot) {
        synchronized (gate) {
            job.ticket = slot.ticket;
            submitReserved(job);
            slot.handOff();
        }
    }

    private void submitReserved(Job job) {
        if (closed) {
            job.publish(failure(job.operation, Status.CLOSED, null, false));
            return;
        }
        RemoteTrace.Circuit circuit = job instanceof RemoteJob remote ? remote.circuit : job.localCircuit;
        if (circuit != null) {
            boolean rejected;
            try {
                rejected = circuit.rejectAdmission();
            } catch (RuntimeException | LinkageError | AssertionError failure) {
                job.publish(failure(job.operation, job.circuitFailure(), null, false));
                return;
            }
            if (rejected) {
                job.publish(failure(job.operation, job.circuitOpen(), null, false));
                return;
            }
        }
        if (pending.size() >= settings.queueCapacity()
                && candidates.getQueue().remainingCapacity() <= waitingAsync.size()) {
            reclaimExpiredCandidates();
        }
        job.submittedAt = clock.getAsLong();
        if (job.async) {
            if (activeAsync >= settings.workers() && candidates.getQueue().remainingCapacity() <= waitingAsync.size()) {
                job.publish(failure(job.operation, Status.SATURATED, null, false));
                return;
            }
            waitingAsync.addLast(job);
        } else if (!waitingAsync.isEmpty() && candidates.getQueue().remainingCapacity() <= waitingAsync.size()) {
            job.publish(failure(job.operation, Status.SATURATED, null, false));
            return;
        }
        pending.add(job);
        long remaining = timeoutNanos - (clock.getAsLong() - job.submittedAt);
        long now = System.nanoTime();
        job.expiresAt = now + Math.max(0, remaining);
        armCandidateExpiration(job.expiresAt, now);
        if (!job.async) {
            // Arm the deadline before waking a worker that needs the same gate.
            try {
                candidates.execute(job.task);
            } catch (RejectedExecutionException full) {
                pending.remove(job);
                job.publish(failure(job.operation, Status.SATURATED, null, false));
                return;
            }
        }
        job.admitted = true;
        candidateSubmissions.increment();
        if (job.async) {
            drainAsync();
        }
    }

    private void drainAsync() {
        if (closed || drainingAsync) {
            return;
        }
        drainingAsync = true;
        try {
            while (activeAsync < settings.workers() && !waitingAsync.isEmpty()) {
                Job next = waitingAsync.removeFirst();
                if (clock.getAsLong() - next.submittedAt >= timeoutNanos) {
                    finish(next, timeout(next), false);
                    continue;
                }
                next.activeAsync = true;
                activeAsync++;
                try {
                    candidates.execute(next.task);
                } catch (RejectedExecutionException full) {
                    finish(next, failure(next.operation, Status.SATURATED, null, false), false);
                }
            }
        } finally {
            drainingAsync = false;
        }
    }

    private void reclaimExpiredCandidates() {
        long now = clock.getAsLong();
        for (Job queued : List.copyOf(pending)) {
            if (now - queued.submittedAt < timeoutNanos) {
                break;
            }
            if (queued.queueNanos == null && (waitingAsync.remove(queued) || candidates.remove(queued.task))) {
                queued.task.cancel(false);
                finish(queued, timeout(queued), false);
            }
        }
    }

    private void armCandidateExpiration(long due, long now) {
        // Leave the alarm armed when a comparison finishes. It can service later deadlines
        // without waking the deadline thread on every submission and cancellation.
        if (candidateExpiration != null) {
            if (due - nextCandidateExpiration >= 0) {
                return;
            }
            candidateExpiration.cancel(false);
        }
        nextCandidateExpiration = due;
        candidateExpiration = deadlines.schedule(() -> expireCandidates(due), Math.max(0, due - now),
                TimeUnit.NANOSECONDS);
    }

    private void expireCandidates(long due) {
        synchronized (gate) {
            if (closed || candidateExpiration == null || due != nextCandidateExpiration) {
                return;
            }
            long now = System.nanoTime();
            for (Job job : List.copyOf(pending)) {
                if (job.expiresAt - now <= 0) {
                    finish(job, timeout(job), true);
                }
            }
            if (closed) {
                return;
            }
            if (due == nextCandidateExpiration) {
                candidateExpiration = null;
            }
            Job next = null;
            for (Job job : pending) {
                if (next == null || job.expiresAt - next.expiresAt < 0) {
                    next = job;
                }
            }
            if (next != null) {
                armCandidateExpiration(next.expiresAt, System.nanoTime());
            }
        }
    }

    private Report timeout(Job job) {
        Long queueNanos = job.queueNanos == null ? clock.getAsLong() - job.submittedAt : job.queueNanos;
        return failure(job.operation, Status.TIMED_OUT, queueNanos, job.queueNanos != null);
    }

    private void finish(Job job, Report report, boolean cancel) {
        finish(job, new Delivery(report), cancel);
    }

    private void finish(Job job, Delivery delivery, boolean cancel) {
        Report report = delivery.report();
        if (!pending.remove(job)) {
            return;
        }
        try {
            if (job instanceof RemoteJob remote) {
                remote.completeAttempt(report.status() == Status.TIMED_OUT ? Health.FAILURE : Health.IGNORED);
            } else if (job.localAttempt != null) {
                job.localAttempt.complete(switch (report.status()) {
                    case TIMED_OUT, CANDIDATE_FAILED -> Health.FAILURE;
                    case COMPARED, COMPARATOR_FAILED, REQUIRED_STEPS_MISSING, STEP_BINDING_MISMATCH -> Health.SUCCESS;
                    default -> Health.IGNORED;
                });
            }
        } catch (RuntimeException | LinkageError | AssertionError ignored) {
            // A circuit callback cannot prevent publication of an already settled result.
        }
        if (job.async) {
            if (!job.activeAsync) {
                waitingAsync.remove(job);
            } else if (!cancel || !job.asyncStarted || closed) {
                job.releaseAsyncWorker();
            }
        }
        job.publish(delivery);
        if (cancel) {
            job.task.cancel(true);
            candidates.remove(job.task);
            if (job instanceof RemoteJob remote && remote.request != null) {
                remote.request.cancel(true);
            }
        }
        if (job.async) {
            drainAsync();
        }
    }

    private void reportProducerFinished() {
        if (--reportProducers == 0 && closed) {
            reports.shutdown();
        }
    }

    private static UUID comparisonId(AtomicReference<UUID> reference) {
        UUID existing = reference.get();
        if (existing != null) {
            return existing;
        }
        UUID generated = UUID.randomUUID();
        // The deadline can publish before transmission starts. Both workers must use the same ID.
        UUID assigned = reference.compareAndExchange(null, generated);
        return assigned == null ? generated : assigned;
    }

    private void enqueueReport(Report report, AtomicReference<UUID> id, Long httpNanos,
                               List<StepBindingMismatch> sourceMismatches, List<Report.FieldChange> differences,
                               List<ComparisonRules.Applied> appliedRules, ComparisonWindows.Ticket ticket,
                               long serviceNanos, long elapsedBeforeDelivery) {
        outcomes.get(report.status()).increment();
        // Each producer holds a slot, so the bounded report queue always has room here.
        long enqueued = System.nanoTime();
        synchronized (admission) {
            if (serviceNanos > 0) {
                adaptive.completed(clock.getAsLong(), serviceNanos);
            }
            switch (report.status()) {
                case CLOSED, LOCAL_CIRCUIT_OPEN, REMOTE_CIRCUIT_OPEN, CANDIDATE_SIDE_EFFECT_BLOCKED -> { }
                case SATURATED -> adaptiveFeedback(true, true);
                case COMPARED -> adaptiveFeedback(false, report.finalCheck() != null
                        && report.finalCheck().value() == Verdict.ERROR);
                default -> adaptiveFeedback(false, true);
            }
            deliveryReportHighWater = Math.max(deliveryReportHighWater, outstandingReports - baselineReports
                    - candidateReportCount() + 1);
            if (reportsStopped) {
                // A baseline can return after close() has already stopped the report worker.
                discardedReports++;
                outstandingReports--;
                reportProducerFinished();
                return;
            }
            reports.execute(() -> {
                long started = System.nanoTime();
                long deliveredAt = 0;
                boolean delivered = false;
                boolean valid = false;
                try {
                    collector.collect(id == null && sourceMismatches.isEmpty() ? report
                            : withComparisonMetadata(report, id == null ? null : comparisonId(id), httpNanos,
                                    sourceMismatches), differences, appliedRules);
                    if (elapsedBeforeDelivery >= 0) {
                        deliveredAt = System.nanoTime();
                    }
                    if (ticket != null) {
                        ticket.report(report);
                    }
                    valid = CutoverReadiness.valueVerdict(report) != Verdict.EXCLUDED;
                    delivered = true;
                } catch (Throwable failure) {
                    if (ticket != null) {
                        ticket.end(ComparisonWindows.Count.COLLECTOR_ERROR);
                    }
                } finally {
                    long finished = System.nanoTime();
                    synchronized (admission) {
                        // Settle the outcome with the reservation so close() counts each report once.
                        if (delivered) {
                            deliveredReports.increment();
                            if (valid) {
                                deliveredValidComparisons.increment();
                            }
                        } else if (reportsStopped) {
                            // close() interrupted this report, so it is undelivered rather than a collector failure.
                            discardedReports++;
                        } else {
                            collectorFailures.increment();
                            adaptiveFeedback(true, null);
                        }
                        maxDeliveryWaitNanos = Math.max(maxDeliveryWaitNanos, started - enqueued);
                        maxCollectionNanos = Math.max(maxCollectionNanos, finished - started);
                        if (deliveredAt != 0) {
                            long elapsed = elapsedBeforeDelivery + (deliveredAt - enqueued);
                            timedDeliveries++;
                            totalDeliveryNanos += elapsed;
                            maxEndToEndDeliveryNanos = Math.max(maxEndToEndDeliveryNanos, elapsed);
                        }
                        outstandingReports--;
                        if (reportAllocation != null) {
                            reportAllocation.collected(finished, finished - started, started - enqueued);
                        }
                    }
                }
            });
            reportProducerFinished();
        }
    }

    private final class ReportSlot implements AutoCloseable {
        private final Sampling sampling;
        private final double probability;
        private final Selection selection;
        private final ComparisonWindows.Ticket ticket;
        private boolean capturing = true;
        private boolean accepted = settings.reportCaptureCapacity() == 0;
        private boolean handedOff;

        ReportSlot(Sampling sampling, double probability, Selection selection, ComparisonWindows.Ticket ticket) {
            this.sampling = sampling;
            this.probability = probability;
            this.selection = selection;
            this.ticket = ticket;
        }

        boolean begin() {
            return !accepted || observe(sampling, probability, selection);
        }

        void baselineFinished(boolean failed) {
            Selection outcome = selection;
            boolean staged = settings.reportCaptureCapacity() > 0;
            synchronized (admission) {
                if (reportAllocation != null) {
                    reportAllocation.observeReport(System.nanoTime(), baselineReports, outstandingReports - baselineReports + 1);
                }
                if (staged) {
                    if (closed) {
                        outcome = Selection.DISABLED;
                    } else if (outstandingReports - baselineReports >= reportLimit()) {
                        adaptiveFeedback(true, null);
                        reportCapacitySkips++;
                        samplingDecisions.get(SamplingDecision.REPORT_CAPACITY_SKIP).increment();
                        outcome = Selection.REPORT_CAPACITY_SKIP;
                    } else {
                        reportProducers++;
                        samplingDecisions.get(SamplingDecision.SELECTED).increment();
                        accepted = true;
                    }
                }
                if (accepted) {
                    capturing = false;
                    baselineReports--;
                    downstreamReportHighWater = Math.max(downstreamReportHighWater, outstandingReports - baselineReports);
                    candidateReportHighWater = Math.max(candidateReportHighWater, candidateReportCount());
                }
            }
            if (staged) {
                if (ticket != null && !accepted) {
                    if (failed) {
                        ticket.end(ComparisonWindows.Count.SKIPPED_BASELINE_ERROR);
                    }
                    ticket.end(outcome == Selection.DISABLED ? ComparisonWindows.Count.BLOCKED
                            : ComparisonWindows.Count.CAPACITY_SKIP);
                }
                observe(sampling, probability, outcome);
            }
        }

        void publish(Report report) {
            publish(report, null);
        }

        void publish(Report report, AtomicReference<UUID> id) {
            synchronized (gate) {
                handOff();
                enqueueReport(report, id, null, List.of(), List.of(), List.of(), ticket, 0, -1);
            }
        }

        private void handOff() {
            handedOff = true;
            if (selection == Selection.RESERVED) {
                adaptive.release();
            }
        }

        @Override
        public void close() {
            if (!handedOff) {
                synchronized (admission) {
                    if (capturing) {
                        baselineReports--;
                    }
                    if (capturing || accepted) {
                        outstandingReports--;
                    }
                    if (accepted) {
                        reportProducerFinished();
                    }
                }
                if (selection == Selection.RESERVED) {
                    synchronized (gate) {
                        adaptive.release();
                    }
                }
            }
        }
    }

    private Snapshot snapshot(Execution<?> execution, Policy policy) {
        Object value = policy.mode().valueEnabled() ? execution.result() : null;
        return new Snapshot(new Observation(policy, 1, value, execution.nanos(), true),
                execution.trace().observations());
    }

    private Report compareExecutions(String operation, Snapshot baseline, Snapshot candidate, long queueNanos,
                                     RemoteTrace.Definition definition, boolean replayed, Set<ComparisonRules.Applied> applied) {
        Map<Key, Observation> baselineSteps = baseline.steps();
        Map<Key, Observation> candidateSteps = candidate.steps();
        if (baselineSteps.isEmpty() && candidateSteps.isEmpty() && definition == null) {
            Check finalCheck = check(operation, null, baseline.result(), candidate.result(), replayed, applied);
            Status status = finalCheck.value() == Verdict.ERROR ? Status.COMPARATOR_FAILED : Status.COMPARED;
            return new Report(operation, status, queueNanos, true, finalCheck, List.of(), null, null,
                    List.of(), List.of(), replayed);
        }
        Set<Key> keys = new LinkedHashSet<>(baselineSteps.keySet());
        keys.addAll(candidateSteps.keySet());
        for (Key key : keys) {
            Observation left = baselineSteps.get(key);
            Observation right = candidateSteps.get(key);
            if (left != null && right != null && left.count() == 1 && right.count() == 1
                    && !left.policy().equals(right.policy())) {
                return failure(operation, Status.COLLECTION_FAILED, queueNanos, true);
            }
        }
        Check finalCheck = check(operation, null, baseline.result(), candidate.result(), replayed, applied);
        List<Check> steps = new ArrayList<>(keys.size());
        for (Key key : keys) {
            steps.add(check(operation, key, baselineSteps.get(key), candidateSteps.get(key), replayed, applied));
        }
        boolean failed = finalCheck.value() == Verdict.ERROR || steps.stream().anyMatch(step -> step.value() == Verdict.ERROR);
        List<RequiredStepGap> gaps = definition == null ? List.of() : requiredGaps(definition, keys,
                baselineSteps.keySet(), candidateSteps.keySet());
        Status status = failed ? Status.COMPARATOR_FAILED
                : gaps.isEmpty() ? Status.COMPARED : Status.REQUIRED_STEPS_MISSING;
        return new Report(operation, status, queueNanos, true, finalCheck, steps, null, null, gaps, List.of(), replayed);
    }

    private static List<RequiredStepGap> requiredGaps(RemoteTrace.Definition definition, Set<Key> keys,
                                                     Set<Key> baseline, Set<Key> candidate) {
        if (definition.requiredSteps().isEmpty()) {
            return List.of();
        }
        Set<String> source = new HashSet<>();
        Set<String> target = new HashSet<>();
        for (Key key : keys) {
            if (baseline.contains(key)) {
                source.add(key.stepId());
            }
            if (candidate.contains(key)) {
                target.add(key.stepId());
            }
        }
        List<RequiredStepGap> gaps = null;
        for (String step : definition.requiredSteps()) {
            boolean sourceMissing = !source.contains(step);
            boolean targetMissing = !target.contains(step);
            if (sourceMissing || targetMissing) {
                MissingSide side = sourceMissing && targetMissing ? MissingSide.BOTH
                        : sourceMissing ? MissingSide.SOURCE : MissingSide.TARGET;
                if (gaps == null) {
                    gaps = new ArrayList<>();
                }
                gaps.add(new RequiredStepGap(step, side, definition.steps().get(step).mode()));
            }
        }
        if (gaps == null) {
            return List.of();
        }
        gaps.sort(Comparator.comparing(RequiredStepGap::stepId));
        return gaps;
    }

    private Check check(String operation, Key key, Observation baseline, Observation candidate, boolean replayed,
                        Set<ComparisonRules.Applied> applied) {
        Policy policy = (baseline == null ? candidate : baseline).policy();
        int baselineCount = baseline == null ? 0 : baseline.count();
        int candidateCount = candidate == null ? 0 : candidate.count();
        Structure structure = Structure.MATCHED;
        if (baselineCount > 1 || candidateCount > 1) {
            structure = Structure.DUPLICATE;
        } else if (baselineCount == 0) {
            structure = Structure.EXTRA;
        } else if (candidateCount == 0) {
            structure = Structure.MISSING;
        }
        Verdict value = policy.mode().valueEnabled() ? Verdict.EXCLUDED : Verdict.DISABLED;
        Verdict time = policy.mode().timeEnabled() ? Verdict.EXCLUDED : Verdict.DISABLED;
        Timing timing = null;
        if (structure == Structure.MATCHED && baseline.succeeded() && candidate.succeeded()) {
            if (policy.mode().valueEnabled()) {
                try {
                    value = comparator.matches(operation, key, baseline.value(), candidate.value(), applied::add)
                            ? Verdict.MATCH : Verdict.MISMATCH;
                } catch (Throwable failure) {
                    value = Verdict.ERROR;
                }
            }
            if (policy.mode().timeEnabled() && !replayed) {
                timing = new Timing(baseline.nanos(), candidate.nanos());
                time = policy.regressed(timing.baselineNanos(), timing.candidateNanos())
                        ? Verdict.REGRESSION : Verdict.WITHIN_TOLERANCE;
            }
        }
        return new Check(key, structure, baselineCount, candidateCount, value, time, timing);
    }

    private static Report failure(String operation, Status status, Long queueNanos, boolean candidateStarted) {
        return new Report(operation, status, queueNanos, candidateStarted, null, List.of());
    }

    /**
     * Stops comparisons and waits up to the report drain timeout for the collector. When reports remain, discards the
     * queue, interrupts the collector and waits up to 250 ms more. A collector that ignores interruption keeps its
     * daemon thread until it returns.
     */
    @Override
    public void close() {
        synchronized (gate) {
            if (closed) {
                return;
            }
            closed = true;
            for (Job job : List.copyOf(pending)) {
                finish(job, failure(job.operation, Status.CLOSED, job.queueNanos, job.queueNanos != null), true);
            }
            candidates.shutdownNow();
            synchronized (admission) {
                activeReplayTapes.forEach(ExternalReplay.Tape::expireRecording);
                deadlines.shutdownNow();
                if (reportProducers == 0) {
                    reports.shutdown();
                }
            }
        }
        if (Thread.currentThread() != reportThread) {
            try {
                if (!reports.awaitTermination(settings.reportDrainTimeout().toNanos(), TimeUnit.NANOSECONDS)) {
                    reportDrainTimeouts.increment();
                    stopReports();
                    reports.awaitTermination(REPORT_STOP_GRACE_NANOS, TimeUnit.NANOSECONDS);
                }
            } catch (InterruptedException interrupted) {
                stopReports();
                Thread.currentThread().interrupt();
            }
        }
        synchronized (admission) {
            shutdownUndeliveredReports = outstandingReports + discardedReports;
        }
    }

    private void stopReports() {
        synchronized (admission) {
            reportsStopped = true;
            int discarded = reports.shutdownNow().size();
            discardedReports += discarded;
            outstandingReports -= discarded;
        }
    }

    private static ThreadPoolExecutor pool(int workers, int capacity, String threadNames) {
        return new ThreadPoolExecutor(workers, workers, 0, TimeUnit.NANOSECONDS, new ArrayBlockingQueue<>(capacity),
                threads(threadNames), new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory threads(String prefix) {
        var sequence = new AtomicLong();
        return task -> {
            var thread = new Thread(null, task, prefix + sequence.incrementAndGet(), 0, false);
            thread.setDaemon(true);
            return thread;
        };
    }

    private record Execution<O>(Trace trace, O result, Long nanos) {
    }

    private record Snapshot(Observation result, Map<Key, Observation> steps) {
    }

    private abstract class RemoteJob extends Job implements RemoteTrace.Transmission {
        final RemoteTrace.Circuit circuit;
        private RemoteTrace.Attempt attempt;
        private Future<?> request;

        RemoteJob(String operation, AtomicReference<UUID> id, List<StepBindingMismatch> mismatches,
                  RemoteTrace.Circuit circuit, ExternalReplay.Tape tape) {
            super(operation, id, mismatches, tape);
            this.circuit = circuit;
        }

        @Override
        public ExternalReplay.Payload externalReplay() {
            return tape == null ? null : tape.payload();
        }

        @Override
        public <T> T begin(Supplier<T> dispatch) {
            synchronized (gate) {
                if (!canDispatch()) {
                    return null;
                }
                if (circuit != null && attempt == null) {
                    attempt = circuit.acquire();
                    if (!canDispatch()) {
                        return null;
                    }
                    if (attempt == null) {
                        finish(this, failure(operation, Status.REMOTE_CIRCUIT_OPEN, queueNanos, false), false);
                        return null;
                    }
                }
                return dispatch.get();
            }
        }

        @Override
        public <T> CompletableFuture<T> beginAsync(Supplier<CompletableFuture<T>> dispatch) {
            return begin(() -> {
                CompletableFuture<T> sent = dispatch.get();
                request = sent;
                return sent;
            });
        }

        @Override
        public void beginTask(Supplier<Future<?>> dispatch) {
            synchronized (gate) {
                if (canDispatch()) {
                    request = dispatch.get();
                }
            }
        }

        private boolean canDispatch() {
            if (!pending.contains(this)) {
                return false;
            }
            if (clock.getAsLong() - submittedAt >= timeoutNanos) {
                finish(this, timeout(this), async);
                return false;
            }
            return true;
        }

        final void complete(Health health) {
            if (circuit == null) {
                return;
            }
            synchronized (gate) {
                completeAttempt(clock.getAsLong() - submittedAt >= timeoutNanos ? Health.FAILURE : health);
            }
        }

        private void completeAttempt(Health health) {
            RemoteTrace.Attempt current = attempt;
            attempt = null;
            if (current != null) {
                current.complete(health);
            }
        }
    }

    private record Delivery(Report report, List<Report.FieldChange> differences,
                            List<ComparisonRules.Applied> appliedRules) {
        Delivery(Report report) {
            this(report, List.of(), List.of());
        }
    }

    private abstract class Job {
        private ComparisonWindows.Ticket ticket;
        final String operation;
        final AtomicReference<UUID> id;
        final List<StepBindingMismatch> sourceMismatches;
        final ExternalReplay.Tape tape;
        final RemoteTrace.Circuit localCircuit;
        RemoteTrace.Attempt localAttempt;
        final Context context = telemetry.current();
        volatile Long httpNanos;
        final FutureTask<Void> task = new FutureTask<>(this::run, null);
        boolean async;
        boolean activeAsync;
        boolean asyncStarted;
        boolean admitted;
        long submittedAt;
        long expiresAt;
        Long queueNanos;

        Job(String operation, AtomicReference<UUID> id, List<StepBindingMismatch> sourceMismatches,
            ExternalReplay.Tape tape) {
            this(operation, id, sourceMismatches, tape, null);
        }

        Job(String operation, AtomicReference<UUID> id, List<StepBindingMismatch> sourceMismatches,
            ExternalReplay.Tape tape, RemoteTrace.Circuit localCircuit) {
            this.operation = operation;
            this.localCircuit = localCircuit;
            this.id = id;
            this.sourceMismatches = sourceMismatches;
            this.tape = tape;
        }

        Status circuitOpen() {
            return localCircuit == null ? Status.REMOTE_CIRCUIT_OPEN : Status.LOCAL_CIRCUIT_OPEN;
        }

        Status circuitFailure() {
            return localCircuit == null ? Status.REMOTE_CIRCUIT_FAILED : Status.LOCAL_CIRCUIT_FAILED;
        }

        void publish(Report report) {
            publish(new Delivery(report));
        }

        void publish(Delivery delivery) {
            if (tape != null) {
                tape.close();
            }
            long serviceNanos = 0;
            if (adaptive != null && adaptive.configured() && queueNanos != null
                    && delivery.report().status() == Status.COMPARED) {
                serviceNanos = clock.getAsLong() - submittedAt - queueNanos;
            }
            long elapsedBeforeDelivery = admitted ? Math.max(0, clock.getAsLong() - submittedAt) : -1;
            enqueueReport(delivery.report(), id, httpNanos, sourceMismatches, delivery.differences(),
                    delivery.appliedRules(), ticket, serviceNanos, elapsedBeforeDelivery);
        }

        final Delivery compareResult(Snapshot baseline, Snapshot candidate, RemoteTrace.Definition definition, boolean replayed) {
            Set<ComparisonRules.Applied> applied = new LinkedHashSet<>();
            Report report = compareExecutions(operation, baseline, candidate, queueNanos, definition, replayed, applied);
            List<ComparisonRules.Applied> rules = List.copyOf(applied);
            if (report.finalCheck() != null && report.finalCheck().value() == Verdict.MISMATCH) {
                try {
                    return new Delivery(report, List.copyOf(comparator.differences(operation, baseline.result().value(),
                            candidate.result().value())), rules);
                } catch (RuntimeException | LinkageError | AssertionError ignored) {
                    // Diagnostic collection must not affect the comparison verdict.
                }
            }
            return new Delivery(report, List.of(), rules);
        }

        abstract Delivery runCandidate();

        void startAsync() {
            throw new UnsupportedOperationException();
        }

        private void run() {
            synchronized (gate) {
                if (!pending.contains(this)) {
                    return;
                }
                long elapsed = clock.getAsLong() - submittedAt;
                if (elapsed >= timeoutNanos) {
                    finish(this, timeout(this), false);
                    return;
                }
                if (skipsLateWork() && runTimes.skip(operation, clock.getAsLong(), elapsed, timeoutNanos,
                        this::otherCandidates)) {
                    finish(this, timeout(this), false);
                    return;
                }
                queueNanos = elapsed;
                asyncStarted = async;
                if (localCircuit != null) {
                    try {
                        localAttempt = localCircuit.acquire();
                    } catch (RuntimeException | LinkageError | AssertionError failure) {
                        finish(this, failure(operation, circuitFailure(), queueNanos, false), false);
                        return;
                    }
                    if (localAttempt == null) {
                        finish(this, failure(operation, circuitOpen(), queueNanos, false), false);
                        return;
                    }
                }
                if (!async) {
                    busyWorkers++;
                }
            }
            if (async) {
                try (var ignored = ShadowTelemetry.restore(context)) {
                    startAsync();
                }
                return;
            }
            Delivery delivery = null;
            try {
                delivery = runWithContext();
            } finally {
                synchronized (gate) {
                    busyWorkers--;
                    if (delivery != null) {
                        settle(delivery);
                    }
                }
            }
        }

        /** Reads the jobs instead of the executor queue, which a free worker may not have emptied yet. */
        private CandidateRunTimes.Load otherCandidates() {
            long now = clock.getAsLong();
            List<CandidateRunTimes.Running> running = new ArrayList<>();
            List<CandidateRunTimes.Waiting> waiting = new ArrayList<>();
            // LOCAL candidates start in order, so the running ones come first.
            for (Job job : pending) {
                if (job == this || job.async) {
                    continue;
                }
                long elapsed = now - job.submittedAt;
                if (job.queueNanos != null) {
                    running.add(new CandidateRunTimes.Running(job.operation, elapsed - job.queueNanos,
                            timeoutNanos - elapsed));
                } else {
                    waiting.add(new CandidateRunTimes.Waiting(job.operation, elapsed));
                    if (waiting.size() == MAX_WAITING_CHECKED) {
                        break;
                    }
                }
            }
            // A candidate that timed out but has not returned still holds its worker.
            int stuck = busyWorkers - running.size();
            return new CandidateRunTimes.Load(settings.workers() - stuck, running, waiting);
        }

        final void settle(Report report) {
            settle(new Delivery(report));
        }

        final void settle(Delivery delivery) {
            synchronized (gate) {
                if (queueNanos != null && skipsLateWork()) {
                    runTimes.record(operation, clock.getAsLong() - submittedAt - queueNanos, pending.contains(this));
                }
                if (pending.contains(this)) {
                    if (clock.getAsLong() - submittedAt >= timeoutNanos) {
                        finish(this, timeout(this), false);
                    } else {
                        finish(this, delivery, false);
                    }
                } else if (async && activeAsync) {
                    releaseAsyncWorker();
                    drainAsync();
                }
            }
        }

        /** Circuit breakers need to see slow calls, so work behind one is never skipped early. */
        private boolean skipsLateWork() {
            return localCircuit == null && !(this instanceof RemoteJob);
        }

        void releaseAsyncWorker() {
            activeAsync = false;
            Shadow.this.activeAsync--;
        }

        private Delivery runWithContext() {
            if (context == null) {
                return runCandidate();
            }
            try (var ignored = ShadowTelemetry.restore(context)) {
                return runCandidate();
            }
        }
    }
}
