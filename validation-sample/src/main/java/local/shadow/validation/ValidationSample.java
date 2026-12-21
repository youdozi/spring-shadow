package local.shadow.validation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import local.shadow.HtmlValidationReport.Decision;
import local.shadow.Report;
import local.shadow.Report.Check;
import local.shadow.Report.Status;
import local.shadow.Report.Timing;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.Trace;
import local.shadow.boot.HtmlReportObserver;
import local.shadow.boot.RemoteContract;
import local.shadow.boot.RemoteSource;
import local.shadow.boot.RemoteTargetOperation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
public class ValidationSample {
    private static final RemoteContract CONTRACT = new RemoteContract("validation-order", 1,
            Set.of("price", "scenario"), Set.of("discount", "shipping"));

    public static void main(String[] args) {
        SpringApplication.run(ValidationSample.class, args);
    }

    @Bean
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "SOURCE")
    RemoteSource.Calculation<Order, Long, RuntimeException> source(RemoteSource source) {
        return source.register(CONTRACT, order -> Map.of("price", order.price, "scenario", (long) order.scenario.ordinal()),
                Order::sampling, ValidationSample::baseline);
    }

    @Bean
    @ConditionalOnProperty(prefix = "shadow", name = "role", havingValue = "TARGET")
    RemoteTargetOperation<Order, Long> target() {
        return new RemoteTargetOperation<>(CONTRACT,
                values -> new Order(values.get("price"), Scenario.values()[Math.toIntExact(values.get("scenario"))], null),
                ValidationSample::candidate);
    }

    @Bean
    ArrayBlockingQueue<Report> sampleReports() {
        return new ArrayBlockingQueue<>(1);
    }

    @Bean
    ReportCollector sampleCollector(ArrayBlockingQueue<Report> sampleReports) {
        return sampleReports::add;
    }

    @Bean(destroyMethod = "shutdown")
    ExecutorService sampleExecutor() {
        return Executors.newSingleThreadExecutor();
    }

    private static long baseline(Order order, Trace trace) {
        long discount = order.scenario == Scenario.REQUIRED_MISSING ? work(45, 800)
                : trace.step("discount", "synthetic-repeat", () -> work(45, 800));
        long shipping = order.scenario == Scenario.OPTIONAL_OMITTED ? 300
                : trace.step("shipping", "synthetic-repeat", () -> work(2, 300));
        return order.price - discount + shipping;
    }

    private static long candidate(Order order, Trace trace) {
        if (order.scenario == Scenario.FAILURE) {
            throw new IllegalStateException("Synthetic target failure");
        }
        long discount = order.scenario == Scenario.REQUIRED_MISSING ? work(3, 800)
                : trace.step("discount", "synthetic-repeat",
                () -> work(3, order.scenario == Scenario.MISMATCH ? 801 : 800));
        long shipping = (order.scenario == Scenario.EXCLUDED || order.scenario == Scenario.OPTIONAL_OMITTED) ? 300 : trace.step("shipping", "synthetic-repeat",
                () -> work(order.scenario == Scenario.SLOW ? 24 : 2, 300));
        return order.price - discount + shipping;
    }

    private static long work(long millis, long result) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Sample interrupted", interrupted);
        }
        return result;
    }

    private enum Scenario { NORMAL, SLOW, MISMATCH, EXCLUDED, FAILURE, SKIP, OPTIONAL_OMITTED, REQUIRED_MISSING }

    private record Order(long price, Scenario scenario, Consumer<Shadow.SamplingObservation> observer) {
        Shadow.Sampling sampling() {
            return new Shadow.Sampling(scenario == Scenario.SKIP ? 0.0 : 1.0, observer);
        }
    }

    @RestController
    @ConditionalOnProperty(prefix = "shadow.html-report", name = "enabled", havingValue = "true")
    static class Workload {
        private final Shadow shadow;
        private final HtmlReportObserver report;
        private final ArrayBlockingQueue<Report> reports;
        private final ExecutorService executor;
        private final RemoteSource.Calculation<Order, Long, RuntimeException> calculation;
        private final Path output;
        private final boolean allowAdaptiveSkips;
        private final long snapshotPauseMillis;
        private final Map<String, List<Timing>> timings = new TreeMap<>();
        private volatile Map<String, Map<String, List<Long>>> observedTimings = Map.of();
        private volatile Map<String, Long> expectedRegressions = Map.of();
        private volatile State state = new State(0, "IDLE");

        Workload(Shadow shadow, HtmlReportObserver report, ArrayBlockingQueue<Report> reports, ExecutorService executor,
                 ObjectProvider<RemoteSource.Calculation<Order, Long, RuntimeException>> remote,
                 @Value("${sample.output}") String output,
                 @Value("${sample.adaptive:false}") boolean allowAdaptiveSkips,
                 @Value("${sample.snapshot-pause-millis:0}") long snapshotPauseMillis) {
            this.shadow = shadow;
            this.report = report;
            this.reports = reports;
            this.executor = executor;
            this.output = Path.of(output);
            this.allowAdaptiveSkips = allowAdaptiveSkips;
            this.snapshotPauseMillis = snapshotPauseMillis;
            calculation = remote.getIfAvailable(() -> order -> shadow.compare(CONTRACT.operation(), order, order.sampling(),
                    (input, trace) -> baseline(input, trace), (input, trace) -> candidate(input, trace)));
        }

        @PostMapping("/sample/run")
        synchronized State trigger() {
            if ("RUNNING".equals(state.status)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            int batch = state.batch + 1;
            state = new State(batch, "RUNNING");
            executor.execute(() -> {
                try {
                    run(batch);
                    state = new State(batch, "DONE");
                } catch (Exception | AssertionError failure) {
                    state = new State(batch, "FAILED");
                    failure.printStackTrace();
                }
            });
            return new State(batch, "RUNNING");
        }

        @GetMapping("/sample/state")
        State state() {
            return state;
        }

        @GetMapping(value = "/sample/snapshot", produces = "text/plain;version=0.0.4;charset=utf-8")
        String snapshot() {
            return report.prometheusSnapshot();
        }

        @GetMapping("/sample/observed-timings")
        Map<String, Map<String, List<Long>>> observedTimings() {
            return observedTimings;
        }

        @GetMapping("/sample/expected-regressions")
        Map<String, Long> expectedRegressions() {
            return expectedRegressions;
        }

        private void run(int batch) throws IOException, InterruptedException {
            Files.createDirectories(output);
            if (batch == 1) {
                write("empty", Decision.INSUFFICIENT);
            }
            orders(Scenario.NORMAL, 6);
            orders(Scenario.OPTIONAL_OMITTED, 2);
            if (batch == 1) {
                write("pass", Decision.PASS);
            }
            orders(Scenario.EXCLUDED, 2);
            if (batch == 1) {
                write("one-sided", Decision.HOLD);
            }
            orders(Scenario.REQUIRED_MISSING, 2);
            if (batch == 1) {
                write("required-missing", Decision.HOLD);
            }
            orders(Scenario.SLOW, 4);
            orders(Scenario.MISMATCH, 3);
            orders(Scenario.FAILURE, 1);
            orders(Scenario.SKIP, 1);
            awaitIdle();
            write("hold", Decision.HOLD);
        }

        private void orders(Scenario scenario, int count) throws InterruptedException {
            for (int index = 0; index < count; index++) {
                long price = 10_000L + index;
                var admission = new AtomicReference<Shadow.SamplingObservation>();
                long result = calculation.compare(new Order(price, scenario, admission::set));
                if (result != price - 500) {
                    throw new AssertionError("AS-IS calculation changed");
                }
                if (scenario != Scenario.SKIP && (!allowAdaptiveSkips || admission.get().selected())) {
                    Report observed = reports.poll(10, TimeUnit.SECONDS);
                    Status expected = switch (scenario) {
                        case FAILURE -> Status.CANDIDATE_FAILED;
                        case REQUIRED_MISSING -> Status.REQUIRED_STEPS_MISSING;
                        default -> Status.COMPARED;
                    };
                    if (observed == null || observed.status() != expected) {
                        throw new AssertionError("Unexpected outcome for " + scenario + " ("
                                + (observed == null ? "missing" : observed.status()) + ")");
                    }
                    rememberTiming("final", observed.finalCheck());
                    observed.steps().forEach(check -> rememberTiming("step." + check.key().stepId(), check));
                }
            }
        }

        private void rememberTiming(String scope, Check check) {
            if (check != null && check.timing() != null) {
                timings.computeIfAbsent(scope, key -> new ArrayList<>()).add(check.timing());
            }
        }

        private void awaitIdle() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (shadow.outstandingReportCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            if (shadow.outstandingReportCount() > 0) {
                throw new AssertionError("Report collection did not settle");
            }
        }

        private void write(String name, Decision expected) throws IOException, InterruptedException {
            awaitIdle();
            Decision decision = report.write(output.resolve(name + ".html"), shadow);
            if (!allowAdaptiveSkips && decision != expected) {
                throw new AssertionError(name + " expected " + expected + " but got " + decision);
            }
            if (report.writeJson(output.resolve(name + ".json"), shadow) != decision) {
                throw new AssertionError("HTML and JSON decisions differ for " + name);
            }
            Map<String, Map<String, List<Long>>> independentlyMeasured = new TreeMap<>();
            Map<String, Long> independentlyCounted = new TreeMap<>();
            timings.forEach((scope, pairs) -> {
                independentlyMeasured.put(scope, Map.of(
                        "as-is", pairs.stream().map(Timing::baselineNanos).toList(),
                        "to-be", pairs.stream().map(Timing::candidateNanos).toList()));
                independentlyCounted.put(scope, pairs.stream()
                        .filter(pair -> pair.candidateNanos() - pair.baselineNanos() > 12_000_000).count());
            });
            observedTimings = independentlyMeasured;
            expectedRegressions = independentlyCounted;
            if (snapshotPauseMillis > 0) {
                Thread.sleep(snapshotPauseMillis);
            }
        }
    }

    record State(int batch, String status) {
    }
}
