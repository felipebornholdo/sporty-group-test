package dev.felipebornholdo.aviation.airport.application.exception;

import java.time.Duration;

/** Only safe classifications cross the provider boundary. */
public final class ProviderFailure extends RuntimeException {
    public enum Kind { TRANSIENT, TIMEOUT, RATE_LIMITED, INVALID_RECORD, BAD_RESPONSE, UNAVAILABLE, REJECTED }

    private final Kind kind;
    private final Duration retryAfter;

    public ProviderFailure(Kind kind) {
        this(kind, Duration.ZERO);
    }

    public ProviderFailure(Kind kind, Duration retryAfter) {
        super(kind.name());
        this.kind = kind;
        this.retryAfter = retryAfter == null ? Duration.ZERO : retryAfter;
    }

    public Kind kind() {
        return kind;
    }

    public Duration retryAfter() {
        return retryAfter;
    }

    public boolean retryable() {
        return kind == Kind.TRANSIENT || kind == Kind.TIMEOUT;
    }
}
