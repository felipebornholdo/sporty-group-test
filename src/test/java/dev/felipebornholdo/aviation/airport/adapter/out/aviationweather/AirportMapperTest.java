package dev.felipebornholdo.aviation.airport.adapter.out.aviationweather;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AirportMapperTest {
    private static final Instant NOW = Instant.parse("2026-12-19T14:30:00Z");
    private final AirportMapper mapper = new AirportMapper(Clock.fixed(NOW, ZoneOffset.UTC));
    private final IcaoCode code = new IcaoCode("KJFK");

    @Test
    void mapsNumbersAndTrimsFields() {
        var result = map("""
                [{"icaoId":"KJFK","iataId":"JFK", "name":" Kennedy ","country":"US", "state":"NY", "lat":40.6399,"lon":-73.7787}]
                """).orElseThrow();
        assertThat(result.icao()).isEqualTo(code);
        assertThat(result.iata()).isEqualTo("JFK");
        assertThat(result.name()).isEqualTo("Kennedy");
        assertThat(result.location().country()).isEqualTo("US");
        assertThat(result.location().state()).isEqualTo("NY");
        assertThat(result.location().latitude()).isEqualTo(40.6399);
        assertThat(result.location().longitude()).isEqualTo(-73.7787);
        assertThat(result.retrievedAt()).isEqualTo(NOW);
    }

    @Test
    void mapsTextCoordinatesAndMissingOptionalFields() {
        var result = map("""
                [{"icaoId":"KJFK", "name":"Kennedy", "country":"US", "lat":"40.6399", "lon":"-73.7787"}]
                """).orElseThrow();
        assertThat(result.iata()).isNull();
        assertThat(result.location().state()).isNull();
        assertThat(result.location().latitude()).isEqualTo(40.6399);
        assertThat(result.location().longitude()).isEqualTo(-73.7787);
    }

    @Test
    void onlyEmptyArrayIsConfirmedMissing() {
        assertThat(map("[]")).isEmpty();
        for (String bad : new String[] { "", "null", "{}", "[null]", "[{},{}]", "[", "[] true", "[{\"icaoId\":\"KLAX\"}]" }) {
            assertThatThrownBy(() -> map(bad)).as(bad).isInstanceOf(ProviderFailure.class);
        }
    }

    @Test
    void rejectsInvalidCoordinatesAndRequiredFields() {
        for (String lat : new String[] { "91", "\"NaN\"", "\"Infinity\"", "\"not a number\"", "null", "true" }) {
            String json = "[{\"icaoId\":\"KJFK\",\"name\":\"Kennedy\",\"country\":\"US\",\"lat\":" + lat + ",\"lon\":-73}]";
            assertThatThrownBy(() -> map(json)).as(lat).isInstanceOf(ProviderFailure.class).hasMessage("INVALID_RECORD");
        }
        assertThatThrownBy(() -> map("[{\"icaoId\":\"KJFK\",\"name\":\"  \",\"country\":\"US\",\"lat\":40,\"lon\":-73}]"))
                .isInstanceOf(ProviderFailure.class);
    }

    private java.util.Optional<dev.felipebornholdo.aviation.airport.domain.Airport> map(String json) {
        return mapper.map(json.getBytes(StandardCharsets.UTF_8), code);
    }
}
