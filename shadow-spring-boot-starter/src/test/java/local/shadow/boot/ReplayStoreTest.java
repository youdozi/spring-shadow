package local.shadow.boot;

import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static local.shadow.boot.ReplayStore.Admission.ACCEPTED;
import static local.shadow.boot.ReplayStore.Admission.DUPLICATE;
import static local.shadow.boot.ReplayStore.Admission.FULL;
import static org.assertj.core.api.Assertions.assertThat;

class ReplayStoreTest {
    private static final long MINUTE = Duration.ofMinutes(1).toNanos();
    private final AtomicLong clock = new AtomicLong();

    @Test
    void protectsActiveRequestsAndExpiresPreciselyOneMinuteAfterCompletion() {
        var store = new ReplayStore(1, clock::get);
        var id = UUID.randomUUID();
        assertThat(store.reserve(id)).isEqualTo(ACCEPTED);
        clock.set(MINUTE * 2);
        assertThat(store.reserve(id)).isEqualTo(DUPLICATE);
        assertThat(store.reserve(UUID.randomUUID())).isEqualTo(FULL);
        store.complete(id);

        clock.set(MINUTE * 3 - 1);
        assertThat(store.reserve(id)).isEqualTo(DUPLICATE);
        assertThat(store.reserve(UUID.randomUUID())).isEqualTo(FULL);
        assertThat(store.expired()).isZero();
        clock.incrementAndGet();
        assertThat(store.reserve(id)).isEqualTo(ACCEPTED);
        assertThat(store.size()).isOne();
        assertThat(store.peak()).isOne();
        assertThat(store.expired()).isOne();
        assertThat(store.duplicates()).isEqualTo(2);
        assertThat(store.full()).isEqualTo(2);
    }

    @Test
    void reclaimsInCompletionOrderWithoutEvictingLiveKeys() {
        var store = new ReplayStore(2, clock::get);
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var third = UUID.randomUUID();
        assertThat(store.reserve(first)).isEqualTo(ACCEPTED);
        assertThat(store.reserve(second)).isEqualTo(ACCEPTED);
        store.complete(second);
        clock.incrementAndGet();
        store.complete(first);

        clock.set(MINUTE);
        assertThat(store.size()).isOne();
        assertThat(store.reserve(first)).isEqualTo(DUPLICATE);
        assertThat(store.reserve(third)).isEqualTo(ACCEPTED);
        assertThat(store.reserve(second)).isEqualTo(FULL);
        clock.incrementAndGet();
        assertThat(store.reserve(second)).isEqualTo(ACCEPTED);
        assertThat(store.expired()).isEqualTo(2);
    }

    @Test
    void admitsOnlyOneConcurrentReservationForTheSameKey() throws Exception {
        var store = new ReplayStore(4, clock::get);
        var id = UUID.randomUUID();
        var ready = new CountDownLatch(16);
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<ReplayStore.Admission>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (int i = 0; i < 16; i++) {
                    results.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        return store.reserve(id);
                    }));
                }
                assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            var admissions = new ArrayList<ReplayStore.Admission>();
            for (var result : results) {
                admissions.add(result.get(2, TimeUnit.SECONDS));
            }
            assertThat(admissions).containsOnly(ACCEPTED, DUPLICATE);
            assertThat(admissions.stream().filter(ACCEPTED::equals).count()).isOne();
        }
        assertThat(store.size()).isOne();
        assertThat(store.duplicates()).isEqualTo(15);
    }
}
