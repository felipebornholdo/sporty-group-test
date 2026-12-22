package dev.felipebornholdo.aviation.airport.adapter.out.aviationweather;

import java.time.Clock;
import java.util.Optional;

import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import dev.felipebornholdo.aviation.airport.domain.Location;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

final class AirportMapper {
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();
    private final Clock clock;

    AirportMapper(Clock clock) { this.clock = clock; }

    Optional<Airport> map(byte[] body, IcaoCode code) {
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (JacksonException malformed) {
            throw new ProviderFailure(ProviderFailure.Kind.BAD_RESPONSE);
        }
        if (root == null || !root.isArray()) throw new ProviderFailure(ProviderFailure.Kind.BAD_RESPONSE);
        if (root.isEmpty()) return Optional.empty();
        if (root.size() != 1 || !root.get(0).isObject()) {
            throw new ProviderFailure(ProviderFailure.Kind.BAD_RESPONSE);
        }

        JsonNode airport = root.get(0);
        if (!code.value().equals(required(airport, "icaoId"))) throw invalidRecord();
        var location = new Location(required(airport, "country"), optional(airport, "state"),
                coordinate(airport, "lat", 90), coordinate(airport, "lon", 180));
        return Optional.of(new Airport(code, optional(airport, "iataId"), required(airport, "name"),
                location, clock.instant()));
    }

    private static String required(JsonNode node, String field) {
        String value = optional(node, field);
        if (value == null || value.isBlank()) throw invalidRecord();
        return value;
    }

    private static String optional(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isString()) throw invalidRecord();
        String text = value.stringValue().trim();
        return text.isEmpty() ? null : text;
    }

    private static double coordinate(JsonNode node, String field, double limit) {
        JsonNode value = node.get(field);
        if (value == null || !(value.isNumber() || value.isString())) throw invalidRecord();
        double number;
        try {
            number = value.isNumber() ? value.doubleValue() : Double.parseDouble(value.stringValue().trim());
        } catch (NumberFormatException invalid) {
            throw invalidRecord();
        }
        if (!Double.isFinite(number) || number < -limit || number > limit) throw invalidRecord();
        return number;
    }

    private static ProviderFailure invalidRecord() {
        return new ProviderFailure(ProviderFailure.Kind.INVALID_RECORD);
    }
}
