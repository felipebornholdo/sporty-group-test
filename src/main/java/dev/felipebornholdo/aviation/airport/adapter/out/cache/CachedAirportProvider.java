package dev.felipebornholdo.aviation.airport.adapter.out.cache;

import dev.felipebornholdo.aviation.airport.adapter.out.RefreshableAirportProvider;
import dev.felipebornholdo.aviation.airport.adapter.out.cache.AirportCache.Status;
import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure.Kind;
import dev.felipebornholdo.aviation.airport.application.port.out.AirportProvider;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.MDC;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Coordinates foreground lookups and background refreshes under one reservation per ICAO. */
public final class CachedAirportProvider implements AirportProvider {
    private final RefreshableAirportProvider source;
    private final AirportCache cache;
    private final MeterRegistry metrics;
    private final Executor executor;
    private final ConcurrentHashMap<IcaoCode, InFlightLookup> flights = new ConcurrentHashMap<>();

    public CachedAirportProvider(RefreshableAirportProvider source, AirportCache cache,
            MeterRegistry metrics, Executor executor) {
        this.source = Objects.requireNonNull(source);
        this.cache = Objects.requireNonNull(cache);
        this.metrics = Objects.requireNonNull(metrics);
        this.executor = Objects.requireNonNull(executor);
    }

    @Override
    public Optional<Airport> findByIcao(IcaoCode code, Deadline deadline) {
        var decision = new LookupDecision();
        var flight = flights.compute(code, (key, current) -> decision.select(key, current, deadline));

        count("lookup", decision.read.status().name().toLowerCase(Locale.ROOT));
        if (decision.toStart != null) {
            launch(code, decision.toStart);
        }
        if (decision.read.status() != Status.MISS) {
            return decision.read.value();
        }
        if (flight == null) {
            throw new ProviderFailure(Kind.UNAVAILABLE);
        }
        if (decision.toStart == null && flight.initiatorId != null && MDC.get("lookupId") != null) {
            MDC.put("lookupId", flight.initiatorId);
        }
        return flight.await(deadline);
    }

    // Only the caller that reserved the key launches work, outside compute.
    private final class LookupDecision {
        private AirportCache.Read read;
        private InFlightLookup toStart;

        InFlightLookup select(IcaoCode code, InFlightLookup current, Deadline deadline) {
            read = cache.read(code);
            if (current != null || !read.needsLoad() || cache.isCoolingDown(code)) return current;

            if (read.status() == Status.STALE) {
                if (!source.canRefresh()) return null;
                toStart = InFlightLookup.refresh();
            } else {
                toStart = InFlightLookup.foreground(deadline);
            }
            return toStart;
        }
    }

    private void launch(IcaoCode code, InFlightLookup flight) {
        try {
            executor.execute(() -> {
                try (var context = MDC.putCloseable("correlationId", flight.initiatorId);
                     var lookup = MDC.putCloseable("lookupId", flight.initiatorId)) {
                    load(code, flight);
                }
            });
        } catch (RejectedExecutionException rejected) {
            fail(code, flight, new ProviderFailure(Kind.REJECTED));
        }
    }

    private void load(IcaoCode code, InFlightLookup flight) {
        Optional<Airport> result;
        try {
            result = flight.load(source, code);
        } catch (RuntimeException | Error failure) {
            fail(code, flight, failure);
            if (failure instanceof Error error) throw error;
            return;
        }
        release(code, flight, () -> cache.store(code, result));
        if (flight.isRefresh()) count("refresh", result.isPresent() ? "success" : "absent");
        flight.complete(result);
    }

    private void fail(IcaoCode code, InFlightLookup flight, Throwable error) {
        Throwable failure = flight.expired() ? new ProviderFailure(Kind.TIMEOUT) : error;
        boolean rejected = failure instanceof ProviderFailure provider && provider.kind() == Kind.REJECTED;
        release(code, flight, () -> {
            if (flight.isRefresh() && !rejected) cache.startCooldown(code);
        });
        if (flight.isRefresh()) count("refresh", rejected ? "rejected" : "failure");
        flight.fail(failure);
    }

    // Publish the cache change and release the key atomically, before waking callers.
    private void release(IcaoCode code, InFlightLookup flight, Runnable updateCache) {
        flights.compute(code, (key, current) -> {
            if (current != flight) return current;
            updateCache.run();
            return null;
        });
    }

    private void count(String operation, String outcome) {
        metrics.counter("airport.cache." + operation, "outcome", outcome).increment();
    }
}
