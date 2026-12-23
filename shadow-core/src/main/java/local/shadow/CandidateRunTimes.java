package local.shadow;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Recent run times of candidates by operation, used to skip a candidate that waited so long that it would probably
 * expire while running. Skipping is only worth it for the sake of another candidate, so one that did not wait, or
 * that no other candidate waits behind, runs whenever it still has a chance. Callers must synchronize.
 */
final class CandidateRunTimes {
    static final int MAX_OPERATIONS = 256;
    private static final int SAMPLES = 31;

    private static final class Recent {
        private final long[] samples = new long[SAMPLES];
        private int count;
        private long median;
        private long fastest;
        private long lastStart;
        private boolean probing;

        void add(long nanos) {
            samples[count % SAMPLES] = nanos;
            // Stay in the full range so the counter cannot overflow.
            count = count + 1 == 2 * SAMPLES ? SAMPLES : count + 1;
            long[] sorted = Arrays.copyOf(samples, Math.min(count, SAMPLES));
            Arrays.sort(sorted);
            median = sorted[sorted.length / 2];
            fastest = sorted[0];
        }

        /** How many recent runs would have finished in time after this wait. */
        int finishing(long waited, long timeout) {
            int finishing = 0;
            for (int index = 0; index < Math.min(count, SAMPLES); index++) {
                // Waiting candidates bunch up right at the limit, so leave an eighth for normal variation.
                long needed = samples[index] + Math.min(samples[index] / 8, waited);
                if (needed <= timeout - waited) {
                    finishing++;
                }
            }
            return finishing;
        }
    }

    private final Map<String, Recent> operations = new HashMap<>();

    /**
     * Called when a worker takes the candidate. Operations without a run time always run. An operation also runs when
     * none started within one timeout, so an outdated estimate corrects itself.
     */
    boolean skip(String operation, long now, long waited, long timeout, BooleanSupplier othersNeedTheWorker) {
        Recent recent = operations.get(operation);
        if (recent == null) {
            if (operations.size() >= MAX_OPERATIONS) {
                return false;
            }
            recent = new Recent();
            operations.put(operation, recent);
        }
        boolean late = false;
        if (recent.count > 0) {
            int fresh = recent.finishing(0, timeout);
            int left = recent.finishing(waited, timeout);
            // For an operation that normally finishes, this asks whether the median run still fits.
            late = fresh == 0 || 2 * left < fresh;
            boolean hopeless = fresh > 0 && recent.fastest > timeout - waited;
            if (late && now - recent.lastStart < timeout && (hopeless || othersNeedTheWorker.getAsBoolean())) {
                return true;
            }
        }
        recent.probing = late && now - recent.lastStart >= timeout;
        recent.lastStart = now;
        return false;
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
