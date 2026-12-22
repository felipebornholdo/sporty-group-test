package dev.felipebornholdo.aviation.airport.domain;

import java.util.Locale;
import java.util.regex.Pattern;

public record IcaoCode(String value) {
    private static final Pattern FORMAT = Pattern.compile("[a-zA-Z]{4}");

    public IcaoCode {
        if (value == null || !FORMAT.matcher(value).matches()) {
            throw new InvalidIcaoCodeException();
        }
        value = value.toUpperCase(Locale.ROOT);
    }
}
