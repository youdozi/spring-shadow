package roundtrip;

import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;

import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteSource;
import local.shadow.boot.RemoteTargetOperation;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/** The smallest REMOTE pair: both sides add one, so every delay belongs to the round trip. */
@SpringBootApplication
public class RoundTrip {
    private static final RemoteContract CONTRACT = new RemoteContract("add", 1, Set.of("n"), Set.of());
    private final Queue<Report> reports = new ConcurrentLinkedQueue<>();

    public static void main(String[] args) {
        SpringApplication.run(RoundTrip.class, args);
    }

    @Bean
    ReportCollector collector() {
        return reports::add;
    }

    @Bean
    @ConditionalOnProperty(name = "shadow.role", havingValue = "TARGET")
    RemoteTargetOperation<Long, Long> target() {
        return new RemoteTargetOperation<>(CONTRACT, fields -> fields.get("n"), (n, trace) -> n + 1);
    }

    @Bean
    @ConditionalOnProperty(name = "shadow.role", havingValue = "SOURCE")
    CommandLineRunner source(RemoteSource remote) {
        var add = remote.<Long, Long, RuntimeException>register(CONTRACT, n -> Map.of("n", n), (n, trace) -> n + 1);
        return arguments -> {
            send(add, 20, 100, false);
            for (int rate : new int[] {10, 25, 50, 100}) {
                send(add, rate, rate * 12, true);
            }
        };
    }

    private void send(RemoteSource.Calculation<Long, Long, RuntimeException> add, int rate, int total, boolean print) {
        reports.clear();
        long start = System.nanoTime();
        int wrong = 0;
        for (int i = 0; i < total; i++) {
            long due = start + i * 1_000_000_000L / rate;
            for (long left; (left = due - System.nanoTime()) > 0; ) {
                LockSupport.parkNanos(left);
            }
            if (add.compare((long) i) != i + 1) {
                wrong++;
            }
        }
        LockSupport.parkNanos(1_000_000_000L);
        if (!print) {
            return;
        }
        var status = new TreeMap<String, Integer>();
        reports.forEach(report -> status.merge(report.status().name(), 1, Integer::sum));
        long[] http = reports.stream().filter(r -> r.httpNanos() != null).mapToLong(Report::httpNanos).sorted().toArray();
        long[] queue = reports.stream().filter(r -> r.queueNanos() != null).mapToLong(Report::queueNanos).sorted().toArray();
        System.out.println("RESULT rate=" + rate + " sent=" + total + " wrong_originals=" + wrong + " status=" + status
                + " http_ms=" + ranks(http) + " queue_ms=" + ranks(queue));
    }

    private static String ranks(long[] sorted) {
        return sorted.length == 0 ? "-" : String.format("p50:%.1f/p95:%.1f/max:%.1f", sorted[sorted.length / 2] / 1e6,
                sorted[sorted.length * 95 / 100] / 1e6, sorted[sorted.length - 1] / 1e6);
    }
}
