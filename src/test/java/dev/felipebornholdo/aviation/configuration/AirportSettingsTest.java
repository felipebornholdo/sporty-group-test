package dev.felipebornholdo.aviation.configuration;

import java.io.IOException;
import java.time.Duration;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AirportSettingsTest {
    private AirportSettings bind(String key, String value) throws IOException {
        var properties = new Properties();
        try (var defaults = getClass().getResourceAsStream("/application.properties")) {
            properties.load(defaults);
        }
        properties.setProperty("airport." + key, value);
        return new Binder(new MapConfigurationPropertySource(properties))
                .bind("airport", AirportSettings.class).get();
    }

    @ParameterizedTest
    @CsvSource({
            "soft-ttl,0s", "hard-ttl,-1s", "negative-ttl,0s", "cooldown,0s",
            "spacing,0ms", "rate-limit-fallback,0s", "connect-timeout,0ms", "read-timeout,-1ms",
            "cache-size,0", "negative-size,0", "queue-size,0", "workers,0",
            "max-response-bytes,0", "max-response-bytes,2147483647", "soft-ttl,24h", "hard-ttl,30m"
    })
    void rejectsInvalidSettingsDuringBinding(String key, String value) {
        assertThatThrownBy(() -> bind(key, value)).rootCause()
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("airport." + key);
    }

    @ParameterizedTest
    @CsvSource({"read-timeout,4650ms", "read-timeout,5s", "connect-timeout,2950ms"})
    void reservesTimeForResponseAndAdmission(String key, String value) {
        assertThatThrownBy(() -> bind(key, value)).rootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("airport.connect-timeout + airport.read-timeout")
                .hasMessageContaining("4950 ms");
    }

    @Test
    void acceptsAnAttemptThatFitsEvenIfARetryWouldNot() throws IOException {
        assertThat(bind("read-timeout", "4s").readTimeout()).isEqualTo(Duration.ofSeconds(4));
    }
}
