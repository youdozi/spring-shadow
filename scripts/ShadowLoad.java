package local.shadow.boot;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import com.sun.management.OperatingSystemMXBean;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import io.micrometer.core.instrument.Statistic;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import local.shadow.Mode;
import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.Shadow;
import local.shadow.ShadowStep;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

public final class ShadowLoad {
    private static final String OPERATION = "load-order";
    private static final Set<String> FIELDS = Set.of("price", "scenario", "slow");
    private static final RemoteContract CONTRACT = new RemoteContract(OPERATION, 1, FIELDS,
            Set.of("discount", "points", "shipping"));
    private static final int[] PRICES = {1, 4_999, 5_000, 9_999, 10_000, 20_000};
    private static final int[] EXPECTED = {1_251, 6_249, 6_000, 10_999, 8_500, 18_500};
    private static final int BURST_CALLERS = 32;
    private static final int GENERATOR_LIMIT = 128;
    private static final long MILLIS = 1_000_000;
    private static final OperatingSystemMXBean OS = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static final IllegalArgumentException INVALID_ORDER = new IllegalArgumentException("Invalid synthetic price");
    private static final boolean BURST_DIAGNOSTICS = Boolean.getBoolean("shadow.load.burst.diagnostics");
    private static final boolean DIRECT_BURST_RELEASE = Boolean.getBoolean("shadow.load.burst.direct-release");

    @Name("shadow.BurstCall")
    @StackTrace(false)
    static final class BurstCall extends Event {
        int order;
        int round;
        long cpuNanos;
    }

    private record Order(int price, int scenario, boolean slow) {
        Map<String, Long> fields() {
            return Map.of("price", (long) price, "scenario", (long) scenario, "slow", slow ? 1L : 0L);
        }

        static Order from(Map<String, Long> values) {
            int price = Math.toIntExact(values.get("price"));
            int scenario = Math.toIntExact(values.get("scenario"));
            long slow = values.get("slow");
            if (price < 1 || price > 20_000 || scenario < 0 || scenario > 9 || (slow != 0 && slow != 1)) {
                throw new IllegalArgumentException("Invalid synthetic input");
            }
            return new Order(price, scenario, slow == 1);
        }
    }

    public static class Steps {
        private final boolean candidate;
        private final int slowDelay;

        Steps(boolean candidate, int slowDelay) {
            this.candidate = candidate;
            this.slowDelay = slowDelay;
        }

        @ShadowStep(name = "discount", mode = Mode.BOTH)
        public int discount(int price, int scenario) {
            return (price < 5_000 ? 750 : 1_000) + (candidate && scenario == 1 ? 17 : 0);
        }

        @ShadowStep(name = "points", mode = Mode.BOTH)
        public int points() {
            return 500;
        }

        @ShadowStep(name = "shipping", mode = Mode.BOTH)
        public int shipping(int price, int scenario, boolean slow) throws InterruptedException {
            if (candidate && slow) {
                Thread.sleep(slowDelay);
            } else if (candidate && scenario == 2) {
                Thread.sleep(4);
            }
            return price < 10_000 ? 2_500 : 0;
        }
    }

