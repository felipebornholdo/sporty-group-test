package dev.felipebornholdo.aviation;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.application.port.out.AirportProvider;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"airport.spacing=5ms", "airport.max-response-bytes=1024"})
class AirportLookupHttpTest {
    private static final String PATH = "/api/data/airport";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class StubConfiguration {
        @Bean
        Filter requestThreadProbe() {
            return (request, response, chain) -> {
                ((HttpServletResponse) response).setHeader("X-Test-Virtual", Boolean.toString(Thread.currentThread().isVirtual()));
                chain.doFilter(request, response);
            };
        }

        @Bean(destroyMethod = "stop")
        WireMockServer awc() {
            var server = new WireMockServer(options().bindAddress("127.0.0.1").dynamicPort());
            server.start();
            return server;
        }

        @Bean @Primary
        URI stubEndpoint(WireMockServer server) {
            return URI.create("http://127.0.0.1:" + server.port());
        }
    }

    @Autowired WireMockServer server;
    @Autowired CircuitBreaker circuit;
    @Autowired AirportProvider provider;
    @Autowired MeterRegistry metrics;
    @LocalServerPort int port;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() {
        server.resetAll();
        circuit.reset();
    }

    @AfterEach
    void close() {
        http.close();
    }

    private HttpResponse<String> lookup(String code) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/airports/" + code))
                .timeout(Duration.ofSeconds(7)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String airport(String code) {
        return """
                [{"icaoId":"%s","name":" Airport ","country":"US","lat":"40.1","lon":-73.2,"runways":[]}]
                """.formatted(code);
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("content-type").orElseThrow()).startsWith("application/problem+json");
        var body = JSON.readTree(response.body());
        assertThat(body.path("status").asInt()).isEqualTo(status);
        assertThat(body.path("code").asString()).isEqualTo(code);
        assertThat(body.path("instance").asString()).isEqualTo(response.request().uri().getRawPath());
        assertThat(response.body()).doesNotContain("internal-marker", "aviationweather", "WireMock", "Exception");
    }

