package local.shadow.boot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowStep;
import local.shadow.TestExecutor;
import local.shadow.Trace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(45)
class ShadowTraceVerificationTest {
    private static final int PER_RATE = 80;
    private static final int UNRECORDED = 20;
    private static final double[] RATES = {0, 0.1, 0.5, 1};
    private static final RemoteContract CONTRACT = new RemoteContract("trace-orders", 1, Set.of("amount"),
            Set.of("price", "shipping"));
    private static final String ZERO_PARENT = "0000000000000000";
    private static final String BAGGAGE_KEY = "synthetic-private";

    @TempDir
    Path temporary;

    @Test
    void localExportsAndVerifiesConcurrentTraceTrees() throws Exception {
        var candidate = new Calculations();
        Run run = exercise(false, 0, candidate);
        verify(run, candidate.captures, List.of());
    }

    @Test
    void asyncRemoteExportsAndVerifiesAcrossSeparateJvmAndLoopbackHttp() throws Exception {
        String token = UUID.randomUUID().toString().replace("-", "");
        Path ready = temporary.resolve("ready");
        Path targetOutput = temporary.resolve("target.tsv");
        Path captures = temporary.resolve("captures.tsv");
        var target = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                Target.class.getName(), ready.toString(), targetOutput.toString(), captures.toString())
                .redirectErrorStream(true).redirectOutput(temporary.resolve("target.log").toFile());
        target.environment().put("SHADOW_TRACE_TEST_TOKEN", token);
        Process process = target.start();
        Run run;
        try {
            for (int i = 0; i < 400 && !Files.isRegularFile(ready) && process.isAlive(); i++) {
                Thread.sleep(25);
            }
            assertTrue(Files.isRegularFile(ready), "TARGET did not become ready");
            run = exercise(true, Integer.parseInt(Files.readString(ready).strip()), new Calculations(), token);
        } finally {
            try {
                process.getOutputStream().close();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "TARGET did not stop");
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly().waitFor();
                }
            }
        }
        assertEquals(0, process.exitValue(), "TARGET JVM failed");
        Map<Integer, Capture> targetCaptures = new HashMap<>();
        for (String row : Files.readAllLines(captures)) {
            var cells = row.split("\t");
            targetCaptures.put(Integer.parseInt(cells[0]), new Capture(cells[1], cells[2], Boolean.parseBoolean(cells[3]),
                    Long.parseLong(cells[4])));
        }
        verify(run, targetCaptures, Files.readAllLines(targetOutput).stream().map(Finished::parse).toList());
    }

    @Test
    void telemetryDisabledMissingSdkOrBrokenTracerKeepsComparisonAndException() {
        var failures = new AtomicInteger();
        OpenTelemetry broken = new OpenTelemetry() {
            @Override
            public io.opentelemetry.api.trace.TracerProvider getTracerProvider() {
                failures.incrementAndGet();
                throw new AssertionError("synthetic tracer failure");
            }

            @Override
            public io.opentelemetry.context.propagation.ContextPropagators getPropagators() {
                throw new AssertionError("Shadow uses its own traceparent carrier");
            }
        };
        var reports = new LinkedBlockingQueue<Report>();
        checkCalculation(runner().withPropertyValues("shadow.tracing.enabled=false").withBean(OpenTelemetry.class, () -> broken),
                reports);
        assertEquals(0, failures.get());
        checkCalculation(runner(), reports);
        checkCalculation(runner().withBean(OpenTelemetry.class, () -> broken), reports);
        assertTrue(failures.get() > 0);
    }

    private static void checkCalculation(ApplicationContextRunner runner, LinkedBlockingQueue<Report> reports) {
        runner.withBean(ReportCollector.class, () -> reports::add).run(context -> {
            Shadow shadow = context.getBean(Shadow.class);
            var count = new AtomicInteger();
            var original = new IllegalStateException("synthetic application failure");
            assertSame(original, assertThrows(IllegalStateException.class, () ->
                    shadow.compare("test", 10, (input, trace) -> {
                        count.incrementAndGet();
                        throw original;
                    }, (input, trace) -> fail("failed baseline must not start a candidate"))));
            int result = shadow.compare("test", 10, (input, trace) -> {
                count.incrementAndGet();
                return input;
            }, (input, trace) -> input);
            assertEquals(10, result);
            assertEquals(2, count.get());
            assertEquals(Report.Status.COMPARED, reports.poll(5, TimeUnit.SECONDS).status());
        });
    }

    @Test
    void timedOutCandidateClosesItsSpansWithoutExportingExceptionText() {
        var reports = new LinkedBlockingQueue<Report>();
        try (var sdk = new LocalSdk()) {
            withSdk(runner(), sdk)
                    .withBean(ReportCollector.class, () -> reports::add)
                    .withPropertyValues("shadow.timeout=1s")
                    .run(context -> {
                        int result = context.getBean(Shadow.class).compare("trace-orders", 10,
                                (input, trace) -> input, (input, trace) -> {
                                    Thread.sleep(10_000);
                                    return input;
                                });
                        assertEquals(10, result);
                        var report = reports.poll(5, TimeUnit.SECONDS);
                        assertNotNull(report);
                        assertEquals(Report.Status.TIMED_OUT, report.status());
                        assertTrue(report.candidateStarted());
                        awaitExports(sdk, "shadow.to_be", 1);
                    });
            assertTrue(sdk.sink.finished.stream()
                    .anyMatch(span -> span.name.equals("shadow.to_be") && span.error));
        }
    }

    private Run exercise(boolean remote, int port, Calculations candidate, String... token) {
        var reports = new LinkedBlockingQueue<Report>();
        var baselines = new Calculations();
        var checked = new ArrayList<Request>();
        var counts = new ArrayList<Report>();
        var encoded = new AtomicInteger();
        var attempts = new AtomicInteger();
        try (var sdk = new LocalSdk()) {
            var runner = withSdk(runner(), sdk)
                    .withBean(ReportCollector.class, () -> reports::add);
            if (remote) {
                runner = runner.withPropertyValues("shadow.mode=REMOTE", "shadow.role=SOURCE", "shadow.remote-async-http=true",
                        "shadow.target.token=" + token[0],
                        "shadow.target.url=http://127.0.0.1:" + port + RemoteWire.PATH);
            }
            var barrier = new CyclicBarrier(RATES.length);
            runner.run(context -> {
                Shadow shadow = context.getBean(Shadow.class);
                Steps steps = context.getBean(Steps.class);
                Shadow.Operation<Order, Integer, RuntimeException> baseline = (order, trace) -> {
                    if (order.amount <= RATES.length) {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception failure) {
                            throw new IllegalStateException(failure);
                        }
                    }
                    return baselines.calculate(order.amount, trace, steps);
                };
                RemoteSource.Calculation<Order, Integer, RuntimeException> calculate = remote
                        ? context.getBean(RemoteSource.class).register(CONTRACT, order -> {
                            encoded.incrementAndGet();
                            return Map.of("amount", (long) order.amount);
                        }, Order::sampling, baseline)
                        : order -> shadow.compare(CONTRACT.operation(), order, order.sampling(), baseline,
                                (input, trace) -> candidate.calculate(input.amount, trace, steps));
                List<Callable<Request>> calls = IntStream.range(0, PER_RATE * RATES.length + UNRECORDED)
                        .mapToObj(index -> (Callable<Request>) () -> order(index, sdk.api, calculate)).toList();
                try (var callers = TestExecutor.fixed(RATES.length)) {
                    for (var future : callers.invokeAll(calls)) {
                        checked.add(future.get());
                    }
                }
                long selected = checked.stream().filter(request -> request.decision.selected()).count();
                for (int i = 0; i < selected; i++) {
                    var report = reports.poll(5, TimeUnit.SECONDS);
                    assertNotNull(report, "missing comparison outcome");
                    assertEquals(Report.Status.COMPARED, report.status());
                    assertEquals(Report.Verdict.MATCH, report.finalCheck().value());
                    assertEquals(2, report.steps().size());
                    assertTrue(report.steps().stream().allMatch(step -> step.value() == Report.Verdict.MATCH));
                    counts.add(report);
                }
                assertEquals(selected, shadow.samplingDecisionCount(Shadow.SamplingDecision.SELECTED));
                assertEquals(checked.size() - selected, shadow.samplingDecisionCount(Shadow.SamplingDecision.FIXED_SKIP));
                assertEquals(selected, shadow.outcomeCount(Report.Status.COMPARED));
                assertEquals(0, shadow.outcomeCount(Report.Status.REMOTE_CIRCUIT_OPEN));
                assertEquals(0, shadow.collectionFailureCount());
                assertTrue(reports.isEmpty());
                if (remote) {
                    attempts.set((int) context.getBean(SimpleMeterRegistry.class)
                            .get("shadow.remote.http.attempts").functionCounter().count());
                    assertEquals(selected, attempts.get());
                    assertEquals(selected, encoded.get());
                    assertEquals(selected, counts.stream().map(Report::comparisonId).filter(id -> id != null).distinct().count());
                }
            });
            return new Run(remote, checked, baselines.captures, new ArrayList<>(sdk.sink.finished), counts.size(),
                    attempts.get());
        }
    }

    private static Request order(int index, OpenTelemetry api,
                                 RemoteSource.Calculation<Order, Integer, RuntimeException> calculation) {
        boolean recorded = index < PER_RATE * RATES.length;
        boolean hasParent = index / RATES.length % 2 == 1;
        double rate = recorded ? RATES[index % RATES.length] : 1;
        List<Shadow.SamplingObservation> decisions = new ArrayList<>(1);
        Order order = new Order(index + 1, new Shadow.Sampling(rate, decisions::add));
        Span parent = recorded && hasParent ? api.getTracer("synthetic").spanBuilder("synthetic.parent").startSpan()
                : !recorded ? Span.wrap(SpanContext.createFromRemoteParent(
                        "0123456789abcdef" + String.format(Locale.ROOT, "%016x", index), "0123456789abcdef",
                        TraceFlags.getDefault(), TraceState.getDefault())) : Span.getInvalid();
        Context previous = Context.current();
        assertFalse(Span.fromContext(previous).getSpanContext().isValid(), "caller context leaked on a reused thread");
        Context parentContext = Baggage.builder().put(BAGGAGE_KEY, "private-value").build()
                .storeInContext(previous.with(parent));
        try (var ignored = parentContext.makeCurrent()) {
            assertEquals(order.amount, calculation.compare(order));
            assertSame(parentContext, Context.current(), "caller context was not restored");
        } finally {
            parent.end();
        }
        assertSame(previous, Context.current());
        assertEquals(1, decisions.size());
        return new Request(order.amount, rate, recorded, parent.getSpanContext(), decisions.get(0));
    }

    private static ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class,
                        RemoteAutoConfiguration.class, ShadowMetricsAutoConfiguration.class))
                .withBean(Steps.class, Steps::new)
                .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues("shadow.enabled=true", "shadow.tracing.enabled=true", "shadow.workers=2",
                        "shadow.queue-capacity=512", "shadow.timeout=10s", "shadow.steps.shipping.mode=VALUE");
    }

    private static ApplicationContextRunner withSdk(ApplicationContextRunner runner, LocalSdk sdk) {
        return runner.withBean(OpenTelemetry.class, () -> sdk.api, bean -> bean.setDestroyMethodName(""));
    }

    private static void awaitExports(LocalSdk sdk, String name, long count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (sdk.sink.finished.stream().filter(span -> span.name.equals(name)).count() < count) {
            assertTrue(System.nanoTime() < deadline, "missing exports for " + name);
            Thread.sleep(10);
        }
    }

    private void verify(Run run, Map<Integer, Capture> candidates, List<Finished> target) throws IOException {
        List<Finished> all = new ArrayList<>(run.finished);
        all.addAll(target);
        String mode = run.remote ? "REMOTE" : "LOCAL";
        Map<String, List<Finished>> byTrace = all.stream().collect(Collectors.groupingBy(Finished::trace));
        var usedTraces = new HashSet<String>();
        var rates = new HashMap<String, int[]>();
        assertEquals(run.requests.size(), run.baselines.size());
        assertEquals(run.completed, candidates.size());
        assertEquals(run.remote ? run.completed : 0, run.attempts);
        assertTrue(candidates.values().stream().map(Capture::thread).distinct().count() < candidates.size(),
                "candidate workers must be reused");
        for (Request request : run.requests) {
            Capture baseline = run.baselines.get(request.amount);
            Capture candidate = candidates.get(request.amount);
            double rate = request.rate;
            assertEquals(rate, request.decision.requestedRate());
            assertEquals(rate, request.decision.effectiveProbability());
            if (rate == 0 || rate == 1) {
                assertEquals(rate == 1, request.decision.selected());
            }
            assertEquals(request.decision.selected(), candidate != null);
            assertEquals(request.recorded, baseline.sampled);
            assertNotNull(baseline.trace);
            assertTrue(usedTraces.add(baseline.trace), "two independent requests share a trace");
            if (candidate != null) {
                assertEquals(baseline.trace, candidate.trace, "wrong trace reached this synthetic candidate");
                assertEquals(request.recorded, candidate.sampled);
            }
            String policy = request.recorded ? "parent-based" : "unsampled-parent";
            int[] row = rates.computeIfAbsent(rate + "," + policy, ignored -> new int[6]);
            row[0]++;
            if (candidate != null) {
                row[1]++;
                row[2]++;
            } else {
                row[3]++;
            }
            if (request.recorded) {
                verifyTree(byTrace.get(baseline.trace), request, baseline, candidate, run.remote);
                row[4]++;
                if (candidate != null) {
                    row[5]++;
                }
            } else {
                assertFalse(byTrace.containsKey(baseline.trace), "unrecorded trace was exported");
            }
        }
        assertTrue(usedTraces.containsAll(byTrace.keySet()), "unexpected orphan or disconnected trace");
        Request example = run.requests.stream().filter(request -> request.recorded && request.decision.selected()
                && request.parent.isValid()).findFirst().orElseThrow();
        Capture baseline = run.baselines.get(example.amount);
        Capture candidate = candidates.get(example.amount);
        var tree = byTrace.get(baseline.trace);
        assertThrows(AssertionError.class, () -> verifyTree(tree.stream().map(span -> span.id.equals(candidate.span)
                ? span.disconnected() : span).toList(), example, baseline, candidate, run.remote));
        assertThrows(AssertionError.class, () -> verifyTree(tree.stream().map(span -> span.id.equals(candidate.span)
                ? span.withParent(baseline.span) : span).toList(), example, baseline, candidate, run.remote));
        String evidence = System.getProperty("shadow.trace.evidence");
        if (evidence != null) {
            Path out = Files.createDirectories(Path.of(evidence));
            var lines = all.stream().map(Finished::row).sorted().collect(Collectors.toCollection(ArrayList::new));
            lines.add(0, "traceId\tspanId\tparentSpanId\tparentRemote\tkind\tname\tprocess\terror");
            Files.write(out.resolve(mode.toLowerCase(Locale.ROOT) + "-spans.tsv"), lines);
            var csv = new ArrayList<String>();
            csv.add("mode,requested_rate,effective_probability,otel_policy,total,selected,completed,skipped,blocked,"
                    + "request_trees_verified,comparison_trees_verified,http_attempts");
            rates.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                int[] row = entry.getValue();
                String[] key = entry.getKey().split(",");
                csv.add(mode + "," + key[0] + "," + key[0] + "," + key[1] + ","
                        + row[0] + "," + row[1] + "," + row[2] + "," + row[3] + ",0,"
                        + row[4] + "," + row[5] + "," + (run.remote ? row[1] : 0));
            });
            Files.write(out.resolve(mode.toLowerCase(Locale.ROOT) + "-sampling.csv"), csv);
        }
        System.out.printf("%s requests=%d completed=%d recordedTrees=%d httpAttempts=%d negativeControls=2%n",
                mode, run.requests.size(), run.completed, byTrace.size(), run.attempts);
    }

    private static void verifyTree(List<Finished> tree, Request request, Capture baseline, Capture candidate,
                                   boolean remote) {
        assertNotNull(tree, "no trace for request");
        Map<String, Finished> byId = new HashMap<>();
        for (Finished span : tree) {
            assertEquals(baseline.trace, span.trace);
            assertTrue(span.trace.matches("[0-9a-f]{32}") && !span.trace.equals("0".repeat(32)));
            assertTrue(span.id.matches("[0-9a-f]{16}") && !span.id.equals(ZERO_PARENT));
            assertNull(byId.put(span.id, span), "duplicate span ID");
            assertFalse(span.error);
        }
        boolean hasParent = request.parent.isValid();
        int expected = 4 + (hasParent ? 1 : 0) + (candidate == null ? 0 : remote ? 5 : 3);
        assertEquals(expected, tree.size());
        if (hasParent) {
            assertEquals(baseline.trace, request.parent.getTraceId());
            child(tree, "synthetic.parent", ZERO_PARENT, SpanKind.INTERNAL, false, "SOURCE");
        }
        Finished root = child(tree, "shadow.request", request.parent.getSpanId(), SpanKind.INTERNAL, false, "SOURCE");
        Finished asIs = child(tree, "shadow.as_is", root.id, SpanKind.INTERNAL, false, "SOURCE");
        assertEquals(baseline.span, asIs.id);
        steps(tree, asIs, "SOURCE");
        if (candidate != null) {
            String parent = root.id;
            String process = "SOURCE";
            if (remote) {
                var client = child(tree, "shadow.http.client", parent, SpanKind.CLIENT, false, "SOURCE");
                var server = child(tree, "shadow.http.server", client.id, SpanKind.SERVER, true, "TARGET");
                parent = server.id;
                process = "TARGET";
            }
            Finished toBe = child(tree, "shadow.to_be", parent, SpanKind.INTERNAL, false, process);
            assertEquals(candidate.span, toBe.id);
            steps(tree, toBe, process);
        }
    }

    private static void steps(List<Finished> tree, Finished stage, String process) {
        child(tree, "shadow.step.annotated", stage.id, SpanKind.INTERNAL, false, process);
        child(tree, "shadow.step.explicit", stage.id, SpanKind.INTERNAL, false, process);
    }

    private static Finished child(List<Finished> tree, String name, String parent, SpanKind kind, boolean remote,
                                  String process) {
        var matches = tree.stream().filter(span -> span.name.equals(name) && span.parent.equals(parent)).toList();
        assertEquals(1, matches.size(), name + " must have parent " + parent);
        var span = matches.get(0);
        assertEquals(kind, span.kind);
        assertEquals(remote, span.remote);
        assertEquals(process, span.process);
        return span;
    }

    private record Order(int amount, Shadow.Sampling sampling) {}

    private record Request(int amount, double rate, boolean recorded, SpanContext parent,
                           Shadow.SamplingObservation decision) {}

    private record Capture(String trace, String span, boolean sampled, long thread) {}

    private record Run(boolean remote, List<Request> requests, Map<Integer, Capture> baselines,
                       List<Finished> finished, int completed, int attempts) {}

    private record Finished(String trace, String id, String parent, boolean remote, SpanKind kind,
                            String name, String process, boolean error) {
        String row() {
            return String.join("\t", trace, id, parent, Boolean.toString(remote), kind.name(), name, process,
                    Boolean.toString(error));
        }

        static Finished parse(String row) {
            String[] fields = row.split("\t");
            return new Finished(fields[0], fields[1], fields[2], Boolean.parseBoolean(fields[3]),
                    SpanKind.valueOf(fields[4]), fields[5], fields[6], Boolean.parseBoolean(fields[7]));
        }

        Finished withParent(String parentId) {
            return new Finished(trace, id, parentId, remote, kind, name, process, error);
        }

        Finished disconnected() {
            String other = (trace.startsWith("a") ? "b" : "a") + trace.substring(1);
            return new Finished(other, id, ZERO_PARENT, false, kind, name, process, error);
        }
    }

    static class Steps {
        @ShadowStep(name = "price")
        public int price(int amount) {
            return amount;
        }
    }

    private static final class Calculations {
        final Map<Integer, Capture> captures = new ConcurrentHashMap<>();

        int calculate(int amount, Trace trace, Steps steps) {
            SpanContext context = Span.current().getSpanContext();
            Capture previous = captures.putIfAbsent(amount,
                    new Capture(context.getTraceId(), context.getSpanId(), context.isSampled(),
                            Thread.currentThread().getId()));
            assertNull(previous, "duplicate execution of synthetic input");
            return steps.price(amount) + trace.step("shipping", "private-repeat-key", () -> 0);
        }
    }

    private static final class LocalSdk implements AutoCloseable {
        final LocalExporter sink;
        final OpenTelemetrySdk api;
        final SdkTracerProvider provider;

        LocalSdk() {
            this("SOURCE");
        }

        LocalSdk(String process) {
            sink = new LocalExporter(process);
            provider = SdkTracerProvider.builder().setSampler(Sampler.parentBased(Sampler.alwaysOn()))
                    .addSpanProcessor(SimpleSpanProcessor.create(sink)).build();
            api = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
        }

        @Override
        public void close() {
            provider.close();
            assertEquals(0, sink.unsafe.get(), "spans must not have payload, events or links");
        }
    }

    private static final class LocalExporter implements SpanExporter {
        final LinkedBlockingQueue<Finished> finished = new LinkedBlockingQueue<>();
        final AtomicInteger unsafe = new AtomicInteger();
        final String process;

        LocalExporter(String process) {
            this.process = process;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            for (SpanData span : spans) {
                if (!span.getAttributes().isEmpty() || !span.getEvents().isEmpty() || !span.getLinks().isEmpty()
                        || !span.getStatus().getDescription().isEmpty()) {
                    unsafe.incrementAndGet();
                }
                finished.add(new Finished(span.getTraceId(), span.getSpanId(), span.getParentSpanId(),
                        span.getParentSpanContext().isRemote(), span.getKind(), span.getName(), process,
                        span.getStatus().getStatusCode() == StatusCode.ERROR));
            }
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }

    public static final class Target {
        public static void main(String[] args) throws Exception {
            var candidate = new Calculations();
            try (var sdk = new LocalSdk("TARGET")) {
                withSdk(runner(), sdk)
                        .withPropertyValues("shadow.mode=REMOTE", "shadow.role=TARGET", "shadow.sample-rate=0",
                                "shadow.target.token=" + System.getenv("SHADOW_TRACE_TEST_TOKEN"))
                        .withBean(Calculations.class, () -> candidate)
                        .withUserConfiguration(TargetBeans.class)
                        .run(context -> {
                            Path ready = Path.of(args[0]);
                            Path staging = ready.resolveSibling("pending-port");
                            Files.writeString(staging, Integer.toString(context.getBean(RemoteTarget.class).port()));
                            Files.move(staging, ready);
                            System.in.read();
                            long recorded = candidate.captures.values().stream().filter(Capture::sampled).count();
                            awaitExports(sdk, "shadow.http.server", recorded);
                        });
                Files.write(Path.of(args[1]), sdk.sink.finished.stream().map(Finished::row).toList());
                Files.write(Path.of(args[2]), candidate.captures.entrySet().stream().map(entry -> {
                    Capture capture = entry.getValue();
                    return entry.getKey() + "\t" + capture.trace + "\t" + capture.span + "\t"
                            + capture.sampled + "\t" + capture.thread;
                }).toList());
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TargetBeans {
        @Bean
        RemoteTargetOperation<Integer, Integer> verifiedOrder(Calculations candidate, Steps steps) {
            return new RemoteTargetOperation<>(CONTRACT, fields -> fields.get("amount").intValue(), (amount, trace) -> {
                assertTrue(Baggage.current().isEmpty());
                return candidate.calculate(amount, trace, steps);
            });
        }
    }
}