    private static int payable(Steps steps, Order order) throws InterruptedException {
        return order.price() - steps.discount(order.price(), order.scenario()) - steps.points()
                + steps.shipping(order.price(), order.scenario(), order.slow());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Application {
        @Bean
        Steps sourceSteps() {
            return new Steps(false, 0);
        }

        @Bean
        Steps targetSteps(@Value("${shadow-load.candidate-delay-ms:160}") int slowDelay) {
            return new Steps(true, slowDelay);
        }

        @Bean
        SimpleMeterRegistry registry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        ConcurrentLinkedQueue<TimedReport> loadReports() {
            return new ConcurrentLinkedQueue<>();
        }

        @Bean
        CollectorLoad collectorLoad() {
            return new CollectorLoad();
        }

        @Bean
        ReportCollector collector(@Qualifier("loadReports") ConcurrentLinkedQueue<TimedReport> reports,
                                  CollectorLoad load) {
            return report -> {
                load.delay(report);
                reports.add(new TimedReport(report, System.nanoTime()));
                load.collected.incrementAndGet();
            };
        }

        @Bean
        BaselineActivity baselineActivity() {
            return new BaselineActivity(new AtomicInteger());
        }

        @Bean
        TargetActivity targetActivity() {
            return new TargetActivity(new AtomicInteger(), new AtomicInteger(), new AtomicIntegerArray(10 * PRICES.length));
        }

        @Bean
        RemoteTargetOperation<Order, Integer> targetOperation(@Qualifier("targetSteps") Steps target,
                                                              TargetActivity activity) {
            return new RemoteTargetOperation<>(CONTRACT, Order::from, (order, trace) -> activity.run(target, order));
        }

        @Bean
        RemoteSource.Calculation<Order, Integer, InterruptedException> calculation(
                Shadow shadow, @Qualifier("sourceSteps") Steps source, @Qualifier("targetSteps") Steps target,
                ObjectProvider<RemoteSource> remote, BaselineActivity activity, TargetActivity targetActivity) {
            Shadow.Operation<Order, Integer, InterruptedException> baseline = (order, trace) -> {
                activity.started().incrementAndGet();
                if (order.price() < 1) {
                    throw INVALID_ORDER;
                }
                return payable(source, order);
            };
            RemoteSource service = remote.getIfAvailable();
            if (service != null) {
                return service.register(CONTRACT, Order::fields, baseline);
            }
            return order -> shadow.compare(OPERATION, order, baseline, (value, trace) -> targetActivity.run(target, value));
        }
    }

    private record TargetActivity(AtomicInteger started, AtomicInteger finished, AtomicIntegerArray inputs) {
        int run(Steps steps, Order order) throws InterruptedException {
            started.incrementAndGet();
            try {
                int index = java.util.Arrays.binarySearch(PRICES, order.price());
                inputs.incrementAndGet(order.scenario() * PRICES.length + index);
                return payable(steps, order);
            } finally {
                finished.incrementAndGet();
            }
        }

        Map<String, Long> snapshot() {
            var snapshot = new LinkedHashMap<String, Long>();
            long completed = finished.get();
            long entered = started.get();
            snapshot.put("started", entered);
            snapshot.put("finished", completed);
            snapshot.put("in_flight", entered - completed);
            for (int i = 0; i < inputs.length(); i++) {
                snapshot.put("inputs." + PRICES[i % PRICES.length] + "." + i / PRICES.length, (long) inputs.get(i));
            }
            return snapshot;
        }
    }
    private record BaselineActivity(AtomicInteger started) {}
    private record TimedReport(Report report, long collectedAt) {}

    private static final class CollectorLoad {
        volatile Report.Status once;
        volatile int eachMillis;
        final AtomicBoolean delayedOnce = new AtomicBoolean();
        final AtomicInteger delayedCalls = new AtomicInteger();
        final AtomicInteger collected = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        volatile boolean hold;
        volatile long enteredAt;
        volatile long resumedAt;

        void armBurst() {
            entered = new CountDownLatch(1);
            resume = new CountDownLatch(1);
            hold = true;
            once = Report.Status.REMOTE_CIRCUIT_OPEN;
            delayedOnce.set(false);
        }

        void delay(Report report) throws InterruptedException {
            if (eachMillis != 0) {
                delayedCalls.incrementAndGet();
                Thread.sleep(eachMillis);
            } else if (report.status() == once && delayedOnce.compareAndSet(false, true)) {
                delayedCalls.incrementAndGet();
                enteredAt = System.nanoTime();
                entered.countDown();
                if (hold) {
                    if (!resume.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Burst never released the collector");
                    }
                } else {
                    Thread.sleep(100);
                }
                resumedAt = System.nanoTime();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String profile = args[1];
        String contract = Path.of(args[2]).toAbsolutePath().toUri().toString();
        String token = System.getenv("SHADOW_LOAD_TOKEN");
        if ("target".equals(mode)) {
            try (var context = start("target", profile, contract, token, 0);
                 var commands = new Scanner(System.in)) {
                emit("READY", Map.of("port", context.getBean(RemoteTarget.class).port(),
                        "pid", ProcessHandle.current().pid()));
                while (commands.hasNextLine() && "snapshot".equals(commands.nextLine())) {
                    var snapshot = meters(context);
                    snapshot.putAll(context.getBean(TargetActivity.class).snapshot());
                    snapshot.put("cpu_ns", OS.getProcessCpuTime());
                    snapshot.put("heap_bytes", heap());
                    emit("SNAPSHOT", snapshot);
                }
            }
            return;
        }
        boolean quick = args.length == 4 && args[3].equals("quick");
        int soakSeconds = args.length == 4 && !quick ? Integer.parseInt(args[3]) : 0;
        if (soakSeconds != 0 && (soakSeconds < 30 || soakSeconds > 300)) {
            throw new IllegalArgumentException("Use 30–300 seconds for a sustained phase");
        }
        try (TargetProcess target = "remote".equals(mode) ? new TargetProcess(profile, args[2]) : null;
             var context = start(mode, profile, contract, target == null ? null : target.token,
                     target == null ? 0 : target.port)) {
            int seconds = quick ? 1 : 4;
            var collector = context.getBean(CollectorLoad.class);
            if (profile.equals("delivery-pause") || profile.startsWith("adaptive-")) {
                phase(context, target, mode, "warmup", 1, 25, 4, false);
                phase(context, target, mode, "normal", 1, 25, 4, false);
                if (profile.equals("delivery-pause")) {
                    collector.once = Report.Status.REMOTE_CIRCUIT_OPEN;
                }
                phase(context, target, mode, "stress", 1, 500, 8, true);
                phase(context, target, mode, "recovery", 1, 25, 12, false);
                phase(context, target, mode, "stable", 1, 25, 4, false);
            } else if (profile.startsWith("delivery-")) {
                phase(context, target, mode, "warmup", 1, 100, 2, false);
                switch (profile) {
                    case "delivery-normal" -> {
                        phase(context, target, mode, "normal", 1, 250, 4, false);
                        collector.once = Report.Status.COMPARED;
                        phase(context, target, mode, "compared_pause", 1, 250, 4, false);
                        phase(context, target, mode, "recovery", 1, 100, 3, false);
                    }
                    case "delivery-sustained" -> {
                        collector.eachMillis = 12;
                        phase(context, target, mode, "sustained", 1, 250, 8, false);
                        collector.eachMillis = 0;
                        phase(context, target, mode, "recovery", 1, 100, 3, false);
                    }
                    case "delivery-burst" -> {
                        int rounds = Integer.getInteger("shadow.load.burst.rounds", 1);
                        for (int i = 1; i <= rounds; i++) {
                            if (i > 1) {
                                phase(context, target, mode, "burst_rewarm", i, 25, 1, false);
                            }
                            prepareBurst(context);
                            collector.armBurst();
                            phase(context, target, mode, "burst", i, 33, 1, false);
                        }
                    }
                    default -> throw new IllegalArgumentException("Unknown delivery profile");
                }
            } else if (profile.startsWith("breaker-")) {
                phase(context, target, mode, "warmup", 1, 25, 4, false);
                phase(context, target, mode, "normal", 1, 300, 4, false);
                phase(context, target, mode, "stress", 1, 500, 4, true);
                phase(context, target, mode, "recovery", 1, 25, 4, false);
                phase(context, target, mode, "stable", 1, 25, 4, false);
                target.close();
                phase(context, null, mode, "connection_refused", 1, 25, 2, false);
            } else if ("normal".equals(profile)) {
                phase(context, target, mode, "warmup", 1, quick ? 25 : 120, quick ? 2 : 5, false);
                if (soakSeconds > 0) {
                    phase(context, target, mode, "steady", 1, 120, soakSeconds, false);
                } else if (quick) {
                    phase(context, target, mode, "medium", 1, 50, seconds, false);
                } else {
                    phase(context, target, mode, "low", 1, 50, seconds, false);
                    for (int i = 1; i <= 3; i++) {
                        phase(context, target, mode, "medium", i, 120, seconds, false);
                    }
                    phase(context, target, mode, "high", 1, 300, seconds, false);
                }
            } else {
                phase(context, target, mode, "stress_warmup", 1, 25, quick ? 2 : 4, false);
                phase(context, target, mode, "stress_baseline", 1, 25, seconds, false);
                phase(context, target, mode, "stress", 1, 500, seconds, true);
                phase(context, target, mode, "recovery", 1, 25, seconds, false);
            }
        }
    }

    private static ConfigurableApplicationContext start(String mode, String profile, String contract,
                                                        String token, int port) {
        boolean adaptiveProfile = profile.startsWith("adaptive-") || profile.startsWith("delivery-");
        boolean breaker = profile.startsWith("breaker-") || profile.equals("adaptive-breaker")
                || profile.equals("delivery-pause") || profile.equals("delivery-burst");
        boolean stress = adaptiveProfile || breaker || "stress".equals(profile);
        boolean remote = "remote".equals(mode) || "target".equals(mode);
        var application = new SpringApplication(Application.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        var args = new ArrayList<>(List.of("--spring.config.location=optional:classpath:/shadow-load-empty.yml",
                "--spring.main.banner-mode=off", "--logging.level.root=WARN",
                "--shadow.enabled=" + !"off".equals(mode), "--shadow.sample-rate=1",
                "--shadow.mode=" + (remote ? "REMOTE" : "LOCAL"), "--shadow.contract-location=" + contract,
                "--shadow.timeout=" + (adaptiveProfile ? "120ms" : stress ? "80ms" : "250ms"),
                "--shadow.workers=" + (stress ? 2 : 8),
                "--shadow.queue-capacity=" + (stress ? 4 : 128), "--shadow.max-measured-steps=16",
                "--shadow.max-payload-bytes=65536"));
        if (adaptiveProfile) {
            args.add("--shadow.adaptive-sampling.enabled=" + !profile.equals("adaptive-off"));
            args.add("--shadow-load.candidate-delay-ms=" + (breaker ? 160 : 12));
        }
        if (remote) {
            if (token == null) {
                throw new IllegalStateException("Missing ephemeral loopback token");
            }
            args.add("--shadow.role=" + ("target".equals(mode) ? "TARGET" : "SOURCE"));
            args.add("--shadow.target.port=" + port);
            args.add("--shadow.target.url=http://127.0.0.1:" + port + "/_shadow/v1/compare");
            System.setProperty("shadow.target.token", token);
        }
        if (breaker && "remote".equals(mode)) {
            args.add("--shadow.circuit-breaker.enabled=" + !profile.equals("breaker-off"));
            args.add("--shadow.circuit-breaker.failure-threshold=3");
            args.add("--shadow.circuit-breaker.open-duration=600ms");
        }
        return application.run(args.toArray(String[]::new));
    }

    private static final class TargetProcess implements AutoCloseable {
        final String token;
        final Process process;
        final BufferedReader messages;
        final PrintWriter commands;
        final int port;

        TargetProcess(String profile, String contract) throws Exception {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xms64m", "-Xmx256m", "-cp", System.getProperty("java.class.path"),
                    ShadowLoad.class.getName(), "target", profile, contract).redirectError(ProcessBuilder.Redirect.INHERIT);
            builder.environment().put("SHADOW_LOAD_TOKEN", token);
            process = builder.start();
            messages = new BufferedReader(new InputStreamReader(process.getInputStream()));
            commands = new PrintWriter(process.getOutputStream(), true);
            try {
                port = Math.toIntExact(read("READY").get("port"));
            } catch (Exception failed) {
                close();
                throw failed;
            }
        }

        Map<String, Long> snapshot() throws Exception {
            commands.println("snapshot");
            return read("SNAPSHOT");
        }

        private Map<String, Long> read(String prefix) throws Exception {
            String line;
            while ((line = messages.readLine()) != null) {
                if (line.startsWith(prefix + "\t")) {
                    var fields = new LinkedHashMap<String, Long>();
                    for (var pair : line.split("\t")) {
                        int equals = pair.indexOf('=');
                        if (equals >= 0) {
                            fields.put(pair.substring(0, equals), Long.parseLong(pair.substring(equals + 1)));
                        }
                    }
                    return fields;
                }
                System.err.println(line);
            }
            throw new IllegalStateException("Target exited while waiting for " + prefix);
        }

        @Override
        public void close() throws InterruptedException {
            commands.close();
            if (!process.waitFor(4, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Target did not terminate");
                }
            }
            if (process.exitValue() != 0) {
                throw new IllegalStateException("Target exited with status " + process.exitValue());
            }
        }
    }

    private record Call(long due, long start, long end, boolean failed, boolean wrong, int priceIndex, int scenario) {}

    private static BurstCall beginBurstEvent(int index, int round) {
        var event = new BurstCall();
        event.order = index;
        event.round = round;
        event.cpuNanos = ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
        event.begin();
        return event;
    }

    private static void commitBurstEvent(BurstCall event) {
        event.end();
        long cpu = ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
        event.cpuNanos = cpu < 0 ? -1 : cpu - event.cpuNanos;
        event.commit();
    }

    @SuppressWarnings("unchecked")
    private static void prepareBurst(ConfigurableApplicationContext context) throws Exception {
        var calculation = (RemoteSource.Calculation<Order, Integer, InterruptedException>)
                context.getBean(RemoteSource.Calculation.class);
        var reports = (ConcurrentLinkedQueue<TimedReport>) context.getBean("loadReports");
        for (int i = 0; i < 3; i++) {
            if (calculation.compare(new Order(PRICES[i], 0, true)) != EXPECTED[i]) {
                throw new IllegalStateException("Incorrect burst priming response");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            TimedReport report;
            while ((report = reports.poll()) == null) {
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("Missing priming timeout");
                }
                Thread.sleep(1);
            }
            if (report.report().status() != Report.Status.TIMED_OUT) {
                throw new IllegalStateException("Expected a priming timeout: " + report.report().status());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void phase(ConfigurableApplicationContext context, TargetProcess target, String mode, String name,
                              int repeat, int rate, int seconds, boolean slow) throws Exception {
        var calculation = (RemoteSource.Calculation<Order, Integer, InterruptedException>)
                context.getBean(RemoteSource.Calculation.class);
        var reports = (ConcurrentLinkedQueue<TimedReport>) context.getBean("loadReports");
        var shadow = context.getBean(Shadow.class);
        var collector = context.getBean(CollectorLoad.class);
        boolean burst = name.equals("burst");
        int delayedBefore = collector.delayedCalls.get();
        long resumeBefore = collector.resumedAt;
        var baselineActivity = context.getBean(BaselineActivity.class).started();
        int baselineBefore = baselineActivity.get();
        if (!reports.isEmpty()) {
            throw new IllegalStateException("Late report from previous phase");
        }
        try {
            calculation.compare(new Order(-1, 0, false));
            throw new IllegalStateException("Expected the AS-IS exception");
        } catch (IllegalArgumentException failure) {
            if (failure != INVALID_ORDER) {
                throw failure;
            }
        }
        var targetBefore = target == null ? Map.<String, Long>of() : target.snapshot();
        var localActivity = mode.equals("local") ? context.getBean(TargetActivity.class) : null;
        var localBefore = localActivity == null ? Map.<String, Long>of() : localActivity.snapshot();
        var before = meters(context);
        var timeline = new CircuitTimeline(context);
        var sampling = new SamplingTimeline(shadow, context.getBean(SimpleMeterRegistry.class));
        var backlog = new ReportBacklog(shadow, context.getBean(SimpleMeterRegistry.class), collector, before);
        Map<String, Object> row = new LinkedHashMap<>();
        var calls = new ConcurrentLinkedQueue<Call>();
        long[] burstStartOffsets = burst ? new long[33] : null;
        long[] burstElapsed = burst ? new long[33] : null;
        int generatorLimit = burst ? BURST_CALLERS : GENERATOR_LIMIT;
        var permits = new Semaphore(generatorLimit);
        var errors = new AtomicInteger();
        int dropped = 0;
        int missedWindow = 0;
        int maxInFlight = 0;
        long peakHeap = heap();
        long cpuStart = OS.getProcessCpuTime();
        long cpuEnd;
        long start;
        long stop;
        long scheduledEnd;
        long barrierReleased = 0;
        long[] burstSetup = burst && BURST_DIAGNOSTICS ? new long[3] : null;
        Instant wall;
        var burstReady = new CountDownLatch(BURST_CALLERS);
        var burstStart = DIRECT_BURST_RELEASE ? null : new CountDownLatch(1);
        var burstReleased = burst && DIRECT_BURST_RELEASE ? new AtomicBoolean() : null;
        Thread[] burstWaiters = burst && DIRECT_BURST_RELEASE ? new Thread[BURST_CALLERS] : null;
        try (var executor = burst ? Executors.newFixedThreadPool(BURST_CALLERS, Thread.ofPlatform().daemon().factory())
                : Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                int startupTasks = burst ? BURST_CALLERS : 1;
                var ready = new CountDownLatch(startupTasks);
                for (int i = 0; i < startupTasks; i++) {
                    executor.execute(ready::countDown);
                }
                if (!ready.await(2, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Generator threads did not start");
                }
                start = System.nanoTime();
                wall = Instant.now();
                if (burstSetup != null) {
                    burstSetup[0] = System.nanoTime() - start;
                }
                timeline.observe(start);
                if (burstSetup != null) {
                    burstSetup[1] = System.nanoTime() - start - burstSetup[0];
                }
                sampling.observe(start, true);
                if (burstSetup != null) {
                    burstSetup[2] = System.nanoTime() - start - burstSetup[0] - burstSetup[1];
                }
                scheduledEnd = start + TimeUnit.SECONDS.toNanos(seconds);
                int first = 0;
                if (burst) {
                    var order = new Order(PRICES[0], 0, false);
                    var event = BURST_DIAGNOSTICS ? beginBurstEvent(0, repeat) : null;
                    long entered = System.nanoTime();
                    int response = calculation.compare(order);
                    long finished = System.nanoTime();
                    if (event != null) {
                        commitBurstEvent(event);
                    }
                    if (response != EXPECTED[0] || !collector.entered.await(500, TimeUnit.MILLISECONDS)) {
                        throw new IllegalStateException("Burst collector did not hold its first circuit report");
                    }
                    calls.add(new Call(start, entered, finished, false, false, 0, 0));
                    burstStartOffsets[0] = entered - start;
                    burstElapsed[0] = finished - entered;
                    first = 1;
                    backlog.observe();
                }
                long nextHeap = start;
                for (int i = first; i < rate * seconds; i++) {
                    long due = burst ? start : start + i * 1_000_000_000L / rate;
                    long now = System.nanoTime();
                    while (now < due) {
                        LockSupport.parkNanos(due - now);
                        now = System.nanoTime();
                    }
                    if (now >= scheduledEnd) {
                        missedWindow = rate * seconds - i;
                        break;
                    }
                    if (errors.get() >= 20) {
                        throw new IllegalStateException("Stopped after 20 AS-IS errors");
                    }
                    timeline.observe(now);
                    sampling.observe(now, false);
                    backlog.observe();
                    if (!permits.tryAcquire()) {
                        dropped++;
                        continue;
                    }
                    maxInFlight = Math.max(maxInFlight, generatorLimit - permits.availablePermits());
                    if (now >= nextHeap) {
                        peakHeap = Math.max(peakHeap, heap());
                        nextHeap = now + 100 * MILLIS;
                    }
                    int index = i % PRICES.length;
                    int ordinal = i;
                    var order = new Order(PRICES[index], (i / PRICES.length) % 10, slow);
                    executor.execute(() -> {
                        if (burst) {
                            if (DIRECT_BURST_RELEASE) {
                                burstWaiters[ordinal - 1] = Thread.currentThread();
                                burstReady.countDown();
                                while (!burstReleased.get()) {
                                    LockSupport.park();
                                    if (Thread.currentThread().isInterrupted()) {
                                        return;
                                    }
                                }
                            } else {
                                burstReady.countDown();
                                try {
                                    burstStart.await();
                                } catch (InterruptedException interrupted) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                        }
                        var event = burst && BURST_DIAGNOSTICS ? beginBurstEvent(ordinal, repeat) : null;
                        long entered = System.nanoTime();
                        long finished;
                        boolean failed = false;
                        boolean wrong = false;
                        try {
                            int actual = calculation.compare(order);
                            finished = System.nanoTime();
                            wrong = actual != EXPECTED[index];
                        } catch (Exception failure) {
                            finished = System.nanoTime();
                            failed = true;
                            if (errors.get() == 0) {
                                System.err.println(failure);
                            }
                        }
                        if (wrong || failed) {
                            errors.incrementAndGet();
                        }
                        if (event != null) {
                            commitBurstEvent(event);
                        }
                        if (burst) {
                            burstStartOffsets[ordinal] = entered - due;
                            burstElapsed[ordinal] = finished - entered;
                        }
                        calls.add(new Call(due, entered, finished, failed, wrong, index, order.scenario()));
                        permits.release();
                    });
                }
                if (burst) {
                    if (!burstReady.await(300, TimeUnit.MILLISECONDS)) {
                        throw new IllegalStateException("Burst callers did not reach the barrier");
                    }
                    barrierReleased = System.nanoTime() - start;
                    if (DIRECT_BURST_RELEASE) {
                        burstReleased.set(true);
                        for (Thread waiter : burstWaiters) {
                            LockSupport.unpark(waiter);
                        }
                    } else {
                        burstStart.countDown();
                    }
                    executor.shutdown();
                    if (!executor.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                        throw new IllegalStateException("Burst callers did not return with collector held");
                    }
                    backlog.observe();
                    collector.resume.countDown();
                }
                while (System.nanoTime() < scheduledEnd) {
                    long remaining = scheduledEnd - System.nanoTime();
                    if (burst) {
                        backlog.observe();
                        remaining = Math.min(remaining, MILLIS);
                    }
                    LockSupport.parkNanos(remaining);
                }
                stop = System.nanoTime();
                sampling.observe(stop, true);
                cpuEnd = OS.getProcessCpuTime();
                executor.shutdown();
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("AS-IS callers failed to finish in five seconds");
                }
            } finally {
                if (burst) {
                    collector.resume.countDown();
                }
                executor.shutdownNow();
            }
        }
        long requestDone = calls.stream().mapToLong(Call::end).max().orElse(start);
        long eligible = mode.equals("off") ? 0 : calls.stream().filter(call -> !call.failed()).count();
        long drainStart = System.nanoTime();
        long drainDeadline = drainStart + 5_000 * MILLIS;
        long previousCollectionFailures = before.getOrDefault("shadow.collection.failures", 0L);
        long previousBaselineFailures = before.getOrDefault("shadow.sampling.baseline.failures", 0L);
        while (System.nanoTime() < drainDeadline) {
            backlog.observe();
            timeline.observe(System.nanoTime());
            long outcomes = 0;
            for (Report.Status status : Report.Status.values()) {
                outcomes += shadow.outcomeCount(status) - before.getOrDefault("shadow.outcomes." + status, 0L);
            }
            long selected = shadow.samplingDecisionCount(Shadow.SamplingDecision.SELECTED)
                    - before.getOrDefault("shadow.sampling.decisions.SELECTED", 0L);
            long baselineFailures = shadow.sampledBaselineFailureCount() - previousBaselineFailures;
            if (outcomes + baselineFailures >= selected
                    && shadow.outstandingReportCount() == 0
                    && reports.size() + shadow.collectionFailureCount() - previousCollectionFailures >= outcomes) {
                break;
            }
            Thread.sleep(10);
        }
        long reconciled = System.nanoTime();
        if (target != null && slow) {
            Thread.sleep(900);
        } else {
            Thread.sleep(100);
        }
        var targetAfter = target == null ? Map.<String, Long>of() : target.snapshot();
        if (targetAfter.getOrDefault("in_flight", 0L) != 0) {
            throw new IllegalStateException("TARGET still executing at drain boundary");
        }
        long drained = System.nanoTime();
        timeline.observe(drained);
        sampling.observe(drained, true);
        var after = meters(context);
        var collected = new ArrayList<TimedReport>();
        TimedReport report;
        while ((report = reports.poll()) != null) {
            collected.add(report);
        }

        row.put("mode", mode);
        row.put("phase", name);
        row.put("repeat", repeat);
        row.put("requested_rps", rate);
        row.put("scheduled", rate * seconds);
        row.put("generator_limit", generatorLimit);
        row.put("generator_max_in_flight", maxInFlight);
        row.put("generator_dropped", dropped);
        row.put("generator_missed_window", missedWindow);
        row.put("started", calls.size());
        row.put("started_in_window", calls.stream().filter(call -> call.start() < scheduledEnd).count());
        row.put("completed_in_window", calls.stream().filter(call -> call.end() <= scheduledEnd).count());
        row.put("completed_after_window", calls.stream().filter(call -> call.end() > scheduledEnd).count());
        row.put("completed", calls.size());
        row.put("failed", calls.stream().filter(Call::failed).count());
        row.put("wrong", calls.stream().filter(Call::wrong).count());
        row.put("expected_exceptions_verified", 1);
        row.put("baseline_calls", baselineActivity.get() - baselineBefore);
        row.put("expected_mismatch_inputs", calls.stream().filter(call -> call.scenario() == 1).count());
        int[] inputCounts = new int[10 * PRICES.length];
        calls.forEach(call -> inputCounts[call.scenario() * PRICES.length + call.priceIndex()]++);
        for (int i = 0; i < inputCounts.length; i++) {
            row.put("inputs." + PRICES[i % PRICES.length] + "." + i / PRICES.length, inputCounts[i]);
        }
        row.put("offer_start", wall);
        row.put("offer_end", wall.plusNanos(scheduledEnd - start));
        row.put("last_response", wall.plusNanos(requestDone - start));
        row.put("drain_end", wall.plusNanos(drained - start));
        row.put("offer_ns", scheduledEnd - start);
        row.put("generator_end_overshoot_ns", stop - scheduledEnd);
        row.put("response_span_ns", requestDone - start);
        row.put("drain_after_offer_ns", drained - scheduledEnd);
        row.put("report_reconcile_wait_ns", reconciled - drainStart);
        row.put("report_reconcile_deadline_hit", reconciled >= drainDeadline ? 1 : 0);
        row.put("collector_delayed_calls", collector.delayedCalls.get() - delayedBefore);
        row.put("observed_report_backlog_max", backlog.peak);
        row.put("observed_report_outstanding_max", backlog.peakOutstanding);
        row.put("observed_report_queue_max", backlog.peakQueue);
        row.put("observed_report_drain_after_resume_ns", backlog.emptyAfterResume);
        row.put("source_offer_cpu_ns", cpuEnd - cpuStart);
        row.put("source_with_drain_cpu_ns", OS.getProcessCpuTime() - cpuStart);
        row.put("source_sampled_peak_heap_bytes", peakHeap);
        row.put("source_drain_heap_bytes", heap());
        row.put("separate_target_jvm", target == null ? 0 : 1);
        row.put("source_pid", ProcessHandle.current().pid());
        if (target != null) {
            row.put("target_pid", target.process.pid());
            row.put("target_port", target.port);
        }
        stats(row, "response_ns", calls.stream().map(call -> call.end() - call.start()).toList());
        stats(row, "scheduler_lag_ns", calls.stream().map(call -> call.start() - call.due()).toList());
        if (burst) {
            var elapsed = java.util.Arrays.stream(burstElapsed).boxed().toList();
            stats(row, "concurrent_response_ns", elapsed.subList(1, elapsed.size()));
            var legacy = new ArrayList<>(elapsed);
            legacy.set(0, legacy.getFirst() + burstStartOffsets[0]);
            stats(row, "legacy_response_ns", legacy);
            row.put("burst_response_ns", java.util.Arrays.toString(burstElapsed));
            row.put("burst_start_offsets_ns", java.util.Arrays.toString(burstStartOffsets));
            row.put("burst_barrier_release_ns", barrierReleased);
            if (burstSetup != null) {
                row.put("burst_setup_ns", java.util.Arrays.toString(burstSetup));
            }
        }
        row.put("eligible", eligible);
        row.put("reports", collected.size());
        long lastCollection = collected.stream().mapToLong(TimedReport::collectedAt).max().orElse(start);
        row.put("last_collection_after_offer_ns", Math.max(0, lastCollection - scheduledEnd));
        row.put("collector_resume_offset_ns", collector.resumedAt == resumeBefore ? -1 : collector.resumedAt - start);
        row.put("collector_hold_ns", collector.resumedAt == resumeBefore ? -1 : collector.resumedAt - collector.enteredAt);
        row.put("last_collection_after_resume_ns", collector.resumedAt == resumeBefore ? -1
                : Math.max(0, lastCollection - collector.resumedAt));
        row.put("first_comparison_ns", collected.stream().filter(entry -> entry.report().status() == Report.Status.COMPARED)
                .mapToLong(entry -> entry.collectedAt() - start).min().orElse(-1));
        timeline.addTo(row, start);
        sampling.addTo(row, start);
        var identities = Collections.newSetFromMap(new IdentityHashMap<Report, Boolean>());
        var ids = new HashSet<java.util.UUID>();
        int duplicates = 0;
        var times = new LinkedHashMap<String, List<Long>>();
        for (TimedReport timed : collected) {
            Report entry = timed.report();
            if (!identities.add(entry) || (entry.comparisonId() != null && !ids.add(entry.comparisonId()))) {
                duplicates++;
            }
            increment(row, "reports." + entry.status());
            if (entry.queueNanos() != null) {
                times.computeIfAbsent(entry.candidateStarted() ? "queue_started_ns" : "queue_unstarted_ns",
                        ignored -> new ArrayList<>()).add(entry.queueNanos());
            }
            if (entry.httpNanos() != null) {
                times.computeIfAbsent("http_ns", ignored -> new ArrayList<>()).add(entry.httpNanos());
            }
            if (entry.finalCheck() != null) {
                check(row, times, "final", entry.finalCheck());
            }
            for (var step : entry.steps()) {
                check(row, times, step.key().stepId(), step);
            }
        }
        row.put("duplicates_detected", duplicates);
        row.put("remote_unique_ids", ids.size());
        long emitted = after.entrySet().stream().filter(entry -> entry.getKey().startsWith("shadow.outcomes."))
                .mapToLong(entry -> entry.getValue() - before.getOrDefault(entry.getKey(), 0L)).sum();
        row.put("uncollected", emitted - (collected.size() - duplicates));
        times.forEach((key, values) -> stats(row, key, values));
        after.forEach((key, value) -> row.put("meter." + key, value - before.getOrDefault(key, 0L)));
        targetAfter.forEach((key, value) -> row.put("target." + key,
                key.equals("heap_bytes") || key.equals("in_flight") ? value : value - targetBefore.getOrDefault(key, 0L)));
        if (localActivity != null) {
            localActivity.snapshot().forEach((key, value) -> row.put("candidate." + key,
                    key.equals("in_flight") ? value : value - localBefore.getOrDefault(key, 0L)));
        }
        emit("RESULT", row);
    }

    private static final class ReportBacklog {
        final Shadow shadow;
        final io.micrometer.core.instrument.Gauge outstanding;
        final io.micrometer.core.instrument.Gauge queue;
        final CollectorLoad collector;
        final int previousCollected;
        final long previousTerminals;
        final long previousFailures;
        final long previousResume;
        int peak;
        int peakOutstanding = -1;
        int peakQueue = -1;
        long emptyAfterResume = -1;

        ReportBacklog(Shadow shadow, SimpleMeterRegistry registry, CollectorLoad collector,
                      Map<String, Long> before) {
            this.shadow = shadow;
            this.collector = collector;
            previousCollected = collector.collected.get();
            previousResume = collector.resumedAt;
            outstanding = registry.find("shadow.collection.outstanding").gauge();
            queue = registry.find("shadow.collection.queue.depth").gauge();
            previousTerminals = before.entrySet().stream().filter(entry -> entry.getKey().startsWith("shadow.outcomes."))
                    .mapToLong(Map.Entry::getValue).sum();
            previousFailures = before.getOrDefault("shadow.collection.failures", 0L);
        }

        void observe() {
            long terminals = -previousTerminals;
            for (Report.Status status : Report.Status.values()) {
                terminals += shadow.outcomeCount(status);
            }
            long pending = terminals - (collector.collected.get() - previousCollected)
                    - (shadow.collectionFailureCount() - previousFailures);
            peak = (int) Math.max(peak, pending);
            long resumed = collector.resumedAt;
            if (resumed != previousResume && emptyAfterResume == -1 && pending == 0) {
                emptyAfterResume = System.nanoTime() - resumed;
            }
            if (outstanding != null) {
                peakOutstanding = (int) Math.max(peakOutstanding, outstanding.value());
                peakQueue = (int) Math.max(peakQueue, queue.value());
            }
        }
    }

    private static Map<String, Long> meters(ConfigurableApplicationContext context) {
        var output = new LinkedHashMap<String, Long>();
        var registry = context.getBean(SimpleMeterRegistry.class);
        for (var meter : registry.getMeters()) {
            var id = meter.getId();
            String name = id.getName();
            String tags = switch (name) {
                case "shadow.outcomes" -> "." + id.getTag("status");
                case "shadow.queue" -> "." + id.getTag("started");
                case "shadow.checks" -> "." + id.getTag("scope") + "." + id.getTag("axis") + "." + id.getTag("verdict");
                case "shadow.remote.target.execution" -> "." + id.getTag("scope");
                case "shadow.remote.http.attempts", "shadow.remote.circuit.blocked" -> "";
                case "shadow.remote.circuit.transitions" -> "." + id.getTag("from") + "." + id.getTag("to");
                case "shadow.sampling.decisions" -> "." + id.getTag("decision");
                case "shadow.sampling.adjustments" -> "." + id.getTag("direction");
                case "shadow.sampling.baseline.failures" -> "";
                case "shadow.candidates.submitted" -> "";
                case "shadow.binding.mismatch", "shadow.required.missing" -> "." + id.getTag("scope") + "." + id.getTag("side");
                case "shadow.remote.http", "shadow.collection.failures", "shadow.remote.target.captures",
                        "shadow.collection.delivered", "shadow.collection.drain.timeouts" -> "";
                case "shadow.collection.failures.by_cause" -> "." + id.getTag("cause");
                default -> null;
            };
            if (tags != null) {
                for (var measurement : meter.measure()) {
                    if (measurement.getStatistic() == Statistic.COUNT) {
                        output.put(name + tags, Math.round(measurement.getValue()));
                    } else if (measurement.getStatistic() == Statistic.TOTAL_TIME) {
                        output.put(name + tags + ".total_ns", Math.round(measurement.getValue() * 1_000_000_000));
                    }
                }
            }
        }
        return output;
    }

    private static final class SamplingTimeline {
        private final Shadow shadow;
        private final io.micrometer.core.instrument.FunctionCounter attempts;
        private final List<SamplingPoint> points = new ArrayList<>();
        private long observedAt;

        SamplingTimeline(Shadow shadow, SimpleMeterRegistry registry) {
            this.shadow = shadow;
            attempts = registry.find("shadow.remote.http.attempts").functionCounter();
        }

        void observe(long now, boolean force) {
            if (!force && now - observedAt < 250 * MILLIS) {
                return;
            }
            observedAt = now;
            points.add(new SamplingPoint(now, Math.round(shadow.currentSampleRate() * 1_000_000),
                    shadow.samplingDecisionCount(Shadow.SamplingDecision.SELECTED),
                    shadow.samplingDecisionCount(Shadow.SamplingDecision.ADAPTIVE_SKIP),
                    shadow.outcomeCount(Report.Status.COMPARED), shadow.outcomeCount(Report.Status.SATURATED),
                    shadow.outcomeCount(Report.Status.TIMED_OUT), shadow.outcomeCount(Report.Status.REMOTE_CIRCUIT_OPEN),
                    attempts == null ? 0 : Math.round(attempts.count()), shadow.candidateSubmissionCount(),
                    shadow.candidateQueueDepth(), shadow.activeCandidateCount()));
        }

        void addTo(Map<String, Object> row, long start) {
            SamplingPoint base = points.getFirst();
            row.put("sampling_timeline", String.join(",", points.stream().map(point -> (point.at() - start) + ":"
                    + point.ratePpm() + ":" + (point.selected() - base.selected()) + ":"
                    + (point.skipped() - base.skipped()) + ":" + (point.compared() - base.compared()) + ":"
                    + (point.saturated() - base.saturated()) + ":" + (point.timedOut() - base.timedOut()) + ":"
                    + (point.blocked() - base.blocked()) + ":" + (point.attempts() - base.attempts()) + ":"
                    + (point.submitted() - base.submitted()) + ":" + point.queueDepth() + ":" + point.active()).toList()));
        }
    }

    private record SamplingPoint(long at, long ratePpm, long selected, long skipped, long compared, long saturated,
                                 long timedOut, long blocked, long attempts, long submitted, int queueDepth, int active) {}

    private static final class CircuitTimeline {
        private final io.micrometer.core.instrument.Gauge gauge;
        private final List<io.micrometer.core.instrument.FunctionCounter> counters;
        private final Map<String, Long> counts = new LinkedHashMap<>();
        private final List<CircuitEvent> events = new ArrayList<>();
        private final long initialState;
        private long nextObservation = System.nanoTime();

        CircuitTimeline(ConfigurableApplicationContext context) {
            var registry = context.getBean(SimpleMeterRegistry.class);
            gauge = registry.find("shadow.remote.circuit.state").gauge();
            counters = registry.find("shadow.remote.circuit.transitions").functionCounters().stream()
                    .sorted(java.util.Comparator.comparingInt(counter ->
                            RemoteCircuitBreaker.State.valueOf(counter.getId().getTag("from")).ordinal()))
                    .toList();
            initialState = gauge == null ? -1 : Math.round(gauge.value());
            counters.forEach(counter -> counts.put(edge(counter), Math.round(counter.count())));
        }

        void observe(long now) {
            if (gauge == null || now - nextObservation < 0) {
                return;
            }
            nextObservation = now + 5 * MILLIS;
            for (var counter : counters) {
                String edge = edge(counter);
                long count = Math.round(counter.count());
                long previous = counts.put(edge, count);
                if (count > previous) {
                    events.add(new CircuitEvent(edge, now, count - previous));
                }
            }
        }

        void addTo(Map<String, Object> row, long start) {
            if (gauge == null) {
                return;
            }
            row.put("circuit_state_before", initialState);
            row.put("circuit_state_after", Math.round(gauge.value()));
            row.put("circuit_events", String.join(",", events.stream()
                    .map(event -> event.edge() + ":" + (event.observedAt() - start) + ":" + event.count()).toList()));
        }

        private static String edge(io.micrometer.core.instrument.FunctionCounter counter) {
            return counter.getId().getTag("from") + "." + counter.getId().getTag("to");
        }
    }

    private record CircuitEvent(String edge, long observedAt, long count) {}

    private static void check(Map<String, Object> row, Map<String, List<Long>> times, String scope, Report.Check check) {
        increment(row, scope + ".value." + check.value());
        increment(row, scope + ".time." + check.time());
        increment(row, scope + ".structure." + check.structure());
        if (check.timing() != null) {
            times.computeIfAbsent(scope + ".as_is_ns", ignored -> new ArrayList<>()).add(check.timing().baselineNanos());
            times.computeIfAbsent(scope + ".to_be_ns", ignored -> new ArrayList<>()).add(check.timing().candidateNanos());
        }
    }

    private static void increment(Map<String, Object> row, String key) {
        row.put(key, (int) row.getOrDefault(key, 0) + 1);
    }

    private static void stats(Map<String, Object> row, String key, List<Long> values) {
        row.put(key + ".n", values.size());
        if (values.isEmpty()) {
            return;
        }
        long[] sorted = values.stream().mapToLong(Long::longValue).sorted().toArray();
        for (int percentile : new int[]{50, 95, 99, 100}) {
            row.put(key + ".p" + percentile, sorted[(percentile * sorted.length + 99) / 100 - 1]);
        }
    }

    private static long heap() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static void emit(String prefix, Map<String, ?> fields) {
        var line = new StringBuilder(prefix);
        fields.forEach((key, value) -> line.append('\t').append(key).append('=').append(value));
        System.out.println(line);
        System.out.flush();
    }
}