    @Test
    void exposesOnlyPublicFieldsAndReusesTheRecordAcrossCaseVariants() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("KJFK"))
                .withQueryParam("format", equalTo("json")).withHeader("User-Agent", containing("aviation-api"))
                .willReturn(okJson(airport("KJFK"))));
        var first = lookup("kjfk");
        assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
        assertThat(first.headers().firstValue("X-Test-Virtual")).contains("true");
        var body = JSON.readTree(first.body());
        assertThat(body.path("icao").asString()).isEqualTo("KJFK");
        assertThat(body.path("iata").isNull()).isTrue();
        assertThat(body.path("name").asString()).isEqualTo("Airport");
        assertThat(body.path("location").path("latitude").asDouble()).isEqualTo(40.1);
        assertThat(first.body()).doesNotContain("runways", "icaoId");
        Instant.parse(body.path("retrievedAt").asString());
        var second = lookup("KjFk");
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(first.headers().firstValue("X-Correlation-ID").orElseThrow())
                .isNotEqualTo(second.headers().firstValue("X-Correlation-ID").orElseThrow());
        server.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void rejectsInvalidCodesBeforeCallingTheProvider(CapturedOutput output) throws Exception {
        for (String code : new String[]{"ABC", "AB1D", "KJFK%20", "%20SBGR", "S%C3%81GR"}) {
            assertProblem(lookup(code), 400, "INVALID_ICAO_CODE");
        }
        assertThat(server.getAllServeEvents()).isEmpty();
        assertThat(output.getAll()).doesNotContain("Airport request failed");
    }

    @Test
    void cachesOnlyConfirmedMisses() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(204)));
        assertProblem(lookup("QZZZ"), 404, "AIRPORT_NOT_FOUND");
        assertProblem(lookup("qzzz"), 404, "AIRPORT_NOT_FOUND");
        server.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    void retriesOnceAndRecovers() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).inScenario("recover").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(503)).willSetStateTo("ready"));
        server.stubFor(get(urlPathEqualTo(PATH)).inScenario("recover").whenScenarioStateIs("ready")
                .willReturn(okJson(airport("SBGR"))));
        assertThat(lookup("SBGR").statusCode()).isEqualTo(200);
        server.verify(2, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    void stopsAfterTwoAttemptsAndHidesProviderDetails() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(502).withBody("internal-marker")));
        assertProblem(lookup("EGLL"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        server.verify(2, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    void neverStoresFailuresAsAbsenceOrFollowsRedirects() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(temporaryRedirect("/internal-marker")));
        assertProblem(lookup("KSFO"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("x".repeat(1025))));
        assertProblem(lookup("KSFO"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson(airport("KLAX"))));
        assertProblem(lookup("KSFO"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson(airport("KSFO"))));
        assertThat(lookup("KSFO").statusCode()).isEqualTo(200);
        assertThat(server.getAllServeEvents()).hasSize(4);
    }

    @Test
    void slowSbflResponseWithinTwoSecondsDoesNotTriggerARetry() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("SBFL"))
                .willReturn(okJson(airport("SBFL")).withFixedDelay(1400)));

        var response = lookup("SBFL");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).path("icao").asString()).isEqualTo("SBFL");
        assertThat(circuit.getMetrics().getNumberOfFailedCalls()).isZero();
        server.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    void twoReadTimeoutsFitWithinTheOriginalFiveSeconds() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("SBCT"))
                .willReturn(okJson(airport("SBCT")).withFixedDelay(2400)));

        long start = System.nanoTime();
        var response = lookup("SBCT");
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertProblem(response, 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        assertThat(elapsed).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(5));
        assertThat(circuit.getMetrics().getNumberOfFailedCalls()).isEqualTo(2);
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                server.verify(2, getRequestedFor(urlPathEqualTo(PATH))));
    }

    @Test
    void oneFailedLookupDoesNotBlockOtherCodesOrCacheTheFailure() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("SBCF"))
                .willReturn(aResponse().withStatus(503)));
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("SBPA"))
                .willReturn(okJson(airport("SBPA"))));
        assertProblem(lookup("SBCF"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        assertThat(circuit.getMetrics().getNumberOfFailedCalls()).isEqualTo(2);
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(lookup("SBPA").statusCode()).isEqualTo(200);
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("SBCF"))
                .willReturn(okJson(airport("SBCF"))));
        assertThat(lookup("SBCF").statusCode()).isEqualTo(200);
        server.verify(4, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    void circuitProtectsOtherKeysAndRecoversAfterTwoProbes() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(500)));
        for (String code : new String[]{"AAAA","AAAB","AAAC","AAAD","AAAE","AAAF"}) {
            assertProblem(lookup(code), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        }
        server.verify(5, getRequestedFor(urlPathEqualTo(PATH)));
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        circuit.transitionToHalfOpenState();
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("[]")));
        assertThat(lookup("AAAG").statusCode()).isEqualTo(404);
        assertThat(lookup("AAAH").statusCode()).isEqualTo(404);
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void concurrentHttpRequestsForCaseVariantsShareOneExternalCall() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("LIRF"))
                .willReturn(okJson(airport("LIRF")).withFixedDelay(200)));
        var responses = concurrentLookups("LIRF", 20);
        assertThat(responses.getFirst().statusCode()).isEqualTo(200);
        assertThat(responses).extracting(HttpResponse::body).containsOnly(responses.getFirst().body());
        server.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void eachFailedRequestLinksItsOwnIdToTheSingleProviderAttempt(CapturedOutput output) throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("EGKK"))
                .willReturn(aResponse().withStatus(500).withBody("internal-marker").withFixedDelay(500)));
        var responses = concurrentLookups("EGKK", 4);
        responses.forEach(response -> assertProblem(response, 503, "SERVICE_TEMPORARILY_UNAVAILABLE"));
        server.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
        var ids = responses.stream().map(r -> r.headers().firstValue("X-Correlation-ID").orElseThrow()).toList();
        assertThat(ids).doesNotHaveDuplicates();

        assertThat(output.getAll()).doesNotContain("internal-marker");
        var events = output.getOut().lines().filter(line -> line.startsWith("{")).map(JSON::readTree).toList();
        var attempts = events.stream().filter(e -> e.has("attempt")).toList();
        assertThat(attempts).hasSize(1);
        String initiator = attempts.getFirst().path("correlationId").asString();
        assertThat(ids).contains(initiator);
        assertThat(attempts.getFirst().path("lookupId").asString()).isEqualTo(initiator);
        var failures = events.stream().filter(e -> e.path("message").asString("").equals("Airport request failed")).toList();
        assertThat(failures).extracting(e -> e.path("correlationId").asString())
                .containsExactlyInAnyOrderElementsOf(ids);
        assertThat(failures).allSatisfy(event -> {
            assertThat(event.path("lookupId").asString()).isEqualTo(initiator);
            assertThat(event.path("status").asInt()).isEqualTo(503);
            assertThat(event.path("code").asString()).isEqualTo("SERVICE_TEMPORARILY_UNAVAILABLE");
            assertThat(event.path("outcome").asString()).isEqualTo("UNAVAILABLE");
        });
    }

    private List<HttpResponse<String>> concurrentLookups(String icao, int count) throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var calls = new ArrayList<Future<HttpResponse<String>>>();
            for (int i = 0; i < count; i++) {
                String code = i % 2 == 0 ? icao : icao.toLowerCase(Locale.ROOT);
                calls.add(pool.submit(() -> {
                    start.await();
                    return lookup(code);
                }));
            }
            start.countDown();
            var responses = new ArrayList<HttpResponse<String>>();
            for (var call : calls) responses.add(call.get(3, TimeUnit.SECONDS));
            return responses;
        }
    }

    @Test
    void repeatedLocalBudgetRejectionsNeverOpenTheCircuitOrReachTheNetwork() {
        for (String code : new String[]{"LAAA", "LAAB", "LAAC", "LAAD", "LAAE", "LAAF"}) {
            assertThatThrownBy(() -> provider.findByIcao(new IcaoCode(code), Deadline.after(Duration.ofMillis(2349))))
                    .isInstanceOf(ProviderFailure.class).hasMessage("REJECTED");
        }
        assertThat(circuit.getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    void invalidRecordsDoNotBlockOtherAirportsOrConsumeRecoveryProbes() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("BADX"))
                .willReturn(okJson("""
                        [{"icaoId":"BADX","name":"Missing country","lat":40,"lon":-73}]
                        """)));
        for (int i = 0; i < 5; i++) assertProblem(lookup("BADX"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        assertThat(circuit.getMetrics().getNumberOfBufferedCalls()).isZero();
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("LEMD"))
                .willReturn(okJson(airport("LEMD"))));
        assertThat(lookup("LEMD").statusCode()).isEqualTo(200);

        circuit.transitionToOpenState();
        circuit.transitionToHalfOpenState();
        assertProblem(lookup("BADX"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("[]")));
        assertThat(lookup("LEAA").statusCode()).isEqualTo(404);
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        assertThat(lookup("LEAB").statusCode()).isEqualTo(404);
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        server.verify(9, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    void malformedJsonStillOpensTheCircuit() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson("[")));
        for (int i = 0; i < 5; i++) assertProblem(lookup("BADJ"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        server.verify(5, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    void repeated429sRespectZeroRetryAfterWithoutOpeningTheCircuit() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("EDDM"))
                .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "0")));
        server.stubFor(get(urlPathEqualTo(PATH)).withQueryParam("ids", equalTo("EDDH"))
                .willReturn(okJson(airport("EDDH"))));
        for (int i = 0; i < 5; i++) assertProblem(lookup("EDDM"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        assertThat(circuit.getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(lookup("EDDH").statusCode()).isEqualTo(200);
        server.verify(6, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    void joiningCallerSharesOneReadTimeoutWithoutBudgetForRetry() {
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(okJson(airport("LFPG")).withFixedDelay(2400)));
        var misses = metrics.counter("airport.cache.lookup", "outcome", "miss");
        double before = misses.count();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> provider.findByIcao(new IcaoCode("LFPG"), Deadline.after(Duration.ofMillis(3200))));
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(1)).until(() -> misses.count() > before);
            var second = pool.submit(() -> provider.findByIcao(new IcaoCode("lfpg"), Deadline.after(Duration.ofSeconds(5))));
            for (var lookup : java.util.List.of(first, second)) {
                assertThatThrownBy(() -> lookup.get(4, TimeUnit.SECONDS)).hasCauseInstanceOf(ProviderFailure.class);
            }
        }
        // WireMock records the request when it finishes serving the delayed response.
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                server.verify(1, getRequestedFor(urlPathEqualTo(PATH))));
        assertThat(circuit.getMetrics().getNumberOfFailedCalls()).isOne();
        assertThat(circuit.getMetrics().getNumberOfBufferedCalls()).isEqualTo(1);
    }

    @Test
    void skipsRetryWhenRetryAfterExceedsRemainingBudget() throws Exception {
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(503)
                .withHeader("Retry-After", "60")));
        assertProblem(lookup("SBSP"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        server.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"60", "invalid"})
    @DirtiesContext
    void provider429PausesOtherCodesWithoutExposingTheQuota(String retryAfter) throws Exception {
        var throttled = aResponse().withStatus(429).withBody("internal-marker");
        if (retryAfter != null) throttled.withHeader("Retry-After", retryAfter);
        server.stubFor(get(urlPathEqualTo(PATH)).willReturn(throttled));
        var first = lookup("EBBR");
        assertProblem(first, 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        assertThat(first.headers().firstValue("Retry-After")).isEmpty();
        assertProblem(lookup("EDDF"), 503, "SERVICE_TEMPORARILY_UNAVAILABLE");
        server.verify(1, getRequestedFor(urlPathEqualTo(PATH)));
    }
}
