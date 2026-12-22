package dev.felipebornholdo.aviation.airport.adapter.out.resilience;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ProviderRateLimiterTest {
    private final AtomicLong nanos = new AtomicLong();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final ProviderRateLimiter gate = limiter(1);

    private ProviderRateLimiter limiter(int capacity) {
        return new ProviderRateLimiter(metrics, Duration.ofMillis(700), capacity,
                nanos::get, Duration.ofMillis(2300));
    }

    private static Deadline deadline() {
        return Deadline.after(Duration.ofSeconds(5));
    }

    private static FutureTask<Boolean> enqueue(ProviderRateLimiter limiter) {
        var task = new FutureTask<>(() -> limiter.acquire(deadline(), false));
        var thread = Thread.startVirtualThread(task);
        awaitWaiting(thread);
        return task;
    }

    private static void awaitWaiting(Thread thread) {
        await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(1))
                .until(() -> thread.getState() == Thread.State.TIMED_WAITING);
    }

    // Moving the fake clock does not itself wake threads waiting on the real clock.
    private void advance(ProviderRateLimiter limiter, long millis) {
        synchronized (limiter) {
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
            limiter.notifyAll();
        }
    }

    @Test
    void onlyForegroundMayWaitAndQueueCapacityIsBounded() throws Exception {
        assertThat(gate.acquire(deadline(), false)).isTrue();
        assertThat(gate.acquire(deadline(), true)).isFalse();
        var queued = enqueue(gate);
        assertThat(gate.acquire(deadline(), false)).isFalse();
        advance(gate, 700);
        assertThat(queued.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(gate.nextPermitInMillis()).isEqualTo(700);
    }

    @Test
    void interruptionRestoresFlagAndFreesPositionWithoutUsingAnotherPermit() throws Exception {
        assertThat(gate.acquire(deadline(), false)).isTrue();
        var task = new FutureTask<>(() -> !gate.acquire(deadline(), false) && Thread.currentThread().isInterrupted());
        var thread = Thread.startVirtualThread(task);
        awaitWaiting(thread);
        thread.interrupt();
        assertThat(task.get(1, TimeUnit.SECONDS)).isTrue();
        var replacement = enqueue(gate);
        advance(gate, 700);
        assertThat(replacement.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(metrics.counter("airport.permits", "outcome", "allowed").count()).isEqualTo(2);
    }

    @Test
    void eightDistinctMissesAdmitFourInFifoOrderWithinFiveSeconds() throws Exception {
        var limiter = limiter(7);
        assertThat(limiter.acquire(deadline(), false)).isTrue();
        var second = enqueue(limiter);
        var third = enqueue(limiter);
        var fourth = enqueue(limiter);
        for (int i = 5; i <= 8; i++) assertThat(limiter.acquire(deadline(), false)).isFalse();

        advance(limiter, 700);
        assertThat(second.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(third.isDone()).isFalse();
        advance(limiter, 700);
        assertThat(third.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(fourth.isDone()).isFalse();
        advance(limiter, 700);
        assertThat(fourth.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(metrics.counter("airport.permits", "outcome", "rejected").count()).isEqualTo(4);
    }

    @Test
    void reservesConnectionReadAndDispatchTimeEvenWithAnEmptyQueue() {
        assertThat(gate.acquire(Deadline.after(Duration.ofMillis(2349)), false)).isFalse();
        assertThat(gate.acquire(deadline(), false)).isTrue();
        assertThat(gate.acquire(Deadline.after(Duration.ofMillis(3000)), false)).isFalse();
    }

    @Test
    void pauseWakesAllWaitersAndRejectsWorkThatNoLongerFits() throws Exception {
        var limiter = limiter(7);
        assertThat(limiter.acquire(deadline(), false)).isTrue();
        var first = enqueue(limiter);
        var second = enqueue(limiter);
        limiter.pause(Duration.ofSeconds(20));
        limiter.pause(Duration.ofSeconds(10));
        assertThat(first.get(1, TimeUnit.SECONDS)).isFalse();
        assertThat(second.get(1, TimeUnit.SECONDS)).isFalse();
        assertThat(limiter.nextPermitInMillis()).isEqualTo(20_000);
        assertThat(limiter.acquire(deadline(), false)).isFalse();
        advance(limiter, 20_000);
        assertThat(limiter.canRefresh()).isTrue();
        assertThat(limiter.acquire(deadline(), false)).isTrue();
    }

    @Test
    void shortPauseKeepsEligibleWaiterAndPreservesSpacingAfterIdleTime() throws Exception {
        assertThat(gate.acquire(deadline(), false)).isTrue();
        var queued = enqueue(gate);
        gate.pause(Duration.ofMillis(1200));
        advance(gate, 700);
        assertThat(gate.isPaused()).isTrue();
        assertThat(gate.nextPermitInMillis()).isEqualTo(500);
        advance(gate, 500);
        assertThat(queued.get(1, TimeUnit.SECONDS)).isTrue();
        assertThat(gate.isPaused()).isFalse();
        assertThat(gate.nextPermitInMillis()).isEqualTo(700);
    }

    @Test
    void zeroRetryAfterDoesNotBypassSpacingOrExtendIt() {
        assertThat(gate.acquire(deadline(), false)).isTrue();
        gate.pause(Duration.ZERO);
        assertThat(gate.acquire(deadline(), true)).isFalse();
        advance(gate, 700);
        assertThat(gate.acquire(deadline(), true)).isTrue();
    }

    @Test
    void virtualThreadObtainsNextPermitWithoutExternalWakeup() throws Exception {
        var limiter = new ProviderRateLimiter(metrics, Duration.ofMillis(100), 1,
                System::nanoTime, Duration.ofMillis(2300));
        long start = System.nanoTime();
        assertThat(limiter.acquire(deadline(), false)).isTrue();
        var task = new FutureTask<>(() -> limiter.acquire(deadline(), false));
        Thread.startVirtualThread(task);
        assertThat(task.get(2, TimeUnit.SECONDS)).isTrue();
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(Duration.ofMillis(100).toNanos());
    }
}
