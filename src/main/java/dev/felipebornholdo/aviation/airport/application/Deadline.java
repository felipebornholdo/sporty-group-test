package dev.felipebornholdo.aviation.airport.application;

import java.time.Duration;
import java.util.function.LongSupplier;

/** A fixed point on the monotonic clock, independent of wall-clock adjustments. */
public final class Deadline {
    public static final Duration REQUEST_BUDGET = Duration.ofSeconds(5);
    public static final Duration RESPONSE_MARGIN = Duration.ofMillis(50);

    private final long endNanos;
    private final LongSupplier ticker;

    public static Deadline after(Duration budget) {
        return new Deadline(budget, System::nanoTime);
    }

    Deadline(Duration budget, LongSupplier ticker) {
        if (budget.isNegative()) {
            throw new IllegalArgumentException("Negative time budget");
        }
        this.ticker = ticker;
        this.endNanos = ticker.getAsLong() + budget.toNanos();
    }

    public Duration remaining() {
        return Duration.ofNanos(Math.max(0, endNanos - ticker.getAsLong()));
    }

    /** Leave the last 50 ms for MVC to dispatch the response. */
    public Duration remainingForWork() {
        Duration work = remaining().minus(RESPONSE_MARGIN);
        return work.isNegative() ? Duration.ZERO : work;
    }

    public boolean expired() {
        return endNanos - ticker.getAsLong() <= 0;
    }
}
