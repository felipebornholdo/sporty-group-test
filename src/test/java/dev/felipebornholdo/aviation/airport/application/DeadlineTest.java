package dev.felipebornholdo.aviation.airport.application;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DeadlineTest {
    @Test
    void remainingTimeNeverResetsOrBecomesNegativeEvenAcrossClockWrap() {
        var clock = new AtomicLong(Long.MAX_VALUE - 100);
        var deadline = new Deadline(Duration.ofSeconds(5), clock::get);
        assertThat(deadline.remainingForWork()).isEqualTo(Duration.ofMillis(4950));
        clock.addAndGet(Duration.ofSeconds(3).toNanos());
        assertThat(deadline.remaining()).isEqualTo(Duration.ofSeconds(2));
        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(deadline.expired()).isTrue();
        clock.incrementAndGet();
        assertThat(deadline.remaining()).isZero();
        assertThat(deadline.remainingForWork()).isZero();
    }
}
