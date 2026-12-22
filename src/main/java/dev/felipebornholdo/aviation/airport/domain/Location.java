package dev.felipebornholdo.aviation.airport.domain;

public record Location(String country, String state, double latitude, double longitude) {
    public Location {
        if (country == null || country.isBlank()
                || !Double.isFinite(latitude) || Math.abs(latitude) > 90
                || !Double.isFinite(longitude) || Math.abs(longitude) > 180) {
            throw new IllegalArgumentException("Invalid airport location");
        }
    }
}
