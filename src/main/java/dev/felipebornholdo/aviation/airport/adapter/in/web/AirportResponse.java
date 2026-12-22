package dev.felipebornholdo.aviation.airport.adapter.in.web;

import dev.felipebornholdo.aviation.airport.domain.Airport;
import java.time.Instant;

public record AirportResponse(String icao, String iata, String name, LocationResponse location,
        Instant retrievedAt) {
    static AirportResponse from(Airport airport) {
        var location = airport.location();
        return new AirportResponse(airport.icao().value(), airport.iata(), airport.name(),
                new LocationResponse(location.country(), location.state(), location.latitude(), location.longitude()),
                airport.retrievedAt());
    }

    public record LocationResponse(String country, String state, double latitude, double longitude) { }
}
