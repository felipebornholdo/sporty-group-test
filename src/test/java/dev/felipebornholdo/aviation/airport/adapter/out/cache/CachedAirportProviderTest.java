package dev.felipebornholdo.aviation.airport.adapter.out.cache;

import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.benmanes.caffeine.cache.Ticker;
import dev.felipebornholdo.aviation.airport.adapter.out.RefreshableAirportProvider;
import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.application.port.out.AirportProvider;
import dev.felipebornholdo.aviation.airport.domain.Airport;
import dev.felipebornholdo.aviation.airport.domain.IcaoCode;
import dev.felipebornholdo.aviation.airport.domain.Location;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;

class CachedAirportProviderTest {
    private static final IcaoCode CODE = new IcaoCode("KJFK");
    private static final Airport AIRPORT = new Airport(CODE, "JFK", "Kennedy",
            new Location("US", "NY", 40.0, -73.0), Instant.parse("2026-01-01T00:00:00Z"));
    private final FakeTicker ticker = new FakeTicker();
    private final Controlled foreground = new Controlled();
    private final Controlled background = new Controlled();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean refreshEligible = new AtomicBoolean(true);
    private final CachedAirportProvider cache = cacheWith(threads);

    @AfterEach
    void shutdown() { threads.shutdownNow(); }

    private CachedAirportProvider cacheWith(Executor executor) {
        var entries = new AirportCache(Duration.ofSeconds(10), Duration.ofSeconds(100),
                Duration.ofSeconds(5), Duration.ofSeconds(30), 100, 100, ticker);
        var source = new RefreshableAirportProvider() {
            @Override public boolean canRefresh() { return refreshEligible.get(); }
            @Override public Optional<Airport> refresh(IcaoCode code, Deadline deadline) {
                return background.findByIcao(code, deadline);
            }
            @Override public Optional<Airport> findByIcao(IcaoCode code, Deadline deadline) {
                return foreground.findByIcao(code, deadline);
            }
        };
        return new CachedAirportProvider(source, entries, metrics, executor);
    }

