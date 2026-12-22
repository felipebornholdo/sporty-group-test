package dev.felipebornholdo.aviation.airport.domain;

public final class InvalidIcaoCodeException extends IllegalArgumentException {
    public InvalidIcaoCodeException() {
        super("Expected four ASCII letters");
    }
}
