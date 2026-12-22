package dev.felipebornholdo.aviation.airport.adapter.out.cache;

import dev.felipebornholdo.aviation.airport.adapter.out.RefreshableAirportProvider;
import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure.Kind;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import org.slf4j.MDC;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A shared lookup with a fixed deadline. Each caller can stop waiting independently.
 */
final class InFlightLookup {
    final String initiatorId = MDC.get("correlationId");
    private final CompletableFuture<Optional<Airport>> result = new CompletableFuture<>();
    private final Deadline deadline;
    private final boolean refresh;

    static InFlightLookup foreground(Deadline deadline) {
        return new InFlightLookup(deadline, false);
    }

    static InFlightLookup refresh() {
        return new InFlightLookup(Deadline.after(Deadline.REQUEST_BUDGET), true);
    }

    private InFlightLookup(Deadline deadline, boolean refresh) {
        this.deadline = deadline;
        this.refresh = refresh;
    }

    boolean isRefresh() {
        return refresh;
    }

    boolean expired() {
        return !deadline.remainingForWork().isPositive();
    }

    Optional<Airport> load(RefreshableAirportProvider source, IcaoCode code) {
        if (expired()) {
            throw new ProviderFailure(Kind.TIMEOUT);
        }
        var airport = refresh ? source.refresh(code, deadline) : source.findByIcao(code, deadline);
        if (expired()) {
            throw new ProviderFailure(Kind.TIMEOUT);
        }
        return airport;
    }

    void complete(Optional<Airport> airport) {
        result.complete(airport);
    }

    void fail(Throwable failure) {
        result.completeExceptionally(failure);
    }

    Optional<Airport> await(Deadline caller) {
        long wait = Math.min(caller.remainingForWork().toNanos(), deadline.remainingForWork().toNanos());
        if (wait == 0) throw new ProviderFailure(Kind.TIMEOUT);
        try {
            return result.get(wait, TimeUnit.NANOSECONDS);
        } catch (TimeoutException timeout) {
            throw new ProviderFailure(Kind.TIMEOUT);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ProviderFailure(Kind.REJECTED);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException cause)
                throw cause;
            if (failure.getCause() instanceof Error error)
                throw error;
            throw new IllegalStateException(failure.getCause());
        }
    }
}
