package dev.felipebornholdo.aviation.airport.adapter.out.resilience;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One FIFO for all airport codes. Waiting virtual threads hold no outbound I/O slot. */
public final class ProviderRateLimiter {
    private static final Duration MINIMUM_IO = Duration.ofMillis(1300);

    private final Duration attemptBudget;
    private final ArrayDeque<Thread> queue = new ArrayDeque<>();
    private final MeterRegistry metrics;
    private final LongSupplier ticker;
    private final long spacing;
    private final int capacity;
    private long next;
    private long pausedUntil;

    public ProviderRateLimiter(MeterRegistry metrics, Duration interval, int capacity,
            LongSupplier ticker, Duration attemptBudget) {
        if (!interval.isPositive() || capacity < 1) throw new IllegalArgumentException("Invalid rate limit");
        if (!attemptBudget.isPositive()) throw new IllegalArgumentException("Invalid attempt budget");
        this.attemptBudget = attemptBudget.compareTo(MINIMUM_IO) < 0 ? MINIMUM_IO : attemptBudget;
        this.metrics = metrics;
        this.ticker = ticker;
        this.spacing = interval.toNanos();
        this.capacity = capacity;
        this.next = ticker.getAsLong();
        this.pausedUntil = next;
    }

    synchronized boolean canRefresh() {
        return queue.isEmpty() && delayNanos(ticker.getAsLong()) == 0;
    }

    boolean fits(Deadline deadline, Duration wait) {
        return deadline.remainingForWork().minus(attemptBudget).compareTo(wait) >= 0;
    }

    boolean acquire(Deadline deadline, boolean refresh) {
        boolean allowed;
        try {
            allowed = reserve(deadline, refresh);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            allowed = false;
        }
        metrics.counter("airport.permits", "outcome", allowed ? "allowed" : "rejected").increment();
        return allowed;
    }

    private synchronized boolean reserve(Deadline deadline, boolean refresh) throws InterruptedException {
        var caller = Thread.currentThread();
        boolean queued = false;
        try {
            while (!caller.isInterrupted()) {
                long now = ticker.getAsLong();
                long delay = delayNanos(now);
                long budget = deadline.remainingForWork().minus(attemptBudget).toNanos();
                if (budget <= 0 || delay > budget) return false;

                boolean first = queue.isEmpty() || queue.getFirst() == caller;
                if (first && delay == 0) {
                    next = now + spacing;
                    return true;
                }
                if (!queued) {
                    // Each caller ahead needs one more interval after the next permit.
                    if (refresh || queue.size() >= capacity || queue.size() > (budget - delay) / spacing) {
                        return false;
                    }
                    queue.addLast(caller);
                    queued = true;
                }
                // Only the head needs a permit timer. Other callers wake on notification or expiry.
                TimeUnit.NANOSECONDS.timedWait(this, first ? delay : budget);
            }
            return false;
        } finally {
            if (queued) {
                queue.remove(caller);
                notifyAll();
            }
        }
    }

    private long delayNanos(long now) {
        return Math.max(0, Math.max(next - now, pausedUntil - now));
    }

    synchronized long nextPermitInMillis() {
        return TimeUnit.NANOSECONDS.toMillis(delayNanos(ticker.getAsLong()));
    }

    synchronized boolean isPaused() {
        return pausedUntil - ticker.getAsLong() > 0;
    }

    public synchronized void pause(Duration retryAfter) {
        if (!retryAfter.isPositive()) return;
        long nanos = retryAfter.compareTo(Duration.ofDays(365)) > 0
                ? Duration.ofDays(365).toNanos() : retryAfter.toNanos();
        long now = ticker.getAsLong();
        if (pausedUntil - now < nanos) {
            pausedUntil = now + nanos;
            notifyAll();
        }
    }
}
