package dev.felipebornholdo.aviation.airport.adapter.out.aviationweather;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.util.Timeout;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure.Kind;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;

public final class AviationWeatherClient implements AutoCloseable {
    private final URI baseUri;
    private final ScheduledExecutorService timer;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final Duration rateLimitFallback;
    private final int maxBytes;
    private final Clock clock;
    private final AirportMapper mapper;
    private final CloseableHttpClient httpClient;

    public AviationWeatherClient(URI baseUri, Duration connectTimeout, Duration readTimeout, int maxBytes,
                                 Clock clock, ScheduledExecutorService timer, Duration rateLimitFallback) {
        this.rateLimitFallback = positive(rateLimitFallback);
        this.timer = Objects.requireNonNull(timer);
        this.baseUri = Objects.requireNonNull(baseUri);
        this.connectTimeout = positive(connectTimeout);
        this.readTimeout = positive(readTimeout);
        if (maxBytes < 1 || maxBytes == Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid response size limit");
        this.maxBytes = maxBytes;
        this.clock = Objects.requireNonNull(clock);
        this.mapper = new AirportMapper(clock);
        var connection = ConnectionConfig.custom()
                .setConnectTimeout(millis(connectTimeout), TimeUnit.MILLISECONDS)
                .setSocketTimeout(Timeout.ofMilliseconds(millis(readTimeout)))
                .build();
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(connection).build();
        this.httpClient = HttpClients.custom().setConnectionManager(manager)
                .setUserAgent("aviation-api/1.0")
                .disableCookieManagement().disableRedirectHandling().disableAutomaticRetries().build();
    }

    public Optional<Airport> fetch(IcaoCode code, Deadline deadline) {
        Objects.requireNonNull(code);
        Objects.requireNonNull(deadline);
        var uri = baseUri.resolve("/api/data/airport?ids=" + code.value() + "&format=json");
        var request = new HttpGet(uri);
        Duration remaining = deadline.remainingForWork();
        if (!remaining.isPositive()) throw new ProviderFailure(Kind.REJECTED);
        request.setConfig(RequestConfig.custom()
                .setConnectionRequestTimeout(millis(min(connectTimeout, remaining)), TimeUnit.MILLISECONDS)
                .setResponseTimeout(millis(min(readTimeout, remaining)), TimeUnit.MILLISECONDS)
                .setHardCancellationEnabled(true).build());
        // A trickling body can keep each individual read within its timeout.
        // Abort the native exchange when the remaining total budget runs out.
        var abort = timer.schedule(request::cancel, remaining.toNanos(), TimeUnit.NANOSECONDS);
        try {
            return httpClient.execute(request, response -> readResponse(request, response, code));
        } catch (IOException failure) {
            throw accessFailure(request, failure);
        } finally {
            abort.cancel(false);
        }
    }

    private Optional<Airport> readResponse(HttpGet request, ClassicHttpResponse response, IcaoCode code)
            throws IOException {
        int status = response.getCode();
        if (status == 204) return Optional.empty();

        // Cancel rejected responses before closing the exchange can drain an unbounded body.
        if (status != 200) {
            var retryAfter = response.getFirstHeader(HttpHeaders.RETRY_AFTER);
            request.cancel();
            throw statusFailure(status, retryAfter == null ? null : retryAfter.getValue());
        }
        var entity = response.getEntity();
        if (entity == null || entity.getContentLength() > maxBytes) {
            request.cancel();
            throw new ProviderFailure(Kind.BAD_RESPONSE);
        }
        // Content-Length can be absent. Read at most one byte beyond the limit.
        byte[] bytes = entity.getContent().readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            request.cancel();
            throw new ProviderFailure(Kind.BAD_RESPONSE);
        }
        return mapper.map(bytes, code);
    }

    private static ProviderFailure accessFailure(HttpGet request, IOException failure) {
        if (request.isCancelled()) return new ProviderFailure(Kind.TIMEOUT);
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectionRequestTimeoutException) return new ProviderFailure(Kind.REJECTED);
            if (cause instanceof SocketTimeoutException) return new ProviderFailure(Kind.TIMEOUT);
            if (cause instanceof SocketException || cause instanceof UnknownHostException) {
                return new ProviderFailure(Kind.TRANSIENT);
            }
        }
        return new ProviderFailure(Kind.UNAVAILABLE);
    }

    private ProviderFailure statusFailure(int status, String header) {
        Kind kind = switch (status) {
            case 429 -> Kind.RATE_LIMITED;
            case 502, 503, 504 -> Kind.TRANSIENT;
            default -> status >= 500 ? Kind.UNAVAILABLE : Kind.BAD_RESPONSE;
        };
        Duration fallback = kind == Kind.RATE_LIMITED ? rateLimitFallback : Duration.ZERO;
        return new ProviderFailure(kind, parseRetryAfter(header, fallback));
    }

    Duration parseRetryAfter(String value, Duration fallback) {
        if (value == null) return fallback;
        String text = value.trim();
        try {
            if (text.matches("[0-9]+")) return Duration.ofSeconds(Long.parseLong(text));
            var instant = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration delay = Duration.between(clock.instant(), instant);
            return delay.isNegative() ? Duration.ZERO : delay;
        } catch (DateTimeParseException | NumberFormatException | ArithmeticException e) {
            return fallback;
        }
    }

    private static Duration positive(Duration value) {
        Objects.requireNonNull(value);
        if (value.isZero() || value.isNegative()) throw new IllegalArgumentException("timeout must be positive");
        return value;
    }
    private static Duration min(Duration a, Duration b) { return a.compareTo(b) < 0 ? a : b; }
    private static long millis(Duration duration) { return Math.max(1, duration.toMillis()); }

    @Override public void close() throws IOException { httpClient.close(); }
}
