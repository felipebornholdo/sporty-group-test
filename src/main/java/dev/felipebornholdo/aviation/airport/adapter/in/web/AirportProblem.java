package dev.felipebornholdo.aviation.airport.adapter.in.web;

import org.springframework.http.HttpStatus;

enum AirportProblem {
    INVALID_ICAO_CODE(HttpStatus.BAD_REQUEST, "Invalid ICAO code",
            "The ICAO code must contain exactly four ASCII letters."),
    AIRPORT_NOT_FOUND(HttpStatus.NOT_FOUND, "Airport not found",
            "No airport was found for this ICAO code."),
    SERVICE_TEMPORARILY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Service temporarily unavailable",
            "The service is temporarily unavailable. Please try again later."),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error",
            "An unexpected application error occurred.");

    final HttpStatus status;
    final String title;
    final String detail;

    AirportProblem(HttpStatus status, String title, String detail) {
        this.status = status;
        this.title = title;
        this.detail = detail;
    }
}
