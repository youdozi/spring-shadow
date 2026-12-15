package local.shadow.boot;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

final class ReplayStore {
    private static final long RETENTION_NANOS = Duration.ofMinutes(1).toNanos();

    enum Admission { ACCEPTED, DUPLICATE, FULL }

    private final int capacity;
    private final LongSupplier clock;
    private final Map<UUID, Entry> entries = new HashMap<>();
    private final ArrayDeque<Entry> completed = new ArrayDeque<>();
    private int peak;
    private long expired;
    private long duplicates;
    private long full;

    ReplayStore(int capacity, LongSupplier clock) {
        this.capacity = capacity;
        this.clock = clock;
    }

    synchronized Admission reserve(UUID id) {
        expire();
        if (entries.containsKey(id)) {
            duplicates++;
            return Admission.DUPLICATE;
        }
        if (entries.size() == capacity) {
            full++;
            return Admission.FULL;
        }
        entries.put(id, new Entry(id));
        peak = Math.max(peak, entries.size());
        return Admission.ACCEPTED;
    }

    synchronized void complete(UUID id) {
        Entry entry = entries.get(id);
        entry.completionNanos = clock.getAsLong();
        completed.addLast(entry);
    }

    private void expire() {
        long now = clock.getAsLong();
        // Only completed calls enter the queue, ordered by completion under the same lock.
        while (!completed.isEmpty() && now - completed.getFirst().completionNanos >= RETENTION_NANOS) {
            entries.remove(completed.removeFirst().id);
            expired++;
        }
    }

    int capacity() {
        return capacity;
    }

    synchronized int size() {
        expire();
        return entries.size();
    }

    synchronized int peak() {
        return peak;
    }

    synchronized long expired() {
        return expired;
    }

    synchronized long duplicates() {
        return duplicates;
    }

    synchronized long full() {
        return full;
    }

    private static final class Entry {
        final UUID id;
        long completionNanos;

        Entry(UUID id) {
            this.id = id;
        }
    }
}
