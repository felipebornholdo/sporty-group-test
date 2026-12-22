package dev.felipebornholdo.aviation.airport.adapter.out.resilience;

import dev.felipebornholdo.aviation.airport.adapter.out.aviationweather.AviationWeatherClient;
import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class AviationWeatherAdapterTest {
    @Test
    void refreshEligibilityRespectsQuotaAndCanTriggerRecoveryWithoutHoldingAProbe() {
        var metrics = new SimpleMeterRegistry();
        var nanos = new AtomicLong();
        var gate = new ProviderRateLimiter(metrics, Duration.ofMillis(700), 1,
                nanos::get, Duration.ofMillis(2300));
        var circuit = CircuitBreaker.ofDefaults("test");
        var adapter = new AviationWeatherAdapter(mock(AviationWeatherClient.class), circuit, gate,
                new Semaphore(1), metrics);

        assertThat(adapter.canRefresh()).isTrue();
        assertThat(gate.acquire(Deadline.after(Duration.ofSeconds(5)), false)).isTrue();
        assertThat(adapter.canRefresh()).isFalse();
        gate.pause(Duration.ofSeconds(60));
        nanos.set(Duration.ofMillis(700).toNanos());
        assertThat(adapter.canRefresh()).isFalse();
        nanos.set(Duration.ofSeconds(60).toNanos());
        assertThat(adapter.canRefresh()).isTrue();

        circuit.transitionToOpenState();
        assertThat(adapter.canRefresh()).isFalse();
        circuit.reset();
        circuit.transitionToOpenStateFor(Duration.ofMillis(10));
        await().atMost(Duration.ofSeconds(2)).until(adapter::canRefresh);
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        for (int i = 0; i < circuit.getCircuitBreakerConfig().getPermittedNumberOfCallsInHalfOpenState(); i++) {
            assertThat(circuit.tryAcquirePermission()).isTrue();
        }
        assertThat(adapter.canRefresh()).isFalse();
    }

    @Test
    void refreshDoesNotRetryTransientFailuresOrConsumeAnotherPermit() {
        var metrics = new SimpleMeterRegistry();
        var gate = new ProviderRateLimiter(metrics, Duration.ofMillis(5), 1,
                System::nanoTime, Duration.ofMillis(2300));
        var client = mock(AviationWeatherClient.class);
        var adapter = new AviationWeatherAdapter(client, CircuitBreaker.ofDefaults("test"), gate,
                new Semaphore(1), metrics);
        var code = new IcaoCode("KJFK");
        var deadline = Deadline.after(Duration.ofSeconds(5));
        when(client.fetch(code, deadline)).thenThrow(new ProviderFailure(ProviderFailure.Kind.TRANSIENT));

        assertThatThrownBy(() -> adapter.refresh(code, deadline))
                .isInstanceOf(ProviderFailure.class).hasMessage("TRANSIENT");
        verify(client, only()).fetch(code, deadline);
        assertThat(metrics.counter("airport.permits", "outcome", "allowed").count()).isOne();
    }

    @Test
    void pauseAfterAdmissionStopsDispatchAndReleasesCapacity() {
        var metrics = new SimpleMeterRegistry();
        var gate = new ProviderRateLimiter(metrics, Duration.ofMillis(700), 1,
                System::nanoTime, Duration.ofMillis(2300));
        var client = mock(AviationWeatherClient.class);
        var circuit = CircuitBreaker.ofDefaults("test");
        var slots = new Semaphore(1) {
            @Override public boolean tryAcquire() {
                // Simulate another exchange returning 429 just after this permit was granted.
                gate.pause(Duration.ofSeconds(60));
                return super.tryAcquire();
            }
        };
        var adapter = new AviationWeatherAdapter(client, circuit, gate, slots, metrics);

        assertThatThrownBy(() -> adapter.findByIcao(new IcaoCode("KJFK"), Deadline.after(Duration.ofSeconds(5))))
                .isInstanceOf(ProviderFailure.class).hasMessage("REJECTED");
        verifyNoInteractions(client);
        assertThat(slots.availablePermits()).isOne();
        assertThat(circuit.getMetrics().getNumberOfBufferedCalls()).isZero();
    }

    @Test
    void refreshAndForegroundShareCapacityAndLocalRejectionDoesNotAffectCircuit() throws Exception {
        try (var flights = Executors.newVirtualThreadPerTaskExecutor()) {
            var metrics = new SimpleMeterRegistry();
            var nanos = new AtomicLong();
            var gate = new ProviderRateLimiter(metrics, Duration.ofMillis(700), 1,
                    nanos::get, Duration.ofMillis(2300));
            var client = mock(AviationWeatherClient.class);
            var circuit = CircuitBreaker.ofDefaults("test");
            var slots = new Semaphore(1);
            var adapter = new AviationWeatherAdapter(client, circuit, gate, slots, metrics);
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var deadline = Deadline.after(Duration.ofSeconds(5));
            var first = new IcaoCode("KJFK");
            var second = new IcaoCode("SBGR");
            when(client.fetch(first, deadline)).thenAnswer(invocation -> {
                started.countDown();
                if (!release.await(2, TimeUnit.SECONDS)) throw new AssertionError("Transport not released");
                return Optional.empty();
            });

            var lookup = flights.submit(() -> adapter.findByIcao(first, deadline));
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                nanos.addAndGet(Duration.ofMillis(700).toNanos());
                assertThat(adapter.canRefresh()).isFalse();
                assertThatThrownBy(() -> adapter.refresh(second, deadline))
                        .isInstanceOf(ProviderFailure.class).hasMessage("REJECTED");
                verify(client, never()).fetch(second, deadline);
                assertThat(circuit.getMetrics().getNumberOfBufferedCalls()).isZero();
            } finally {
                release.countDown();
            }
            assertThat(lookup.get(2, TimeUnit.SECONDS)).isEmpty();
            assertThat(slots.availablePermits()).isOne();
            assertThat(circuit.getMetrics().getNumberOfSuccessfulCalls()).isOne();
        }
    }
}
