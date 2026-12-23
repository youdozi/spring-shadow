package local.shadow.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import local.shadow.ComparisonWindows;
import local.shadow.ComparisonWindows.Count;
import local.shadow.ComparisonWindows.Evidence;
import local.shadow.ComparisonWindows.Window;
import local.shadow.CutoverReadiness;
import org.junit.jupiter.api.Test;
import org.springframework.boot.json.BasicJsonParser;

class ReadinessWindowsTest {
    private static final BasicJsonParser JSON = new BasicJsonParser();
    private static final long WINDOW_MS = 5_000;
    private static final long SETTLEMENT_MS = 600;
    private static final long REFRESH_MS = 500;
    private static final Set<String> ROSTER = Set.of("shop-a", "shop-b");
    private static final Map<String, String> OWNERS_V1 = Map.of(
            "shop-a", "11111111-1111-1111-1111-111111111111",
            "shop-b", "22222222-2222-2222-2222-222222222222"
    );
    private static final Map<String, String> OWNERS_V2 = Map.of(
            "shop-a", "11111111-1111-1111-1111-111111111111",
            "shop-b", "33333333-3333-3333-3333-333333333333"
    );

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void setMillis(long value) {
            millis.set(value);
        }

        void advance(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }

    private static final class StubRedisStore implements ReadinessWindowStore {
        volatile String generation = "aaa111:bbb222";
        volatile Map<String, String> owners = OWNERS_V1;
        volatile long leaseMillis = 1_500;
        volatile IOException failure;
        volatile Runnable beforeLiveEvidence;
        final AtomicInteger liveEvidenceCalls = new AtomicInteger();
        final AtomicInteger renewals = new AtomicInteger();
        final AtomicInteger releases = new AtomicInteger();
        volatile CountDownLatch renewing;
        volatile CountDownLatch unblock;

        @Override
        public boolean renew() {
            renewals.incrementAndGet();
            if (renewing != null) {
                renewing.countDown();
                try {
                    unblock.await();
                } catch (InterruptedException stopped) {
                    throw new IllegalStateException(stopped);
                }
            }
            return false;
        }

