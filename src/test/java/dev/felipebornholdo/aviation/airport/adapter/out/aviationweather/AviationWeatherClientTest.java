package dev.felipebornholdo.aviation.airport.adapter.out.aviationweather;

import com.sun.net.httpserver.HttpServer;
import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AviationWeatherClientTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-19T12:00:00Z"), ZoneOffset.UTC);

    private AviationWeatherClient client(int port, ScheduledExecutorService timer) {
        return new AviationWeatherClient(URI.create("http://127.0.0.1:" + port), Duration.ofMillis(300),
                Duration.ofSeconds(2), 65536, CLOCK, timer, Duration.ofSeconds(17));
    }

    @Test
    void parsesDeltaSecondsAndHttpDatesWithExplicitFallback() throws Exception {
        try (var timer = Executors.newSingleThreadScheduledExecutor(); var client = client(80, timer)) {
            var fallback = Duration.ofSeconds(17);
            assertThat(client.parseRetryAfter("0", fallback)).isZero();
            assertThat(client.parseRetryAfter("30", fallback)).isEqualTo(Duration.ofSeconds(30));
            assertThat(client.parseRetryAfter("Sat, 19 Dec 2026 12:00:23 GMT", fallback)).isEqualTo(Duration.ofSeconds(23));
            assertThat(client.parseRetryAfter("Sat, 19 Dec 2026 11:00:00 GMT", fallback)).isZero();
            for (String value : new String[]{null, "", "-1", "invalid", "9999999999999999999999999"}) {
                assertThat(client.parseRetryAfter(value, fallback)).isEqualTo(fallback);
            }
        }
    }

    @Test
    void enforcesSizeLimitOnChunkedJsonAndRejectsEmptySuccessBodies() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] atLimit = ("[]" + " ".repeat(65534)).getBytes(StandardCharsets.US_ASCII);
        server.createContext("/api/data/airport", exchange -> {
            try (exchange) {
                String query = exchange.getRequestURI().getQuery();
                if (query.contains("EMPT")) {
                    exchange.sendResponseHeaders(200, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, 0);
                var body = exchange.getResponseBody();
                body.write(atLimit);
                if (query.contains("OVER")) body.write(' ');
            }
        });
        server.start();
        try (var timer = Executors.newSingleThreadScheduledExecutor();
             var client = client(server.getAddress().getPort(), timer)) {
            for (String code : new String[]{"OVER", "EMPT"}) {
                assertThatThrownBy(() -> client.fetch(new IcaoCode(code), Deadline.after(Duration.ofSeconds(5))))
                        .isInstanceOf(ProviderFailure.class).hasMessage("BAD_RESPONSE");
            }
            assertThat(client.fetch(new IcaoCode("FULL"), Deadline.after(Duration.ofSeconds(5)))).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deadlineAbortsTricklingBodyAndLeavesConcurrentRequestAlone() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var started = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        server.createContext("/api/data/airport", exchange -> {
            try (exchange) {
                if (exchange.getRequestURI().getQuery().contains("EDDF")) {
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
                exchange.sendResponseHeaders(200, 0);
                var body = exchange.getResponseBody();
                for (int i = 0; i < 100; i++) {
                    body.write(' ');
                    body.flush();
                    started.countDown();
                    Thread.sleep(50);
                }
            } catch (IOException closedByClient) {
                disconnected.countDown();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
             var timer = Executors.newSingleThreadScheduledExecutor();
             var client = client(server.getAddress().getPort(), timer)) {
            server.setExecutor(workers);
            server.start();
            var slow = workers.submit(() -> client.fetch(new IcaoCode("KJFK"), Deadline.after(Duration.ofMillis(1600))));
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(client.fetch(new IcaoCode("EDDF"), Deadline.after(Duration.ofSeconds(5)))).isEmpty();
            assertThatThrownBy(() -> slow.get(2400, TimeUnit.MILLISECONDS)).rootCause()
                    .isInstanceOf(ProviderFailure.class).hasMessage("TIMEOUT");
            assertThat(disconnected.await(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            server.stop(0);
        }
    }
}
