package local.shadow.boot;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import local.shadow.CandidateExecution;
import local.shadow.RemoteTrace;
import local.shadow.Report;
import local.shadow.Report.Check;
import local.shadow.Report.BindingReason;
import local.shadow.Report.Status;
import local.shadow.Report.Timing;
import local.shadow.Report.Verdict;
import local.shadow.Shadow;
import local.shadow.Shadow.SamplingDecision;
import local.shadow.boot.ShadowAutoConfiguration.ShadowMetrics;
import local.shadow.boot.RemoteCircuitBreaker.State;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;

@AutoConfiguration(
        afterName = {
                "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
                "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
                "org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration",
                "org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusMetricsExportAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration"
        },
        before = ShadowAutoConfiguration.class)
@ConditionalOnClass(MeterRegistry.class)
@ConditionalOnSingleCandidate(MeterRegistry.class)
@ConditionalOnProperty(prefix = "shadow.metrics", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ShadowMetricsAutoConfiguration {
    @Bean
    ShadowMetrics shadowMetrics(MeterRegistry registry,
                                @Value("${shadow.metrics.execution-histogram:false}") boolean executionHistogram,
                                @Value("${shadow.metrics.max-operation-tags:64}") int maxOperationTags,
                                @Value("${shadow.metrics.max-step-tags:64}") int maxStepTags) {
        if (maxOperationTags < 0 || maxOperationTags > 256 || maxStepTags < 0 || maxStepTags > 256) {
            throw new IllegalArgumentException("Set shadow.metrics.max-operation-tags and max-step-tags between 0 and 256");
        }
        return new MicrometerMetrics(registry, executionHistogram, maxOperationTags, maxStepTags,
                new HashSet<>(), new HashSet<>());
    }

    /**
     * Shares one engine read across the delivery meters in a scrape. A meter that already used the snapshot, or a
     * snapshot older than 100 ms, triggers a new read. Holds no engine reference because the meters track it weakly.
     */
    static final class DeliverySnapshot {
        private static final long MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
        private final LongSupplier nanos;
        private Shadow.ReportDelivery value;
        private long readAt;
        private int used;

        DeliverySnapshot(LongSupplier nanos) {
            this.nanos = nanos;
        }

        synchronized Shadow.ReportDelivery read(Shadow engine, int meter) {
            int bit = 1 << meter;
            long now = nanos.getAsLong();
            if (value == null || (used & bit) != 0 || now - readAt > MAX_AGE_NANOS) {
                value = engine.reportDelivery();
                readAt = now;
                used = 0;
            }
            used |= bit;
            return value;
        }
    }

    private record MicrometerMetrics(MeterRegistry registry, boolean executionHistogram, int maxOperationTags,
                                     int maxStepTags, Set<String> operations, Set<String> stepIds) implements ShadowMetrics {
        private synchronized boolean allowOperation(String operation) {
            return operation.length() <= 256
                    && (operations.contains(operation) || operations.size() < maxOperationTags && operations.add(operation));
        }

        private synchronized String stepScope(String stepId) {
            if (stepId.length() <= 128 && (stepIds.contains(stepId) || stepIds.size() < maxStepTags && stepIds.add(stepId))) {
                return "step." + stepId;
            }
            return "other";
        }

        @Override
        public void candidateBlocked(CandidateExecution.Boundary boundary) {
            registry.counter("shadow.remote.target.candidate.blocked", "boundary", boundary.name()).increment();
        }

        @Override
        public void bindTargetReplays(ReplayStore replays) {
            String prefix = "shadow.remote.target.replay.";
            Gauge.builder(prefix + "entries", replays, ReplayStore::size).register(registry);
            Gauge.builder(prefix + "capacity", replays, ReplayStore::capacity).register(registry);
            Gauge.builder(prefix + "peak", replays, ReplayStore::peak).register(registry);
            FunctionCounter.builder(prefix + "expired", replays, ReplayStore::expired).register(registry);
            FunctionCounter.builder(prefix + "rejected", replays, ReplayStore::duplicates)
                    .tag("reason", "duplicate").register(registry);
            FunctionCounter.builder(prefix + "rejected", replays, ReplayStore::full)
                    .tag("reason", "capacity").register(registry);
        }

        @Override
        public void bindRemoteAttempts(String operation, LongAdder attempts) {
            if (!allowOperation(operation)) {
                return;
            }
            FunctionCounter.builder("shadow.remote.http.attempts", attempts, LongAdder::sum)
                    .tag("operation", operation).register(registry);
        }

        @Override
        public void bindRemoteCircuit(String operation, RemoteCircuitBreaker circuit) {
            bindCircuit("shadow.remote.circuit.", operation, circuit);
        }

        @Override
        public void bindLocalCircuit(String operation, RemoteCircuitBreaker circuit) {
            bindCircuit("shadow.local.circuit.", operation, circuit);
        }

        private void bindCircuit(String prefix, String operation, RemoteCircuitBreaker circuit) {
            if (!allowOperation(operation)) {
                return;
            }
            Gauge.builder(prefix + "state", circuit, value -> value.state().ordinal())
                    .tag("operation", operation).register(registry);
            FunctionCounter.builder(prefix + "blocked", circuit, RemoteCircuitBreaker::blocked)
                    .tag("operation", operation).register(registry);
            bindTransition(prefix, operation, circuit, State.CLOSED, State.OPEN);
            bindTransition(prefix, operation, circuit, State.OPEN, State.HALF_OPEN);
            bindTransition(prefix, operation, circuit, State.HALF_OPEN, State.OPEN);
            bindTransition(prefix, operation, circuit, State.HALF_OPEN, State.CLOSED);
        }

        private void bindTransition(String prefix, String operation, RemoteCircuitBreaker circuit, State from, State to) {
            FunctionCounter.builder(prefix + "transitions", circuit, value -> value.transitions(from, to))
                    .tags("operation", operation, "from", from.name(), "to", to.name()).register(registry);
        }

        @Override
        public void bind(Shadow shadow) {
            for (Status status : Status.values()) {
                FunctionCounter.builder("shadow.outcomes", shadow, engine -> engine.outcomeCount(status))
                        .tag("status", status.name()).register(registry);
            }
            FunctionCounter.builder("shadow.collection.failures", shadow, Shadow::collectionFailureCount)
                    .register(registry);
            FunctionCounter.builder("shadow.collection.failures.by_cause", shadow, Shadow::reportRejectionCount)
                    .tag("cause", "submission_rejected").register(registry);
            FunctionCounter.builder("shadow.collection.failures.by_cause", shadow, Shadow::collectorFailureCount)
                    .tag("cause", "collector_failed").register(registry);
            FunctionCounter.builder("shadow.collection.delivered", shadow, Shadow::reportDeliveryCount)
                    .register(registry);
            FunctionCounter.builder("shadow.collection.drain.timeouts", shadow, Shadow::reportDrainTimeoutCount)
                    .register(registry);
            var delivery = new DeliverySnapshot(System::nanoTime);
            FunctionCounter.builder("shadow.collection.lost", shadow, engine -> delivery.read(engine, 0).lostReports())
                    .register(registry);
            Gauge.builder("shadow.collection.drain.undelivered", shadow,
                    engine -> delivery.read(engine, 1).undeliveredAtShutdown()).register(registry);
            FunctionTimer.builder("shadow.collection.delivery.end_to_end", shadow,
                    engine -> delivery.read(engine, 2).timedDeliveries(),
                    engine -> delivery.read(engine, 3).totalDeliveryNanos(), TimeUnit.NANOSECONDS)
                    .register(registry);
            Gauge.builder("shadow.collection.delivery.end_to_end.max", shadow,
                    engine -> delivery.read(engine, 4).maxDeliveryNanos() / 1e9)
                    .baseUnit("seconds").register(registry);
            Gauge.builder("shadow.collection.outstanding", shadow, Shadow::outstandingReportCount).register(registry);
            Gauge.builder("shadow.collection.queue.depth", shadow, Shadow::reportQueueDepth).register(registry);
            Gauge.builder("shadow.collection.baseline", shadow, engine -> engine.reportPressure().baseline())
                    .register(registry);
            Gauge.builder("shadow.collection.candidates", shadow, engine -> engine.reportPressure().candidates())
                    .register(registry);
            Gauge.builder("shadow.collection.delivery", shadow, engine -> engine.reportPressure().delivery())
                    .register(registry);
            Gauge.builder("shadow.collection.baseline.high_water", shadow, engine -> engine.reportPressure().baselineHighWater())
                    .register(registry);
            Gauge.builder("shadow.collection.candidates.high_water", shadow, engine -> engine.reportPressure().candidateHighWater())
                    .register(registry);
            Gauge.builder("shadow.collection.delivery.high_water", shadow, engine -> engine.reportPressure().deliveryHighWater())
                    .register(registry);
            FunctionCounter.builder("shadow.collection.capacity.skips", shadow, engine -> engine.reportPressure().captureCapacitySkips())
                    .tag("stage", "baseline").register(registry);
            FunctionCounter.builder("shadow.collection.capacity.skips", shadow, engine -> engine.reportPressure().reportCapacitySkips())
                    .tag("stage", "report").register(registry);
            String allocation = "shadow.collection.allocation.";
            Gauge.builder(allocation + "capacity", shadow, engine -> engine.reportAllocationPressure().capacity())
                    .register(registry);
            Gauge.builder(allocation + "capture.limit", shadow, engine -> engine.reportAllocationPressure().captureLimit())
                    .register(registry);
            Gauge.builder(allocation + "report.limit", shadow, engine -> engine.reportAllocationPressure().reportLimit())
                    .register(registry);
            Gauge.builder(allocation + "outstanding.high_water", shadow, engine -> engine.reportAllocationPressure().outstandingHighWater())
                    .register(registry);
            Gauge.builder(allocation + "report.high_water", shadow, engine -> engine.reportAllocationPressure().downstreamHighWater())
                    .register(registry);
            FunctionCounter.builder(allocation + "changes", shadow, engine -> engine.reportAllocationPressure().limitChanges())
                    .register(registry);
            FunctionCounter.builder(allocation + "total.skips", shadow, engine -> engine.reportAllocationPressure().totalCapacitySkips())
                    .register(registry);
            Gauge.builder(allocation + "service.estimate", shadow, engine -> engine.reportAllocationPressure().collectionEstimateNanos() / 1e9)
                    .baseUnit("seconds").register(registry);
            Gauge.builder(allocation + "wait.estimate", shadow, engine -> engine.reportAllocationPressure().deliveryWaitEstimateNanos() / 1e9)
                    .baseUnit("seconds").register(registry);
            Gauge.builder("shadow.collection.delivery.wait.max", shadow, engine -> engine.reportPressure().maxDeliveryWaitNanos() / 1e9)
                    .baseUnit("seconds").register(registry);
            Gauge.builder("shadow.collection.duration.max", shadow, engine -> engine.reportPressure().maxCollectionNanos() / 1e9)
                    .baseUnit("seconds").register(registry);
            Gauge.builder("shadow.sampling.rate", shadow, Shadow::currentSampleRate).register(registry);
            FunctionCounter.builder("shadow.comparison.targets", shadow, Shadow::comparisonTargetCount)
                    .register(registry);
            FunctionCounter.builder("shadow.comparison.valid", shadow, Shadow::deliveredValidComparisonCount)
                    .register(registry);
            FunctionCounter.builder("shadow.sampling.adaptive.rate.exclusions", shadow, Shadow::adaptiveRateExclusionCount)
                    .register(registry);
            FunctionCounter.builder("shadow.sampling.invalid.rates", shadow, Shadow::invalidSampleRateCount)
                    .register(registry);
            for (SamplingDecision decision : SamplingDecision.values()) {
                FunctionCounter.builder("shadow.sampling.decisions", shadow, engine -> engine.samplingDecisionCount(decision))
                        .tag("decision", decision.name()).register(registry);
            }
            FunctionCounter.builder("shadow.sampling.adjustments", shadow, engine -> engine.samplingAdjustmentCount(false))
                    .tag("direction", "decrease").register(registry);
            FunctionCounter.builder("shadow.sampling.adjustments", shadow, engine -> engine.samplingAdjustmentCount(true))
                    .tag("direction", "increase").register(registry);
            FunctionCounter.builder("shadow.sampling.baseline.failures", shadow, Shadow::sampledBaselineFailureCount)
                    .register(registry);
            FunctionCounter.builder("shadow.candidates.submitted", shadow, Shadow::candidateSubmissionCount)
                    .register(registry);
            Gauge.builder("shadow.candidates.queue.depth", shadow, Shadow::candidateQueueDepth).register(registry);
            Gauge.builder("shadow.candidates.active", shadow, Shadow::activeCandidateCount).register(registry);
        }

        @Override
        public void collect(Report report) {
            if (report.externalReplay()) {
                registry.counter("shadow.external.replay.comparisons").increment();
            }
            if (report.queueNanos() != null) {
                registry.timer("shadow.queue", "started", Boolean.toString(report.candidateStarted()))
                        .record(report.queueNanos(), TimeUnit.NANOSECONDS);
            }
            if (report.httpNanos() != null) {
                registry.timer("shadow.remote.http").record(report.httpNanos(), TimeUnit.NANOSECONDS);
            }
            if (report.finalCheck() != null) {
                recordCheck("final", report.finalCheck());
            }
            for (Check check : report.steps()) {
                recordCheck(stepScope(check.key().stepId()), check);
            }
            for (var gap : report.requiredStepGaps()) {
                String scope = stepScope(gap.stepId());
                registry.counter("shadow.required.missing", "scope", scope, "side", gap.missingSide().name())
                        .increment();
            }
            for (var mismatch : report.stepBindingMismatches()) {
                String scope = stepScope(mismatch.stepId());
                registry.counter("shadow.binding.mismatch", "scope", scope, "side", mismatch.side().name())
                        .increment();
                mismatch.sourceReasons().forEach(reason -> recordBindingReason(scope, "SOURCE", reason));
                mismatch.targetReasons().forEach(reason -> recordBindingReason(scope, "TARGET", reason));
            }
            report.forEachStructuralExclusion((step, check) -> {
                recordAxis(stepScope(step), "value", check.value());
                recordAxis(stepScope(step), "time", check.time());
            });
        }

        private void recordBindingReason(String scope, String side, BindingReason reason) {
            registry.counter("shadow.binding.mismatch.reason", "scope", scope, "side", side, "reason", reason.name())
                    .increment();
        }

        @Override
        public void capture(RemoteTrace trace) {
            if (!trace.bindingMismatches().isEmpty()) {
                return;
            }
            registry.counter("shadow.remote.target.captures").increment();
            recordCapture("final", trace.result());
            trace.steps().forEach((key, sample) -> recordCapture(stepScope(key.stepId()), sample));
        }

        @Override
        public void externalReplayCapture() {
            registry.counter("shadow.remote.target.external.replay.captures").increment();
        }

        private void recordCapture(String scope, RemoteTrace.Sample sample) {
            if (sample.nanos() != null) {
                registry.timer("shadow.remote.target.execution", "scope", scope)
                        .record(sample.nanos(), TimeUnit.NANOSECONDS);
            }
        }

        private void recordCheck(String scope, Check check) {
            recordAxis(scope, "value", check.value());
            recordAxis(scope, "time", check.time());
            registry.counter("shadow.structure", "scope", scope, "verdict", check.structure().name()).increment();
            Timing timing = check.timing();
            if (timing != null) {
                recordExecution(scope, "as-is", timing.baselineNanos());
                recordExecution(scope, "to-be", timing.candidateNanos());
            }
        }

        private void recordAxis(String scope, String axis, Verdict verdict) {
            registry.counter("shadow.checks", "scope", scope, "axis", axis, "verdict", verdict.name()).increment();
        }

        private void recordExecution(String scope, String side, long nanos) {
            Timer.builder("shadow.execution")
                    .tags("scope", scope, "side", side)
                    .publishPercentiles(0.50, 0.95, 0.99)
                    .register(registry)
                    .record(nanos, TimeUnit.NANOSECONDS);
            if (executionHistogram) {
                Timer.builder("shadow.execution.distribution")
                        .tags("scope", scope, "side", side)
                        .publishPercentileHistogram()
                        .register(registry)
                        .record(nanos, TimeUnit.NANOSECONDS);
            }
        }
    }
}
