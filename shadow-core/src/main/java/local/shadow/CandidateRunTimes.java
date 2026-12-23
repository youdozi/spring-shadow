package local.shadow;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Recent run times of candidates by operation, used to skip a queued candidate that would probably expire while
 * running. The median keeps a few slow runs from skipping candidates that usually finish. An operation always gets a
 * run when none started within one timeout, so an outdated estimate corrects itself. Callers must synchronize.
 */
final class CandidateRunTimes {
    static final int MAX_OPERATIONS = 256;
    private static final int SAMPLES = 31;

    private static final class Recent {
        private final long[] samples = new long[SAMPLES];
        private int count;
        private long median;
        private long lastStart;
        private boolean probing;

        void add(long nanos) {
            samples[count % SAMPLES] = nanos;
            // Stay in the full range so the counter cannot overflow.
            count = count + 1 == 2 * SAMPLES ? SAMPLES : count + 1;
            long[] sorted = Arrays.copyOf(samples, Math.min(count, SAMPLES));
            Arrays.sort(sorted);
            median = sorted[sorted.length / 2];
        }
    }

    private final Map<String, Recent> operations = new HashMap<>();

    /** Called when a worker takes the candidate. Operations without a run time always run. */
    boolean canFinish(String operation, long now, long remaining, long timeout) {
        Recent recent = operations.get(operation);
        if (recent == null) {
            if (operations.size() >= MAX_OPERATIONS) {
                return true;
            }
            recent = new Recent();
            operations.put(operation, recent);
        }
        // Waiting candidates bunch up right at the limit, so leave an eighth for normal variation.
        boolean late = recent.count > 0 && recent.median + recent.median / 8 > remaining;
        if (late && now - recent.lastStart < timeout) {
            return false;
        }
        recent.probing = late;
        recent.lastStart = now;
        return true;
    }

    /** The time of an expired candidate is only a lower bound, because it was interrupted. */
    void record(String operation, long nanos, boolean completed) {
        Recent recent = operations.get(operation);
        if (recent == null || !completed && nanos <= recent.median) {
            return;
        }
        if (completed && recent.probing) {
            recent.count = 0;
            recent.probing = false;
        }
        recent.add(nanos);
    }
}
