package dev.felipebornholdo.aviation.airport.adapter.out.resilience;

import dev.felipebornholdo.aviation.airport.adapter.out.RefreshableAirportProvider;
import dev.felipebornholdo.aviation.airport.adapter.out.aviationweather.AviationWeatherClient;
import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure.Kind;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

public final class AviationWeatherAdapter implements RefreshableAirportProvider {
    private enum Attempt { LOOKUP, RETRY, REFRESH }

    private static final Logger log = LoggerFactory.getLogger(AviationWeatherAdapter.class);
    private final AviationWeatherClient client;
    private final CircuitBreaker breaker;
    private final ProviderRateLimiter gate;
    private final Semaphore slots;
    private final MeterRegistry metrics;

    public AviationWeatherAdapter(AviationWeatherClient client, CircuitBreaker breaker, ProviderRateLimiter gate,
            Semaphore slots, MeterRegistry metrics) {
        this.client = client;
        this.breaker = breaker;
        this.gate = gate;
        this.slots = slots;
        this.metrics = metrics;
    }

    @Override
    public Optional<Airport> findByIcao(IcaoCode code, Deadline deadline) {
        try {
            return attempt(code, deadline, Attempt.LOOKUP);
        } catch (ProviderFailure failure) {
            if (!failure.retryable()) throw failure;
            Duration delay = Duration.ofMillis(100 + ThreadLocalRandom.current().nextInt(101));
            if (failure.retryAfter().compareTo(delay) > 0) delay = failure.retryAfter();
            if (!gate.fits(deadline, delay)) throw failure;
            try {
                Thread.sleep(delay);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ProviderFailure(Kind.REJECTED);
            }
            return attempt(code, deadline, Attempt.RETRY);
        }
    }

    @Override
    public Optional<Airport> refresh(IcaoCode code, Deadline deadline) {
        return attempt(code, deadline, Attempt.REFRESH);
    }

    /** Advisory only. The task must still acquire all permissions at dispatch. */
    @Override
    public boolean canRefresh() {
        return gate.canRefresh() && slots.availablePermits() > 0 && circuitReady();
    }

    private boolean circuitReady() {
        if (breaker.getState() == CircuitBreaker.State.CLOSED) return true;
        // Permission checks drive the on-demand OPEN -> HALF_OPEN transition.
        // Return the probe immediately so an unstarted task cannot hold it.
        if (!breaker.tryAcquirePermission()) return false;
        breaker.releasePermission();
        return true;
    }

    private Optional<Airport> attempt(IcaoCode code, Deadline deadline, Attempt attempt) {
        boolean refresh = attempt == Attempt.REFRESH;
        if (!circuitReady()) throw rejected(code, refresh, "CIRCUIT");
        if (!gate.acquire(deadline, refresh)) {
            throw rejected(code, refresh, gate.fits(deadline, Duration.ZERO) ? "RATE_LIMITER" : "BUDGET");
        }
        if (!slots.tryAcquire()) throw rejected(code, refresh, "CAPACITY");
        try {
            if (!gate.fits(deadline, Duration.ZERO)) throw rejected(code, refresh, "BUDGET");
            if (gate.isPaused()) throw rejected(code, refresh, "RATE_LIMITER");
            if (!breaker.tryAcquirePermission()) throw rejected(code, refresh, "CIRCUIT");
            return fetch(code, deadline, attempt);
        } finally {
            slots.release();
        }
    }

    private ProviderFailure rejected(IcaoCode code, boolean refresh, String reason) {
        // A skipped background refresh is normal when a foreground request holds the permit.
        var event = refresh ? log.atDebug() : log.atInfo();
        event.addKeyValue("icao", code.value()).addKeyValue("reason", reason)
                .addKeyValue("circuitState", breaker.getState().name())
                .addKeyValue("nextPermitInMs", gate.nextPermitInMillis())
                .log("Airport lookup rejected before dispatch");
        return new ProviderFailure(Kind.REJECTED);
    }

    private Optional<Airport> fetch(IcaoCode code, Deadline deadline, Attempt attempt) {
        boolean retry = attempt == Attempt.RETRY;
        long start = System.nanoTime();
        if (retry) metrics.counter("airport.retries").increment();
        String outcome = "success";
        try {
            var airport = client.fetch(code, deadline);
            if (!deadline.remainingForWork().isPositive()) throw new ProviderFailure(Kind.TIMEOUT);
            breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            return airport;
        } catch (ProviderFailure failure) {
            outcome = failure.kind().name();
            if (failure.kind() == Kind.RATE_LIMITED) gate.pause(failure.retryAfter());
            // Ignored outcomes also return the probe when the circuit is half-open.
            switch (failure.kind()) {
                case REJECTED, RATE_LIMITED, INVALID_RECORD -> breaker.releasePermission();
                case TRANSIENT, TIMEOUT, UNAVAILABLE, BAD_RESPONSE ->
                        breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, failure);
            }
            log.atWarn().addKeyValue("icao", code.value()).addKeyValue("outcome", outcome)
                    .addKeyValue("refresh", attempt == Attempt.REFRESH).addKeyValue("circuitState", breaker.getState().name())
                    .addKeyValue("nextPermitInMs", gate.nextPermitInMillis())
                    .addKeyValue("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                    .addKeyValue("attempt", retry ? 2 : 1).log("Airport provider attempt failed");
            throw failure;
        } catch (RuntimeException unexpected) {
            outcome = "internal";
            breaker.releasePermission();
            log.atError().addKeyValue("errorType", unexpected.getClass().getSimpleName())
                    .log("Unexpected airport lookup failure");
            throw unexpected;
        } finally {
            metrics.timer("airport.provider", "outcome", outcome)
                    .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }
}
