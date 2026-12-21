package local.shadow.boot;

import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import local.shadow.ComparisonWindows;
import local.shadow.DistributedReadiness;

/** Publishes and reads aggregate evidence on a worker separate from the comparison executors. */
public final class ReadinessWindows implements AutoCloseable {
    private final ReadinessWindowProperties properties;
    private final ComparisonWindows recorder;
    private final ReadinessWindowStore store;
    private final Clock clock;
    private final long width;
    private final long maxAge;
    private final TreeMap<Long, String> pending = new TreeMap<>();
    private final ScheduledExecutorService worker;
    private long frozen = -1;
    private long published = -1;
    private String generation;
    private Map<String, String> owners = Map.of();
    private long freshAfter;
    private volatile Snapshot snapshot;

    record Snapshot(long start, long assessed, long expires, long freshAfter, String evidenceStatus, boolean live,
                    DistributedReadiness.Result result) {
    }

    ReadinessWindows(ReadinessWindowProperties properties, ComparisonWindows recorder, ReadinessWindowStore store,
                     Clock clock) {
        this.properties = properties;
        this.recorder = recorder;
        this.store = store;
        this.clock = clock;
        width = properties.window().toMillis();
        maxAge = properties.refresh().toMillis() * 3;
        worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "shadow-readiness-windows");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(this::refresh, 0, properties.refresh().toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Returns the latest closed time window. Reads no files and makes no Redis calls. */
    public String latestJson() {
        long now = clock.millis();
        return json(latest(now), now);
    }

    /** Reads a retained aligned time window on an administrative thread. */
    public String historyJson(long start) {
        long latest = recorder.latestClosedStart();
        if (start < latest - (properties.historyWindows() - 1L) * width || start > latest || start % width != 0) {
            throw new IllegalArgumentException("Time window is outside retained readiness history");
        }
        long now = clock.millis();
        return json(assess(start, false, now, null, 0, "historical", Long.MAX_VALUE), now);
    }

    Snapshot latest() {
        return latest(clock.millis());
    }

    private Snapshot latest(long now) {
        long settledThrough = now - properties.settlement().toMillis();
        long start = settledThrough - Math.floorMod(settledThrough, width) - width;
        Snapshot current = snapshot;
        if (current != null && current.start == start && current.assessed <= now && now < current.expires) {
            return current;
        }
        return assess(start, true, now, null, current == null ? 0 : current.freshAfter, "expired", Long.MAX_VALUE);
    }

    private void refresh() {
        long now = clock.millis();
        long start = recorder.latestClosedStart();
        long earliest = start - (properties.historyWindows() - 1L) * width;
        try {
            long first = frozen < 0 ? start : Math.max(frozen + width, start - 2 * width);
            for (long window = first; window <= start; window += width) {
                var data = recorder.freeze(window);
                frozen = window;
                if (data.complete() || properties.backend() == ReadinessWindowProperties.Backend.MEMORY) {
                    pending.put(window, ReadinessWindowCodec.encode(data));
                }
            }
            pending.headMap(earliest, false).clear();
            if (store.renew()) {
                published = -1;
            }
            for (var entry : pending.tailMap(published, false).entrySet()) {
                store.publish(properties.instance(), entry.getKey(), entry.getValue());
                published = entry.getKey();
            }
            store.expire(earliest);
            long observed = clock.millis();
            var evidence = store.liveEvidence(properties.expectedInstances(), start);
            long completed = clock.millis();
            String state = "observed";
            if (properties.backend() == ReadinessWindowProperties.Backend.REDIS) {
                if (!evidence.owners().keySet().equals(properties.expectedInstances())) {
                    generation = null;
                    owners = Map.of();
                    state = "membership_unavailable";
                } else if (!evidence.generation().equals(generation) || !evidence.owners().equals(owners)) {
                    generation = evidence.generation();
                    owners = Map.copyOf(evidence.owners());
                    freshAfter = Math.max(freshAfter, completed);
                    state = "store_or_membership_changed";
                }
                if (state.equals("observed") && start < freshAfter) {
                    state = "awaiting_fresh_window";
                }
                if (state.equals("observed") && !evidence.windows().keySet().equals(properties.expectedInstances())) {
                    state = "evidence_missing";
                }
            }
            long leaseExpiry = evidence.leaseMillis() == Long.MAX_VALUE ? Long.MAX_VALUE
                    : observed + evidence.leaseMillis();
            snapshot = assess(start, true, completed, evidence, freshAfter, state, leaseExpiry);
        } catch (IOException | RuntimeException unavailable) {
            generation = null;
            owners = Map.of();
            snapshot = assess(start, true, clock.millis(), null, freshAfter, "store_unavailable", Long.MAX_VALUE);
        }
    }

    private Snapshot assess(long start, boolean live, long now, ReadinessWindowStore.LiveEvidence evidence,
                            long freshAfter, String state, long leaseExpiry) {
        var data = new HashMap<String, ComparisonWindows.Window>();
        var unavailable = new HashSet<String>();
        long expires = Math.min(Math.min(now + maxAge, leaseExpiry),
                start + width * 2 + properties.settlement().toMillis());
        if (live && state.equals("observed") && expires <= now) {
            state = "expired";
        }
        for (String id : properties.expectedInstances()) {
            if (live && !state.equals("observed")) {
                unavailable.add(id);
                continue;
            }
            try {
                String value = live ? evidence.windows().get(id) : store.read(id, start, false);
                if (ReadinessWindowStore.CONFLICT.equals(value)) {
                    unavailable.add(id);
                } else if (value != null) {
                    var window = ReadinessWindowCodec.decode(value);
                    if (live && id.equals(properties.instance()) && !recorder.startedBefore(start)) {
                        window = new ComparisonWindows.Window(window.start(), false, window.operations());
                    }
                    data.put(id, window);
                }
            } catch (IOException | RuntimeException invalid) {
                unavailable.add(id);
            }
        }
        var result = DistributedReadiness.assess(start, properties.expectedInstances(), properties.operations(),
                data, unavailable, properties.criteria());
        if (live && state.equals("observed") && properties.backend() == ReadinessWindowProperties.Backend.REDIS
                && result.instances().values().stream().map(item -> ((Map<?, ?>) item).get("state"))
                .anyMatch(status -> status.equals("invalid") || status.equals("unavailable"))) {
            state = "evidence_invalid";
            result = DistributedReadiness.assess(start, properties.expectedInstances(), properties.operations(),
                    Map.of(), properties.expectedInstances(), properties.criteria());
        }
        return new Snapshot(start, now, expires, freshAfter, state, live, result);
    }

    private String json(Snapshot value, long generated) {
        var criteria = properties.criteria();
        var report = new TreeMap<String, Object>();
        report.put("schema_version", 1);
        report.put("window_start_ms", value.start);
        report.put("window_end_ms", value.start + width);
        report.put("settlement_ms", properties.settlement().toMillis());
        report.put("assessed_at_ms", value.assessed);
        report.put("generated_at_ms", generated);
        report.put("expires_at_ms", value.expires);
        report.put("fresh_after_ms", value.freshAfter);
        report.put("evidence_status", value.evidenceStatus);
        report.put("live", value.live);
        report.put("deployment", properties.deployment());
        report.put("expected_instances", properties.expectedInstances().stream().sorted().toList());
        report.put("operations", properties.operations().stream().sorted().toList());
        report.put("criteria", Map.of("minimum_valid_comparisons", criteria.minimumValidComparisons(),
                "minimum_coverage_percent", criteria.minimumCoveragePercent(), "minimum_match_percent",
                criteria.minimumMatchPercent(), "maximum_error_percent", criteria.maximumErrorPercent(),
                "maximum_p95_increase_percent", criteria.maximumP95IncreasePercent()));
        report.put("decision", value.result.decision());
        report.put("aggregate", value.result.aggregate());
        report.put("instances", value.result.instances());
        return DistributedReadiness.json(Map.of("distributed_readiness", report));
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
