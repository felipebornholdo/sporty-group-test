package dev.felipebornholdo.aviation.airport.domain;

import java.time.Instant;
import java.util.Objects;

public record Airport(IcaoCode icao, String iata, String name, Location location, Instant retrievedAt) {
    public Airport {
        Objects.requireNonNull(icao);
        Objects.requireNonNull(location);
        Objects.requireNonNull(retrievedAt);
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Missing airport name");
        }
    }
}
