package local.shadow;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Plays arrival patterns through the skipping rule in simulated time and compares it with running every candidate. */
class CandidateScheduleTest {
    private static final long MS = 1_000_000L;

    /** Candidates of one operation: a share of them takes the slow time, the rest the fast one. */
    private record Stream(double slow, double fast, double slowShare, double period, int burst, double offset) {
        /** 115@500x4 is 115 ms, every 500 ms, four at once. 300*60,10@200x1 is 300 ms for 60% and 10 ms otherwise. */
        static Stream parse(String text) {
            String[] part = text.split("[@x]");
            String[] times = part[0].split("[*,]");
            double slow = Double.parseDouble(times[0]);
            return new Stream(slow, times.length == 1 ? slow : Double.parseDouble(times[2]),
                    times.length == 1 ? 1 : Double.parseDouble(times[1]) / 100, Double.parseDouble(part[1]),
                    Integer.parseInt(part[2]), 0);
        }
    }

    private record Arrival(String operation, long at, long takes) {
    }

    private record Started(Arrival arrival, long at, long until, boolean finishes) {
    }

    /** Conditions that lost comparisons in 0.10.0 or 0.10.1, all within what the workers can do. */
    @ParameterizedTest
    @CsvSource(delimiter = '/', value = {
            "250/2/115@500x4", "250/2/115@1000x4", "250/4/115@500x8", "250/2/116@700x3",
            "250/2/116@700x3 400@700x1", "250/2/116@700x3 10@700x1",
            "250/2/120@500x4", "250/4/120@500x8", "250/2/120@700x3 400@700x1", "250/2/120@700x3 10@700x1",
            "250/2/225@200x1", "250/2/230@200x1", "250/2/230@1000x2", "250/2/240@333x1", "250/2/300*60,10@200x1",
            // The last candidate of these bursts cannot finish, but the others can.
            "100/4/47@139x9", "250/4/120@309x10"})
    void runsAsManyAsWithoutSkipping(int timeout, int workers, String streams) {
        var parsed = Arrays.stream(streams.split(" ")).map(Stream::parse).toList();
        double[] all = play(timeout, workers, parsed, false, 1);
        double[] kept = play(timeout, workers, parsed, true, 1);
        for (int operation = 0; operation < all.length; operation++) {
            assertTrue(kept[operation] >= all[operation] - .01, all[operation] + " fell to " + kept[operation]);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '/', value = {
            "250/2/230@100x1/.60", "250/2/100@45x1/.88", "100/2/25@8.333x1/.64", "100/2/40@8.333x1/.40",
            // Every second candidate is slow, and only a few still fit after waiting.
            "100/2/40*50,20@10x1/.50"})
    void keepsFinishingCandidatesUnderOverload(int timeout, int workers, String stream, double least) {
        var parsed = List.of(Stream.parse(stream));
        double finished = play(timeout, workers, parsed, true, 1)[0];
        assertTrue(finished >= least, "Finished " + finished);
        assertTrue(play(timeout, workers, parsed, false, 1)[0] < least / 2);
    }

    /** No operation may lose more than a point in any load that needs no skipping. */
    @Test
    void randomLoadsThatFitLoseNothing() {
        int fitting = 0;
        for (int seed = 0; seed < 600; seed++) {
            var random = new Random(seed);
            int timeout = new int[] {50, 100, 250, 1000}[random.nextInt(4)];
            int workers = new int[] {1, 2, 3, 4, 8}[random.nextInt(5)];
            List<Stream> streams = new ArrayList<>();
            for (int operation = random.nextInt(3); operation >= 0; operation--) {
                boolean expires = random.nextInt(5) == 0;
                double slow = timeout * (expires ? 1 + random.nextDouble() : .04 + .94 * random.nextDouble());
                double period = timeout * (.2 + 3 * random.nextDouble());
                streams.add(new Stream(slow, slow * random.nextDouble(),
                        random.nextInt(3) == 0 ? random.nextDouble() : 1, period,
                        1 + random.nextInt(expires ? 2 : 10), period * random.nextInt(2) * random.nextDouble()));
            }
            double[] all = play(timeout, workers, streams, false, seed);
            boolean fits = true;
            for (int operation = 0; operation < all.length; operation++) {
                fits &= streams.get(operation).slow > timeout || all[operation] >= .995;
            }
            if (!fits) {
                continue;
            }
            fitting++;
            double[] kept = play(timeout, workers, streams, true, seed);
            for (int operation = 0; operation < all.length; operation++) {
                assertTrue(streams.get(operation).slow > timeout || kept[operation] >= all[operation] - .01,
                        "Seed " + seed + ", " + timeout + " ms, " + workers + " workers, " + streams + ": "
                                + all[operation] + " fell to " + kept[operation]);
            }
        }
        assertTrue(fitting >= 100, "Only " + fitting + " loads fit");
    }

    /** The share of each operation's candidates that finish in time over 200 deadlines. */
    private static double[] play(int timeoutMillis, int workers, List<Stream> streams, boolean skipping, long seed) {
        var random = new Random(seed);
        long timeout = timeoutMillis * MS;
        List<Arrival> arrivals = new ArrayList<>();
        double[] offered = new double[streams.size()];
        double[] finished = new double[streams.size()];
        for (int operation = 0; operation < streams.size(); operation++) {
            Stream stream = streams.get(operation);
            for (double at = stream.offset; at < 200 * timeoutMillis; at += stream.period) {
                for (int item = 0; item < stream.burst; item++) {
                    double takes = random.nextDouble() < stream.slowShare ? stream.slow : stream.fast;
                    arrivals.add(new Arrival("" + operation, (long) (at * MS), (long) (takes * MS)));
                    offered[operation]++;
                }
            }
        }
        arrivals.sort(Comparator.comparingLong(Arrival::at));
        // Sleeping and waking up take a little longer than asked, and now and then a lot longer.
        var delays = new Random(seed + 1);
        var times = new CandidateRunTimes();
        var waiting = new ArrayDeque<Arrival>();
        var running = new PriorityQueue<Started>(Comparator.comparingLong(Started::until));
        int next = 0;
        while (next < arrivals.size() || !running.isEmpty()) {
            long now;
            if (running.isEmpty() || next < arrivals.size() && arrivals.get(next).at <= running.peek().until) {
                now = arrivals.get(next).at;
                if (waiting.size() < 32) {
                    waiting.add(arrivals.get(next));
                }
                next++;
            } else {
                Started done = running.remove();
                now = done.until;
                times.record(done.arrival.operation, now - done.at, done.finishes);
                if (done.finishes) {
                    finished[Integer.parseInt(done.arrival.operation)]++;
                }
            }
            waiting.removeIf(arrival -> now - arrival.at >= timeout);
            while (running.size() < workers && !waiting.isEmpty()) {
                Arrival first = waiting.remove();
                var load = new CandidateRunTimes.Load(workers,
                        running.stream().map(item -> new CandidateRunTimes.Running(item.arrival.operation,
                                now - item.at, timeout - (now - item.arrival.at))).toList(),
                        waiting.stream().map(item -> new CandidateRunTimes.Waiting(item.operation, now - item.at))
                                .toList());
                if (skipping && times.skip(first.operation, now, now - first.at, timeout, () -> load)) {
                    continue;
                }
                long delay = (long) ((.05 + .1 * delays.nextDouble() + (delays.nextInt(200) == 0 ? 2 : 0)) * MS);
                long until = now + first.takes + delay;
                boolean finishes = until < first.at + timeout;
                running.add(new Started(first, now, finishes ? until : first.at + timeout + MS / 10, finishes));
            }
        }
        for (int operation = 0; operation < finished.length; operation++) {
            finished[operation] /= offered[operation];
        }
        return finished;
    }
}
