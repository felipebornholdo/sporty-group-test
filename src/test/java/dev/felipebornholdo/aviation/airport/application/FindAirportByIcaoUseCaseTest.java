package dev.felipebornholdo.aviation.airport.application;

import dev.felipebornholdo.aviation.airport.application.exception.AirportNotFoundException;
import dev.felipebornholdo.aviation.airport.application.exception.DeadlineExceededException;
import dev.felipebornholdo.aviation.airport.application.usecase.FindAirportByIcaoUseCase;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import dev.felipebornholdo.aviation.airport.domain.Location;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FindAirportByIcaoUseCaseTest {
    private final IcaoCode code = new IcaoCode("KJFK");
    private final Airport airport = new Airport(code, "JFK", "Kennedy",
            new Location("US", "NY", 40.64, -73.78), Instant.EPOCH);
    private final AtomicLong clock = new AtomicLong();
    private final Duration budget = Duration.ofSeconds(5);
    private final Deadline deadline = new Deadline(budget, clock::get);

    @Test
    void returnsAirportWhenLookupCompletesInTime() {
        var useCase = new FindAirportByIcaoUseCase((requested, remaining) -> {
            assertThat(requested).isEqualTo(code);
            assertThat(remaining).isSameAs(deadline);
            return Optional.of(airport);
        });
        assertThat(useCase.execute(code, deadline)).isSameAs(airport);
    }

    @Test
    void reportsConfirmedAbsence() {
        var useCase = new FindAirportByIcaoUseCase((requested, remaining) -> Optional.empty());
        assertThatThrownBy(() -> useCase.execute(code, deadline)).isInstanceOf(AirportNotFoundException.class);
    }

    @Test
    void rejectsExpiredRequestBeforeCallingProvider() {
        var unused = new FindAirportByIcaoUseCase((requested, remaining) -> {
            throw new AssertionError("Provider called after deadline");
        });
        clock.set(budget.toNanos());
        assertThatThrownBy(() -> unused.execute(code, deadline)).isInstanceOf(DeadlineExceededException.class);
    }

    @Test
    void rejectsLateAirportEvenIfTheProviderSucceeded() {
        var useCase = new FindAirportByIcaoUseCase((requested, remaining) -> {
            clock.set(budget.toNanos());
            return Optional.of(airport);
        });
        assertThatThrownBy(() -> useCase.execute(code, deadline)).isInstanceOf(DeadlineExceededException.class);
    }

    @Test
    void deadlineTakesPrecedenceOverLateFailure() {
        var useCase = new FindAirportByIcaoUseCase((requested, remaining) -> {
            clock.set(budget.toNanos());
            throw new IllegalStateException();
        });
        assertThatThrownBy(() -> useCase.execute(code, deadline)).isInstanceOf(DeadlineExceededException.class);
    }
}
