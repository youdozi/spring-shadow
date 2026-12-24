import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import local.shadow.AdaptiveSampling;
import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.Report;
import local.shadow.Shadow;
import local.shadow.ShadowSettings;
import local.shadow.ValueComparator;

/** ShadowSkips SECONDS RUN SAMPLERS CONDITIONS_FILE. All conditions in the file run side by side.
 *  A condition is DEADLINE/WORKERS/STREAM/STREAM..., a stream is NAME=TIMES@PERIODxBURST or ...+OFFSET, and TIMES is
 *  "115", "300*60,10*40" (percentages) or "50~150" (uniform). Candidates only sleep. Queue 32. */
class ShadowSkips {
    record Stream(String name, String times, double period, int burst, double offset) {
        static Stream parse(String text) {
            String name = text.substring(0, text.indexOf('='));
            String[] part = text.substring(text.indexOf('=') + 1).split("[@x+]");
            return new Stream(name, part[0], Double.parseDouble(part[1]), Integer.parseInt(part[2]),
                    part.length > 3 ? Double.parseDouble(part[3]) : 0);
        }

        double draw(Random random) {
            if (times.contains("~")) {
                String[] range = times.split("~");
                double low = Double.parseDouble(range[0]);
                return low + random.nextDouble() * (Double.parseDouble(range[1]) - low);
            }
            double roll = random.nextDouble() * 100;
            String last = null;
            for (String choice : times.split(",")) {
                String[] pair = choice.split("\\*");
                last = pair[0];
                if (pair.length == 1 || (roll -= Double.parseDouble(pair[1])) < 0) {
                    break;
                }
            }
            return Double.parseDouble(last);
        }
    }

    record Call(double at, int stream, long nanos) {
    }

    private static String run(String text, String sampler, int seconds, int run) throws Exception {
        String[] part = text.split("/");
        int deadline = Integer.parseInt(part[0]);
        int workers = Integer.parseInt(part[1]);
        List<Stream> streams = new ArrayList<>();
        for (int index = 2; index < part.length; index++) {
            streams.add(Stream.parse(part[index]));
        }
        var random = new Random(text.hashCode() * 31L + run);
        List<Call> calls = new ArrayList<>();
        int[] offered = new int[streams.size()];
        for (int index = 0; index < streams.size(); index++) {
            Stream stream = streams.get(index);
            for (double at = stream.offset; at < seconds * 1000; at += stream.period) {
                for (int item = 0; item < stream.burst; item++) {
                    calls.add(new Call(at, index, (long) (stream.draw(random) * 1e6)));
                    offered[index]++;
                }
            }
        }
        calls.sort(Comparator.comparingDouble(Call::at));
        var valid = new LongAdder[streams.size()];
        var unstarted = new LongAdder[streams.size()];
        var expired = new LongAdder[streams.size()];
        for (int index = 0; index < valid.length; index++) {
            valid[index] = new LongAdder();
            unstarted[index] = new LongAdder();
            expired[index] = new LongAdder();
        }
        Map<String, Integer> names = new java.util.HashMap<>();
        streams.forEach(stream -> names.put(stream.name, names.size()));
        local.shadow.ReportCollector collector = report -> {
            int index = names.get(report.operation());
            if (report.status() == Report.Status.COMPARED) {
                valid[index].increment();
            } else if (report.status() == Report.Status.TIMED_OUT) {
                (report.candidateStarted() ? expired : unstarted)[index].increment();
            }
        };
        var settings = new ShadowSettings(true, 1, Duration.ofMillis(deadline), workers, 32, 4,
                new Policy(Mode.VALUE, Duration.ZERO, 0), Map.of());
        long lateOffers = 0;
        long wrong = 0;
        long worst = 0;
        try (var shadow = sampler.equals("fixed") ? new Shadow(settings, ValueComparator.DEEP_EQUALS, collector)
                : new Shadow(settings, ValueComparator.DEEP_EQUALS, collector, true, null,
                        new AdaptiveSampling(true, 1), null, Set.of(), null, false, Map.of(),
                        new AdaptiveSampling.Feedback(0.01, 1.0, 0.01))) {
            // Keep conditions that share a period from waking up together.
            long start = System.nanoTime() + 50_000_000L + new Random().nextInt(700_000_000);
            for (int index = 0; index < calls.size(); index++) {
                Call call = calls.get(index);
                long due = start + (long) (call.at * 1e6);
                for (long rest; (rest = due - System.nanoTime()) > 0; ) {
                    LockSupport.parkNanos(rest);
                }
                long before = System.nanoTime();
                if (before - due > 5_000_000L) {
                    lateOffers++;
                }
                int input = index;
                int result = shadow.compare(streams.get(call.stream).name, input, (value, trace) -> value * 3,
                        (value, trace) -> {
                            Thread.sleep(call.nanos / 1_000_000, (int) (call.nanos % 1_000_000));
                            return value * 3;
                        });
                worst = Math.max(worst, System.nanoTime() - before);
                if (result != input * 3) {
                    wrong++;
                }
            }
            long limit = System.nanoTime() + 5_000_000_000L;
            while (shadow.outstandingReportCount() != 0 && System.nanoTime() < limit) {
                Thread.sleep(2);
            }
        }
        long all = 0;
        var line = new StringBuilder("{\"build\":\"" + System.getProperty("build") + "\",\"condition\":\"" + text
                + "\",\"sampler\":\"" + sampler + "\",\"run\":" + run + ",\"operations\":{");
        for (int index = 0; index < streams.size(); index++) {
            all += valid[index].sum();
            line.append("%s\"%s\":{\"calls\":%d,\"valid\":%d,\"expired\":%d,\"unstarted\":%d}".formatted(
                    index == 0 ? "" : ",", streams.get(index).name, offered[index], valid[index].sum(),
                    expired[index].sum(), unstarted[index].sum()));
        }
        return line.append(("},\"calls\":%d,\"valid\":%d,\"late_offers\":%d,"
                + "\"wrong_originals\":%d,\"original_max_us\":%d}")
                .formatted(calls.size(), all, lateOffers, wrong, worst / 1000)).toString();
    }

    public static void main(String[] args) throws Exception {
        int seconds = Integer.parseInt(args[0]);
        int run = Integer.parseInt(args[1]);
        var pool = Executors.newCachedThreadPool();
        var results = new ArrayList<java.util.concurrent.Future<String>>();
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of(args[3]))) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            for (String sampler : args[2].split(",")) {
                results.add(pool.submit(() -> run(line.split(" ")[0], sampler, seconds, run)));
            }
        }
        for (var result : results) {
            System.out.println(result.get());
        }
        pool.shutdown();
    }
}
