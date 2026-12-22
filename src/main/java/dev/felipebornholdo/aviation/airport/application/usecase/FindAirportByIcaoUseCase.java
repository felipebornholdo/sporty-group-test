package dev.felipebornholdo.aviation.airport.application.usecase;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.AirportNotFoundException;
import dev.felipebornholdo.aviation.airport.application.exception.DeadlineExceededException;
import dev.felipebornholdo.aviation.airport.application.port.out.AirportProvider;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;

public final class FindAirportByIcaoUseCase {
    private final AirportProvider provider;

    public FindAirportByIcaoUseCase(AirportProvider provider) {
        this.provider = provider;
    }

    public Airport execute(IcaoCode code, Deadline deadline) {
        checkDeadline(deadline);
        try {
            return provider.findByIcao(code, deadline)
                    .orElseThrow(AirportNotFoundException::new);
        } finally {
            checkDeadline(deadline);
        }
    }

    private static void checkDeadline(Deadline deadline) {
        if (deadline.expired()) {
            throw new DeadlineExceededException();
        }
    }
}