        @Override
        public void release() throws IOException {
            releases.incrementAndGet();
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void publish(String instance, long start, String data) throws IOException {
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public String read(String instance, long start, boolean live) throws IOException {
            if (failure != null) {
                throw failure;
            }
            return encodedReadyWindow(start);
        }

        @Override
        public LiveEvidence liveEvidence(Set<String> members, long start) throws IOException {
            liveEvidenceCalls.incrementAndGet();
            Runnable hook = beforeLiveEvidence;
            if (hook != null) {
                hook.run();
            }
            if (failure != null) {
                throw failure;
            }
            String encoded = encodedReadyWindow(start);
            return new LiveEvidence(generation, owners, Map.of("shop-a", encoded, "shop-b", encoded), leaseMillis);
        }
    }

    private static String encodedReadyWindow(long start) throws IOException {
        var evidence = new Evidence(
                Map.of(Count.OPPORTUNITIES, 4L, Count.MATCH, 4L),
                Map.of(20, 4L),
                Map.of(20, 4L),
                List.of(1L, 1L, 1L, 1L),
                List.of(1L, 1L, 1L, 1L)
        );
        var other = new Evidence(Map.of(), Map.of(), Map.of(), List.of(0L, 0L, 0L, 0L), List.of(0L, 0L, 0L, 0L));
        return ReadinessWindowCodec.encode(new Window(start, true, Map.of("quote", evidence, "_other", other)));
    }

    private static ReadinessWindowProperties redisProperties() {
        return new ReadinessWindowProperties(
                "test-deploy", "shop-a", ROSTER, Set.of("quote"),
                ReadinessWindowProperties.Backend.REDIS, null,
                Duration.ofMillis(WINDOW_MS), Duration.ofMillis(SETTLEMENT_MS), Duration.ofMillis(REFRESH_MS),
                5, 3, 95, 100, 0, 1_000_000
        );
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json) {
        return (Map<String, Object>) JSON.parseMap(json).get("distributed_readiness");
    }

    private static long number(Map<String, Object> report, String key) {
        return ((Number) report.get(key)).longValue();
    }

    private static ReadinessWindows primeToReady(MutableClock clock, StubRedisStore store) {
        var props = redisProperties();
        var recorder = new ComparisonWindows(props.window(), props.settlement(), clock, props.operations());
        var windows = new ReadinessWindows(props, recorder, store, clock, false);
        // Initial observation establishes generation and freshAfter = 10_700.
        clock.setMillis(10_700);
        windows.refresh();
        assertEquals("store_or_membership_changed", windows.latest().evidenceStatus());
        // Window 15_000..20_000 starts after freshAfter (10_700) and settles at 20_600.
        clock.setMillis(20_700);
        windows.refresh();
        assertEquals(CutoverReadiness.Decision.READY, windows.latest().result().decision());
        assertEquals("observed", windows.latest().evidenceStatus());
        return windows;
    }

    @Test
    void latestJsonRejectsCachedReadyImmediatelyWhenRedisFailsAndRequiresFreshWindowAfterRecovery() {
        var clock = new MutableClock(10_000);
        var store = new StubRedisStore();
        try (var windows = primeToReady(clock, store)) {
            int callsBefore = store.liveEvidenceCalls.get();
            var healthy = parse(windows.latestJson());
            assertEquals("READY", healthy.get("decision"));
            assertEquals("observed", healthy.get("evidence_status"));
            assertTrue(store.liveEvidenceCalls.get() > callsBefore);

            // Simulate Redis primary outage immediately after READY was cached (before refresh or expires).
            clock.advance(20);
            store.failure = new IOException("Connection reset by peer");
            var failed = parse(windows.latestJson());
            assertEquals("INCONCLUSIVE", failed.get("decision"));
            assertEquals("store_unavailable", failed.get("evidence_status"));
            assertEquals(CutoverReadiness.Decision.INCONCLUSIVE, windows.latest().result().decision());

            // Subsequent calls while INCONCLUSIVE do not hammer failed Redis.
            int callsAfterFailure = store.liveEvidenceCalls.get();
            var stillFailed = parse(windows.latestJson());
            assertEquals("INCONCLUSIVE", stillFailed.get("decision"));
            assertEquals("store_unavailable", stillFailed.get("evidence_status"));
            assertEquals(callsAfterFailure, store.liveEvidenceCalls.get());

            // Even if the same primary comes back during the same window, generation was cleared so
            // refresh must advance freshAfter and withhold READY until a new window starts after recovery.
            store.failure = null;
            clock.advance(200);
            windows.refresh();
            var afterReconnect = parse(windows.latestJson());
            assertEquals("INCONCLUSIVE", afterReconnect.get("decision"));
            assertEquals("store_or_membership_changed", afterReconnect.get("evidence_status"));
            assertTrue(number(afterReconnect, "fresh_after_ms") > 15_000);

            // Next refresh in the same window stays awaiting_fresh_window.
            clock.advance(200);
            windows.refresh();
            var awaiting = parse(windows.latestJson());
            assertEquals("INCONCLUSIVE", awaiting.get("decision"));
            assertEquals("awaiting_fresh_window", awaiting.get("evidence_status"));

            // Window 25_000..30_000 starts after freshAfter (20_920) and settles at 30_600 -> READY.
            clock.setMillis(30_700);
            windows.refresh();
            var recovered = parse(windows.latestJson());
            assertEquals("READY", recovered.get("decision"));
            assertEquals("observed", recovered.get("evidence_status"));
            assertEquals(25_000, number(recovered, "window_start_ms"));
        }
    }

    @Test
    void latestJsonDetectsGenerationAndMembershipChangesBeforeBackgroundRefresh() {
        var clock = new MutableClock(10_000);
        var store = new StubRedisStore();
        try (var windows = primeToReady(clock, store)) {
            clock.advance(30);
            store.generation = "ccc333:ddd444";
            var promoted = parse(windows.latestJson());
            assertEquals("INCONCLUSIVE", promoted.get("decision"));
            assertEquals("store_or_membership_changed", promoted.get("evidence_status"));
            assertEquals(20_730, number(promoted, "fresh_after_ms"));
        }

        clock.setMillis(10_000);
        store.generation = "aaa111:bbb222";
        store.owners = OWNERS_V1;
        try (var windows = primeToReady(clock, store)) {
            clock.advance(30);
            store.owners = Map.of("shop-a", OWNERS_V1.get("shop-a"));
            var missingMember = parse(windows.latestJson());
            assertEquals("INCONCLUSIVE", missingMember.get("decision"));
            assertEquals("membership_unavailable", missingMember.get("evidence_status"));
        }

        clock.setMillis(10_000);
        store.owners = OWNERS_V1;
        try (var windows = primeToReady(clock, store)) {
            clock.advance(30);
            store.owners = OWNERS_V2;
            var ownerChanged = parse(windows.latestJson());
            assertEquals("INCONCLUSIVE", ownerChanged.get("decision"));
            assertEquals("store_or_membership_changed", ownerChanged.get("evidence_status"));
        }
    }

    @Test
    void slowLiveEvidenceThatCrossesWindowRolloverReturnsExpiredInconclusive() {
        var clock = new MutableClock(10_000);
        var store = new StubRedisStore();
        try (var windows = primeToReady(clock, store)) {
            // Advance clock past window 15_000's expiry (25_600) while liveEvidence is executing.
            store.beforeLiveEvidence = () -> clock.setMillis(25_600);
            var rolledOver = parse(windows.latestJson());
            assertEquals("INCONCLUSIVE", rolledOver.get("decision"));
            assertEquals("expired", rolledOver.get("evidence_status"));
        }
    }

    @Test
    void staleOutOfOrderLiveEvidenceCannotResurrectReadyAfterNewerFailure() throws Exception {
        var clock = new MutableClock(10_000);
        var store = new StubRedisStore();
        try (var windows = primeToReady(clock, store)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            store.beforeLiveEvidence = () -> {
                store.beforeLiveEvidence = null;
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            };
            var executor = Executors.newSingleThreadExecutor();
            try {
                // Thread 1 starts an observation before the failure and blocks inside liveEvidence.
                var staleCall = executor.submit(windows::latestJson);
                assertTrue(entered.await(5, TimeUnit.SECONDS));

                // Thread 2 observes a newer Redis failure and marks store_unavailable.
                clock.advance(10);
                store.failure = new IOException("primary killed");
                var failed = parse(windows.latestJson());
                assertEquals("INCONCLUSIVE", failed.get("decision"));
                assertEquals("store_unavailable", failed.get("evidence_status"));

                // Now let Thread 1 finish with its pre-failure evidence; it must not resurrect READY.
                store.failure = null;
                release.countDown();
                var staleResult = parse(staleCall.get(5, TimeUnit.SECONDS));
                assertEquals("INCONCLUSIVE", staleResult.get("decision"));
                assertEquals(CutoverReadiness.Decision.INCONCLUSIVE, windows.latest().result().decision());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void memoryBackendLatestJsonDoesNotCallLiveEvidence() {
        var clock = new MutableClock(10_000);
        var props = new ReadinessWindowProperties(
                "local-deploy", "shop-a", Set.of("shop-a"), Set.of("quote"),
                ReadinessWindowProperties.Backend.MEMORY, null,
                Duration.ofMillis(WINDOW_MS), Duration.ofMillis(SETTLEMENT_MS), Duration.ofMillis(REFRESH_MS),
                5, 3, 95, 100, 0, 1_000_000
        );
        var store = new StubRedisStore();
        var recorder = new ComparisonWindows(props.window(), props.settlement(), clock, props.operations());
        try (var windows = new ReadinessWindows(props, recorder, store, clock, false)) {
            clock.setMillis(20_700);
            windows.refresh();
            int callsAfterRefresh = store.liveEvidenceCalls.get();
            windows.latestJson();
            assertEquals(callsAfterRefresh, store.liveEvidenceCalls.get());
        }
    }

    private static ReadinessWindows windows(StubRedisStore store, boolean startWorker) {
        var clock = new MutableClock(100_000);
        return new ReadinessWindows(redisProperties(), new ComparisonWindows(Duration.ofMillis(WINDOW_MS),
                Duration.ofMillis(SETTLEMENT_MS), clock, Set.of("quote")), store, clock, startWorker);
    }

    @Test
    void closeReleasesTheLeaseOnceAfterTheRefreshInProgressAndStopsRenewing() throws Exception {
        var store = new StubRedisStore();
        store.renewing = new CountDownLatch(1);
        store.unblock = new CountDownLatch(1);
        var windows = windows(store, true);
        assertTrue(store.renewing.await(4, TimeUnit.SECONDS));
        var close = CompletableFuture.runAsync(windows::close);
        Thread.sleep(50);
        assertEquals(0, store.releases.get());
        store.unblock.countDown();
        close.get(4, TimeUnit.SECONDS);
        assertEquals(1, store.releases.get());
        int renewals = store.renewals.get();
        windows.refresh();
        windows.close();
        assertEquals(renewals, store.renewals.get());
        assertEquals(1, store.releases.get());
    }

    @Test
    void closeIsBoundedWhileTheStoreIsUnavailable() throws Exception {
        var blocked = new StubRedisStore();
        blocked.renewing = new CountDownLatch(1);
        blocked.unblock = new CountDownLatch(1);
        var waiting = windows(blocked, true);
        assertTrue(blocked.renewing.await(4, TimeUnit.SECONDS));
        assertTimeoutPreemptively(Duration.ofMillis(ReadinessWindows.RELEASE_TIMEOUT_MILLIS + 2_000), waiting::close);
        assertEquals(0, blocked.releases.get());

        var failing = new StubRedisStore();
        failing.failure = new IOException("Redis unavailable");
        assertTimeoutPreemptively(Duration.ofSeconds(2), windows(failing, false)::close);
        assertEquals(1, failing.releases.get());
    }

    @Test
    void lifecycleReleasesBeforeTheRedisClientStopsAndResumesOnRestart() {
        var store = new StubRedisStore();
        try (var windows = windows(store, false)) {
            var lifecycle = new ReadinessWindowAutoConfiguration.LeaseLifecycle(windows);
            assertTrue(lifecycle.getPhase() > 0);
            lifecycle.start();
            windows.refresh();
            assertEquals(1, store.renewals.get());
            lifecycle.stop();
            assertEquals(1, store.releases.get());
            windows.refresh();
            assertEquals(1, store.renewals.get());
            lifecycle.start();
            windows.refresh();
            assertEquals(2, store.renewals.get());
        }
        assertEquals(2, store.releases.get());
    }
}
