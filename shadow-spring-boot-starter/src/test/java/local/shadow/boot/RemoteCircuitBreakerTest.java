package local.shadow.boot;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import local.shadow.RemoteTrace.Health;
import local.shadow.boot.RemoteCircuitBreaker.Settings;
import local.shadow.boot.RemoteCircuitBreaker.State;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RemoteCircuitBreakerTest {
    private final AtomicLong clock = new AtomicLong();
    private final RemoteCircuitBreaker breaker = new RemoteCircuitBreaker(
            new Settings(true, 2, Duration.ofNanos(10)), clock::get);

    @Test
    void validatesThresholdAndDuration() {
        assertThatThrownBy(() -> new Settings(true, 0, Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Settings(true, 1, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Settings(true, 1, Duration.ofNanos(-1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Settings(true, 1, Duration.ofSeconds(Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void opensAtThresholdAndReopensForFullIntervalAfterFailedProbe() {
        var stale = breaker.acquire();
        breaker.acquire().complete(Health.FAILURE);
        breaker.acquire().complete(Health.IGNORED);
        breaker.acquire().complete(Health.FAILURE);
        assertThat(breaker.state()).isEqualTo(State.OPEN);
        clock.set(9);
        assertThat(breaker.rejectAdmission()).isTrue();
        clock.set(10);
        assertThat(breaker.rejectAdmission()).isFalse();
        assertThat(breaker.state()).isEqualTo(State.OPEN);

        var probe = breaker.acquire();
        assertThat(breaker.state()).isEqualTo(State.HALF_OPEN);
        stale.complete(Health.SUCCESS);
        assertThat(breaker.acquire()).isNull();
        clock.set(12);
        probe.complete(Health.FAILURE);
        assertThat(breaker.state()).isEqualTo(State.OPEN);
        clock.set(21);
        assertThat(breaker.acquire()).isNull();
        clock.set(22);
        breaker.acquire().complete(Health.SUCCESS);
        assertThat(breaker.state()).isEqualTo(State.CLOSED);

        assertThat(breaker.blocked()).isEqualTo(3);
        assertThat(breaker.transitions(State.CLOSED, State.OPEN)).isOne();
        assertThat(breaker.transitions(State.OPEN, State.HALF_OPEN)).isEqualTo(2);
        assertThat(breaker.transitions(State.HALF_OPEN, State.OPEN)).isOne();
        assertThat(breaker.transitions(State.HALF_OPEN, State.CLOSED)).isOne();
    }

    @Test
    void admitsOneConcurrentProbeAndReleasesIgnoredAttemptExactlyOnce() throws Exception {
        breaker.acquire().complete(Health.FAILURE);
        breaker.acquire().complete(Health.SUCCESS);
        breaker.acquire().complete(Health.FAILURE);
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
        breaker.acquire().complete(Health.FAILURE);
        clock.set(10);

        int callers = 8;
        var start = new CountDownLatch(1);
        var attempted = new CountDownLatch(callers);
        var admissions = new AtomicInteger();
        try (var executor = Executors.newFixedThreadPool(callers)) {
            var calls = java.util.stream.IntStream.range(0, callers).mapToObj(index -> executor.submit(() -> {
                assertThat(start.await(2, TimeUnit.SECONDS)).isTrue();
                var permit = breaker.acquire();
                if (permit != null) {
                    admissions.incrementAndGet();
                }
                attempted.countDown();
                return permit;
            })).toList();
            start.countDown();
            assertThat(attempted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(admissions).hasValue(1);
            for (var call : calls) {
                var permit = call.get(2, TimeUnit.SECONDS);
                if (permit != null) {
                    permit.complete(Health.IGNORED);
                    var next = breaker.acquire();
                    assertThat(next).isNotNull();
                    permit.complete(Health.FAILURE);
                    assertThat(breaker.acquire()).isNull();
                    next.complete(Health.SUCCESS);
                }
            }
        }
        assertThat(breaker.state()).isEqualTo(State.CLOSED);
    }
}
