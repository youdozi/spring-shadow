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
    private volatile Snapshot snapshot;

    record Snapshot(long start, long assessed, boolean live, DistributedReadiness.Result result) {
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
        return json(latest());
    }

    /** Reads a retained aligned time window on an administrative thread. */
    public String historyJson(long start) {
        long latest = recorder.latestClosedStart();
        if (start < latest - (properties.historyWindows() - 1L) * width || start > latest || start % width != 0) {
            throw new IllegalArgumentException("Time window is outside retained readiness history");
        }
        return json(assess(start, false, clock.millis(), false));
    }

    Snapshot latest() {
        long now = clock.millis();
        long start = recorder.latestClosedStart();
        Snapshot current = snapshot;
        if (current != null && current.start == start && current.assessed <= now && now - current.assessed < maxAge) {
            return current;
        }
        return assess(start, true, now, true);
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
            snapshot = assess(start, true, now, false);
        } catch (IOException | RuntimeException unavailable) {
            snapshot = assess(start, true, now, true);
        }
    }

    private Snapshot assess(long start, boolean live, long now, boolean storeUnavailable) {
        var data = new HashMap<String, ComparisonWindows.Window>();
        var unavailable = new HashSet<String>();
        for (String id : properties.expectedInstances()) {
            if (storeUnavailable) {
                unavailable.add(id);
                continue;
            }
            try {
                String value = store.read(id, start, live);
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
        return new Snapshot(start, now, live, DistributedReadiness.assess(start, properties.expectedInstances(),
                properties.operations(), data, unavailable, properties.criteria()));
    }

    private String json(Snapshot value) {
        var criteria = properties.criteria();
        var report = new TreeMap<String, Object>();
        report.put("schema_version", 1);
        report.put("window_start_ms", value.start);
        report.put("window_end_ms", value.start + width);
        report.put("settlement_ms", properties.settlement().toMillis());
        report.put("assessed_at_ms", value.assessed);
        report.put("expires_at_ms", Math.min(value.assessed + maxAge,
                value.start + width * 2 + properties.settlement().toMillis()));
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
