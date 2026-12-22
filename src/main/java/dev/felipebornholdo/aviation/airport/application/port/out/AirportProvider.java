package dev.felipebornholdo.aviation.airport.application.port.out;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;

import java.util.Optional;

@FunctionalInterface
public interface AirportProvider {
    /** Only a confirmed miss is empty. Infrastructure failures are thrown. */
    Optional<Airport> findByIcao(IcaoCode code, Deadline deadline);
}
