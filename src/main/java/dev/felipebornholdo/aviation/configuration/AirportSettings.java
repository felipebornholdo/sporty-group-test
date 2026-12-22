package dev.felipebornholdo.aviation.configuration;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("airport")
public record AirportSettings(Duration softTtl, Duration hardTtl, Duration negativeTtl,
        Duration cooldown, int cacheSize, int negativeSize, Duration spacing, int queueSize,
        Duration rateLimitFallback, Duration connectTimeout, Duration readTimeout, int maxResponseBytes, int workers) {

    public AirportSettings {
        positive("soft-ttl", softTtl);
        positive("hard-ttl", hardTtl);
        positive("negative-ttl", negativeTtl);
        positive("cooldown", cooldown);
        positive("spacing", spacing);
        positive("rate-limit-fallback", rateLimitFallback);
        positive("connect-timeout", connectTimeout);
        positive("read-timeout", readTimeout);
        positive("cache-size", cacheSize);
        positive("negative-size", negativeSize);
        positive("queue-size", queueSize);
        positive("workers", workers);
        positive("max-response-bytes", maxResponseBytes);
        if (maxResponseBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("airport.max-response-bytes must allow one extra byte for overflow detection");
        }
        if (softTtl.compareTo(hardTtl) >= 0) {
            throw new IllegalArgumentException("airport.soft-ttl must be shorter than airport.hard-ttl");
        }
        Duration available = Deadline.REQUEST_BUDGET.minus(Deadline.RESPONSE_MARGIN);
        if (connectTimeout.compareTo(available.minus(readTimeout)) >= 0) {
            throw new IllegalArgumentException("airport.connect-timeout + airport.read-timeout must be less than "
                    + available.toMillis() + " ms");
        }
    }

    private static void positive(String key, Duration value) {
        if (value == null || !value.isPositive()) {
            throw new IllegalArgumentException("airport." + key + " must be positive");
        }
    }

    private static void positive(String key, int value) {
        if (value < 1) throw new IllegalArgumentException("airport." + key + " must be positive");
    }
}
