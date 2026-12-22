package dev.felipebornholdo.aviation.configuration;

import com.github.benmanes.caffeine.cache.Ticker;
import dev.felipebornholdo.aviation.airport.adapter.out.aviationweather.AviationWeatherClient;
import dev.felipebornholdo.aviation.airport.adapter.out.cache.AirportCache;
import dev.felipebornholdo.aviation.airport.adapter.out.cache.CachedAirportProvider;
import dev.felipebornholdo.aviation.airport.adapter.out.resilience.AviationWeatherAdapter;
import dev.felipebornholdo.aviation.airport.adapter.out.resilience.ProviderRateLimiter;
import dev.felipebornholdo.aviation.airport.application.port.out.AirportProvider;
import dev.felipebornholdo.aviation.airport.application.usecase.FindAirportByIcaoUseCase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AirportSettings.class)
public class AirportConfiguration {
    @Bean
    URI aviationWeatherEndpoint() {
        return URI.create("https://aviationweather.gov");
    }

    @Bean
    AviationWeatherClient aviationWeatherClient(URI endpoint, AirportSettings settings, ScheduledThreadPoolExecutor airportTimer) {
        return new AviationWeatherClient(endpoint, settings.connectTimeout(), settings.readTimeout(),
                settings.maxResponseBytes(), Clock.systemUTC(), airportTimer, settings.rateLimitFallback());
    }

    @Bean
    CircuitBreaker providerCircuit(MeterRegistry metrics) {
        var config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10).minimumNumberOfCalls(5).failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(2).build();
        var breaker = CircuitBreaker.of("awc", config);
        breaker.getEventPublisher().onStateTransition(event ->
                metrics.counter("airport.circuit.transitions", "state",
                        event.getStateTransition().getToState().name()).increment());
        return breaker;
    }

    @Bean(destroyMethod = "shutdownNow")
    ScheduledThreadPoolExecutor airportTimer() {
        var timer = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().name("airport-timer-", 0).factory());
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    @Bean(destroyMethod = "shutdownNow")
    ExecutorService airportFlights() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Bean
    FindAirportByIcaoUseCase findAirportByIcaoUseCase(AirportProvider provider) {
        return new FindAirportByIcaoUseCase(provider);
    }

    @Bean
    AirportProvider airportProvider(AirportSettings settings, AviationWeatherClient client, CircuitBreaker circuit,
            @Qualifier("airportFlights") ExecutorService flights, MeterRegistry metrics) {
        var gate = new ProviderRateLimiter(metrics, settings.spacing(), settings.queueSize(),
                System::nanoTime, settings.connectTimeout().plus(settings.readTimeout()));
        var slots = new Semaphore(settings.workers());
        var provider = new AviationWeatherAdapter(client, circuit, gate, slots, metrics);
        var cache = new AirportCache(settings.softTtl(), settings.hardTtl(), settings.negativeTtl(),
                settings.cooldown(), settings.cacheSize(), settings.negativeSize(), Ticker.systemTicker());
        return new CachedAirportProvider(provider, cache, metrics, flights);
    }
}