    @Test
    void simultaneousMissesShareOneCallAndCancellationIsIsolated() throws Exception {
        var ready = new CountDownLatch(100);
        var go = new CountDownLatch(1);
        List<Future<Optional<Airport>>> callers = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            callers.add(threads.submit(() -> {
                ready.countDown();
                go.await();
                return lookup();
            }));
        }
        assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        awaitMisses(100);
        assertThat(callers.getFirst().cancel(true)).isTrue();
        foreground.complete(Optional.of(AIRPORT));
        for (int i = 1; i < callers.size(); i++) {
            assertThat(callers.get(i).get(2, TimeUnit.SECONDS)).contains(AIRPORT);
        }
        assertThat(foreground.calls.get()).isOne();
    }

    @Test
    void shorterWaitDoesNotExpireSharedWork() throws Exception {
        var first = threads.submit(this::lookup);
        awaitMisses(1);
        assertThatThrownBy(() -> cache.findByIcao(CODE, Deadline.after(Duration.ofMillis(100))))
                .isInstanceOf(ProviderFailure.class).hasMessage("TIMEOUT");
        assertThat(first.isDone()).isFalse();
        foreground.complete(Optional.of(AIRPORT));
        assertThat(first.get(2, TimeUnit.SECONDS)).contains(AIRPORT);
        assertThat(foreground.calls.get()).isOne();
    }

    @Test
    void interruptingInitiatorDoesNotCancelJoinedLookup() throws Exception {
        var first = threads.submit(this::lookup);
        awaitMisses(1);
        var second = threads.submit(this::lookup);
        awaitMisses(2);
        first.cancel(true);
        foreground.complete(Optional.of(AIRPORT));
        assertThat(second.get(2, TimeUnit.SECONDS)).contains(AIRPORT);
        assertThat(foreground.calls.get()).isOne();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void expiredFlightRejectsJoinersUntilPhysicalCompletionAndDiscardsLateResult(boolean found) throws Exception {
        var first = threads.submit(() -> cache.findByIcao(CODE, Deadline.after(Duration.ofMillis(350))));
        awaitMisses(1);
        var joined = threads.submit(this::lookup);
        awaitMisses(2);
        for (var call : List.of(first, joined)) {
            assertThatThrownBy(() -> call.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(ProviderFailure.class);
        }
        assertThatThrownBy(this::lookup).isInstanceOf(ProviderFailure.class).hasMessage("TIMEOUT");
        assertThat(foreground.calls.get()).isOne();
        foreground.complete(found ? Optional.of(AIRPORT) : Optional.empty());
        var afterCleanup = threads.submit(this::lookup);
        foreground.complete(Optional.empty());
        assertThat(afterCleanup.get(2, TimeUnit.SECONDS)).isEmpty();
        assertThat(foreground.calls.get()).isEqualTo(2);
    }

    @Test
    void skipsIneligibleRefreshesBeforeSubmissionAndResumesWithoutCooldown() {
        var submissions = new AtomicInteger();
        var provider = cacheWith(task -> {
            submissions.incrementAndGet();
            threads.execute(task);
        });
        refreshEligible.set(false);
        loadAirport(provider);
        ticker.advance(Duration.ofSeconds(10));
        for (int i = 0; i < 100; i++) assertThat(provider.findByIcao(CODE, deadline())).contains(AIRPORT);
        assertThat(submissions.get()).isOne(); // Only the initial miss.
        assertThat(background.calls.get()).isZero();

        refreshEligible.set(true);
        assertThat(provider.findByIcao(CODE, deadline())).contains(AIRPORT);
        background.complete(Optional.of(AIRPORT));
        assertThat(submissions.get()).isEqualTo(2);
    }

    @Test
    void concurrentStaleReadsReturnImmediatelyAndShareOneRefresh() throws Exception {
        loadAirport();
        ticker.advance(Duration.ofSeconds(10));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var go = new CountDownLatch(1);
            var reads = new ArrayList<Future<Optional<Airport>>>();
            for (int i = 0; i < 100; i++) {
                reads.add(pool.submit(() -> {
                    go.await();
                    return lookup();
                }));
            }
            go.countDown();
            for (var read : reads) assertThat(read.get(2, TimeUnit.SECONDS)).contains(AIRPORT);
            background.complete(Optional.empty());
            assertThat(background.calls.get()).isOne();
            assertThat(lookup()).isEmpty();
        }
    }

    @Test
    void staleBurstReturnsImmediatelyAndFailureStartsCooldownWithoutExtendingHardTtl() {
        loadAirport();
        ticker.advance(Duration.ofSeconds(10));
        for (int i = 0; i < 100; i++) assertThat(lookup()).contains(AIRPORT);
        background.fail(new ProviderFailure(ProviderFailure.Kind.TRANSIENT));
        ticker.advance(Duration.ofSeconds(29));
        for (int i = 0; i < 100; i++) assertThat(lookup()).contains(AIRPORT);
        assertThat(background.calls.get()).isEqualTo(1);
        ticker.advance(Duration.ofSeconds(1));
        assertThat(background.calls.get()).isEqualTo(1);
        assertThat(lookup()).contains(AIRPORT);
        background.fail(new ProviderFailure(ProviderFailure.Kind.TRANSIENT));
        assertThat(background.calls.get()).isEqualTo(2);
        ticker.advance(Duration.ofSeconds(60));
        var pending = threads.submit(this::lookup);
        assertThat(pending.isDone()).isFalse();
        foreground.fail(new ProviderFailure(ProviderFailure.Kind.UNAVAILABLE));
        assertThatThrownBy(() -> pending.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(ProviderFailure.class);
        assertThat(foreground.calls.get()).isEqualTo(2);
        assertThat(metrics.counter("airport.cache.refresh", "outcome", "failure").count()).isEqualTo(2);
    }

    @Test
    void cooldownOutlivesTheExpiredEntryAndBlocksNewLoadsUntilItEnds() throws Exception {
        loadAirport();
        ticker.advance(Duration.ofSeconds(99));
        assertThat(lookup()).contains(AIRPORT);
        background.fail(new ProviderFailure(ProviderFailure.Kind.TRANSIENT));

        ticker.advance(Duration.ofSeconds(1));
        assertThatThrownBy(this::lookup).isInstanceOf(ProviderFailure.class).hasMessage("UNAVAILABLE");
        assertThat(foreground.calls.get()).isOne();

        ticker.advance(Duration.ofSeconds(29));
        var retry = threads.submit(this::lookup);
        foreground.complete(Optional.empty());
        assertThat(retry.get(2, TimeUnit.SECONDS)).isEmpty();
        assertThat(foreground.calls.get()).isEqualTo(2);
    }

    @Test
    void rejectedRefreshSubmissionKeepsTheEntryAndReleasesTheKeyForImmediateRetry() {
        var reject = new AtomicBoolean();
        var provider = cacheWith(task -> {
            if (reject.get()) throw new RejectedExecutionException();
            threads.execute(task);
        });
        loadAirport(provider);

        ticker.advance(Duration.ofSeconds(10));
        reject.set(true);
        assertThat(provider.findByIcao(CODE, deadline())).contains(AIRPORT);
        assertThat(metrics.counter("airport.cache.refresh", "outcome", "rejected").count()).isOne();

        reject.set(false);
        assertThat(provider.findByIcao(CODE, deadline())).contains(AIRPORT);
        background.complete(Optional.of(AIRPORT));
        assertThat(background.calls.get()).isOne();
    }

    @Test
    void confirmedAbsenceReplacesPositiveAndNegativeExpiresWithoutExtension() throws Exception {
        loadAirport();
        ticker.advance(Duration.ofSeconds(10));
        assertThat(lookup()).contains(AIRPORT);
        background.complete(Optional.empty());
        ticker.advance(Duration.ofSeconds(4));
        assertThat(lookup()).isEmpty();
        assertThat(metrics.counter("airport.cache.refresh", "outcome", "absent").count()).isOne();
        assertThat(metrics.counter("airport.cache.lookup", "outcome", "negative").count()).isOne();
        ticker.advance(Duration.ofSeconds(1));
        var pending = threads.submit(this::lookup);
        foreground.fail(new ProviderFailure(ProviderFailure.Kind.UNAVAILABLE));
        assertThatThrownBy(() -> pending.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(ProviderFailure.class);
        assertThat(foreground.calls.get()).isEqualTo(2);
        var recovery = threads.submit(this::lookup);
        foreground.complete(Optional.of(AIRPORT));
        assertThat(recovery.get(2, TimeUnit.SECONDS)).contains(AIRPORT);
    }

    @Test
    void localRejectionDoesNotStartCooldown() {
        loadAirport();
        ticker.advance(Duration.ofSeconds(10));
        assertThat(lookup()).contains(AIRPORT);
        background.fail(new ProviderFailure(ProviderFailure.Kind.REJECTED));
        assertThat(lookup()).contains(AIRPORT);
        background.complete(Optional.of(AIRPORT));
        assertThat(background.calls.get()).isEqualTo(2);
    }

    @Test
    void expiredPositiveJoinsRefreshAlreadyRunning() throws Exception {
        loadAirport();
        ticker.advance(Duration.ofSeconds(10));
        assertThat(lookup()).contains(AIRPORT);
        ticker.advance(Duration.ofSeconds(90));
        var waiting = threads.submit(this::lookup);
        awaitMisses(2);
        assertThat(waiting.isDone()).isFalse();
        assertThat(foreground.calls.get()).isEqualTo(1);
        background.complete(Optional.empty());
        assertThat(waiting.get(2, TimeUnit.SECONDS)).isEmpty();
    }

    @Test
    void refreshReplacesTheTimestampOnlyAfterAValidatedResult() {
        loadAirport();
        ticker.advance(Duration.ofSeconds(10));
        var newer = new Airport(CODE, AIRPORT.iata(), AIRPORT.name(), AIRPORT.location(),
                AIRPORT.retrievedAt().plusSeconds(10));
        assertThat(lookup()).contains(AIRPORT);
        background.complete(Optional.of(newer));
        assertThat(lookup()).contains(newer);
        assertThat(background.calls.get()).isEqualTo(1);
        assertThat(metrics.counter("airport.cache.refresh", "outcome", "success").count()).isOne();
        assertThat(metrics.counter("airport.cache.lookup", "outcome", "stale").count()).isOne();
        assertThat(metrics.counter("airport.cache.lookup", "outcome", "fresh").count()).isOne();
    }

    @Test
    void rejectsInvertedFreshnessWindows() {
        assertThatThrownBy(() -> new AirportCache(Duration.ofHours(24), Duration.ofHours(1),
                Duration.ofMinutes(5), Duration.ofSeconds(30), 50, 20, ticker))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refreshRunsOnVirtualThreadWithInitiatorsCorrelationId() {
        loadAirport();
        ticker.advance(Duration.ofSeconds(10));
        try (var context = MDC.putCloseable("correlationId", "refresh-trigger")) {
            assertThat(lookup()).contains(AIRPORT);
        }
        background.complete(Optional.of(AIRPORT));
        assertThat(background.correlationId).isEqualTo("refresh-trigger");
    }

    private void awaitMisses(int count) {
        await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(2)).until(() ->
                metrics.counter("airport.cache.lookup", "outcome", "miss").count() == count);
    }

    private void loadAirport() {
        loadAirport(cache);
    }

    private void loadAirport(AirportProvider provider) {
        var first = threads.submit(() -> provider.findByIcao(CODE, deadline()));
        foreground.complete(Optional.of(AIRPORT));
        assertThat(first).succeedsWithin(Duration.ofSeconds(2)).isEqualTo(Optional.of(AIRPORT));
    }

    private Optional<Airport> lookup() { return cache.findByIcao(CODE, deadline()); }
    private static Deadline deadline() { return Deadline.after(Duration.ofSeconds(5)); }

    private static final class FakeTicker implements Ticker {
        private final AtomicLong nanos = new AtomicLong();
        @Override public long read() { return nanos.get(); }
        void advance(Duration duration) { nanos.addAndGet(duration.toNanos()); }
    }

    private static final class Controlled implements AirportProvider {
        private final AtomicInteger calls = new AtomicInteger();
        private final BlockingQueue<Supplier<Optional<Airport>>> replies = new LinkedBlockingQueue<>();
        private volatile Thread thread;
        private volatile String correlationId;

        @Override
        public Optional<Airport> findByIcao(IcaoCode code, Deadline deadline) {
            thread = Thread.currentThread();
            correlationId = MDC.get("correlationId");
            calls.incrementAndGet();
            try {
                return replies.take().get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ProviderFailure(ProviderFailure.Kind.REJECTED);
            }
        }

        void complete(Optional<Airport> value) { reply(() -> value); }
        void fail(RuntimeException failure) { reply(() -> { throw failure; }); }

        private void reply(Supplier<Optional<Airport>> response) {
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(2))
                    .until(() -> thread != null && thread.isAlive());
            var flight = thread;
            assertThat(flight.isVirtual()).isTrue();
            replies.add(response);
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(2)).until(() -> !flight.isAlive());
        }
    }
}
