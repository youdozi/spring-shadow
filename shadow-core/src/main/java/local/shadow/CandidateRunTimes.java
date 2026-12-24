package local.shadow;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Recent run times of candidates by operation, used to skip a candidate that waited too long. Skipping only helps when
 * it saves another candidate, so the less likely this one is to finish, the less it takes to give up its worker:
 * nothing when no recent run was fast enough, a waiting candidate that can still finish when fewer than a quarter
 * were, and one that would otherwise miss its deadline when fewer than three quarters were. Callers must synchronize.
 */
final class CandidateRunTimes {
    static final int MAX_OPERATIONS = 256;
    private static final int SAMPLES = 31;

    /** A candidate that has not started. */
    record Waiting(String operation, long waited) {
    }

    /** A candidate that has a worker, with the time since its start and until its deadline. */
    record Running(String operation, long ran, long left) {
    }

    /** What else the workers have to do. The count includes the deciding worker but none that is stuck. */
    record Load(int workers, List<Running> running, List<Waiting> waiting) {
    }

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

        /** How many recent runs would have finished in the given time. */
        int finishing(long left) {
            int finishing = 0;
            for (int index = 0; index < Math.min(count, SAMPLES); index++) {
                if (samples[index] <= left) {
                    finishing++;
                }
            }
            return finishing;
        }

        /** Whether too few of the runs that normally finish would still do so after this wait. */
        boolean unlikely(long waited, long timeout, int quarters) {
            int normally = finishing(timeout);
            return count > 0 && (normally == 0 || 4 * finishing(timeout - waited) < quarters * normally);
        }
    }

    private final Map<String, Recent> operations = new HashMap<>();

    /**
     * Called when a worker takes the candidate. Operations without a run time always run. An operation also runs when
     * none started within one timeout, so an outdated estimate corrects itself.
     */
    boolean skip(String operation, long now, long waited, long timeout, Supplier<Load> others) {
        Recent recent = operations.get(operation);
        if (recent == null) {
            if (operations.size() >= MAX_OPERATIONS) {
                return false;
            }
            recent = new Recent();
            operations.put(operation, recent);
        }
        boolean outdated = now - recent.lastStart >= timeout;
        if (!outdated && recent.unlikely(waited, timeout, 3)) {
            if (recent.finishing(timeout) > 0 && recent.finishing(timeout - waited) == 0) {
                return true;
            }
            Load load = others.get();
            if (recent.unlikely(waited, timeout, 1) && othersNeedThisWorker(load, timeout)
                    || costsAnother(Math.min(recent.median, timeout - waited), load, timeout)) {
                return true;
            }
        }
        recent.probing = outdated && recent.unlikely(waited, timeout, 1);
        recent.lastStart = now;
        return false;
    }

    /** Whether the waiting candidates that can still finish could use every free worker. */
    private boolean othersNeedThisWorker(Load load, long timeout) {
        int free = load.workers - load.running.size();
        for (Waiting other : load.waiting) {
            Recent recent = operations.get(other.operation);
            if ((recent == null || !recent.unlikely(other.waited, timeout, 2)) && --free == 0) {
                return true;
            }
        }
        return false;
    }

    /** Whether a waiting candidate would miss its deadline because this worker is busy for the given time. */
    private boolean costsAnother(long busy, Load load, long timeout) {
        long[] workers = new long[load.workers];
        for (int index = 0; index < load.running.size(); index++) {
            Running running = load.running.get(index);
            workers[index] = Math.max(0, Math.min(usual(running.operation) - running.ran, running.left));
        }
        int withThisWorker = finishing(workers.clone(), load.waiting, timeout);
        workers[load.workers - 1] = busy;
        return finishing(workers, load.waiting, timeout) < withThisWorker;
    }

    /** How many finish when each takes its usual time and the first free worker, given when the workers are free. */
    private int finishing(long[] workers, List<Waiting> waiting, long timeout) {
        int finishing = 0;
        for (Waiting next : waiting) {
            int first = 0;
            for (int index = 1; index < workers.length; index++) {
                if (workers[index] < workers[first]) {
                    first = index;
                }
            }
            long end = workers[first] + usual(next.operation);
            if (end <= timeout - next.waited) {
                workers[first] = end;
                finishing++;
            }
        }
        return finishing;
    }

    private long usual(String operation) {
        Recent recent = operations.get(operation);
        return recent == null ? 0 : recent.median;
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
