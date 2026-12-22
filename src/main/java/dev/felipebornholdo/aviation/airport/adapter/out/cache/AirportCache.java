package dev.felipebornholdo.aviation.airport.adapter.out.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/** Expiry and storage for one cached airport provider. */
public final class AirportCache {
    enum Status { FRESH, STALE, NEGATIVE, MISS }

    record Read(Status status, Optional<Airport> value) {
        boolean needsLoad() {
            return status == Status.MISS || status == Status.STALE;
        }
    }

    private record Entry(Airport airport, long writtenAt) {}

    private final long softNanos;
    private final Ticker ticker;
    private final Cache<IcaoCode, Entry> positive;
    private final Cache<IcaoCode, Boolean> negative;
    private final Cache<IcaoCode, Boolean> cooling;

    public AirportCache(Duration softTtl, Duration hardTtl, Duration negativeTtl, Duration cooldown,
            int maxSize, int negativeSize, Ticker ticker) {
        if (!softTtl.isPositive() || softTtl.compareTo(hardTtl) >= 0) {
            throw new IllegalArgumentException("Soft TTL must be positive and shorter than hard TTL");
        }
        if (!negativeTtl.isPositive() || !cooldown.isPositive() || maxSize <= 0 || negativeSize <= 0) {
            throw new IllegalArgumentException("Negative TTL, cooldown and cache capacities must be positive");
        }
        this.softNanos = softTtl.toNanos();
        this.ticker = Objects.requireNonNull(ticker);
        this.positive = Caffeine.newBuilder().maximumSize(maxSize).expireAfterWrite(hardTtl).ticker(ticker).build();
        this.negative = Caffeine.newBuilder().maximumSize(negativeSize).expireAfterWrite(negativeTtl).ticker(ticker).build();
        this.cooling = Caffeine.newBuilder().expireAfterWrite(cooldown).ticker(ticker).build();
    }

    Read read(IcaoCode code) {
        var entry = positive.getIfPresent(code);
        if (entry != null) {
            boolean stale = ticker.read() - entry.writtenAt() >= softNanos;
            return new Read(stale ? Status.STALE : Status.FRESH, Optional.of(entry.airport()));
        }
        var status = negative.getIfPresent(code) == null ? Status.MISS : Status.NEGATIVE;
        return new Read(status, Optional.empty());
    }

    void store(IcaoCode code, Optional<Airport> result) {
        if (result.isPresent()) {
            negative.invalidate(code);
            positive.put(code, new Entry(result.get(), ticker.read()));
        } else {
            positive.invalidate(code);
            negative.put(code, Boolean.TRUE);
        }
        cooling.invalidate(code);
    }

    boolean isCoolingDown(IcaoCode code) {
        return cooling.getIfPresent(code) != null;
    }

    void startCooldown(IcaoCode code) {
        cooling.put(code, Boolean.TRUE);
    }
}
