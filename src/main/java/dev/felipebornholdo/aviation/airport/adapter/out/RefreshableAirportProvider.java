package dev.felipebornholdo.aviation.airport.adapter.out;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.port.out.AirportProvider;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;

import java.util.Optional;

/** The cache can also request a single, non-queueing attempt. */
public interface RefreshableAirportProvider extends AirportProvider {
    boolean canRefresh();
    Optional<Airport> refresh(IcaoCode code, Deadline deadline);
}
