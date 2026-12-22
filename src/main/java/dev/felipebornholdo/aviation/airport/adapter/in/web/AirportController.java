package dev.felipebornholdo.aviation.airport.adapter.in.web;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.usecase.FindAirportByIcaoUseCase;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AirportController {
    private final FindAirportByIcaoUseCase findAirport;

    public AirportController(FindAirportByIcaoUseCase findAirport) {
        this.findAirport = findAirport;
    }

    @GetMapping("/api/v1/airports/{icao}")
    public AirportResponse findByIcao(@PathVariable String icao,
            @RequestAttribute(AirportRequestFilter.DEADLINE) Deadline deadline) {
        return AirportResponse.from(
                findAirport.execute(new IcaoCode(icao), deadline)
        );
    }
}
