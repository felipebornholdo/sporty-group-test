# Airport lookup architecture

Each request identifies one airport. Concurrent requests for the same ICAO share the work, and callers can receive an older, validated record while AWC is unavailable. The `retrievedAt` field lets clients judge its age.

See the [README](README.md) for setup, the HTTP contract and configuration defaults.

## Request flow

```text
HTTP GET
  AirportController
    FindAirportByIcaoUseCase
      AirportProvider
        CachedAirportProvider
          AviationWeatherAdapter
            AviationWeatherClient -> AWC
```

One Maven module produces one executable JAR. The use case depends on [AirportProvider](src/main/java/dev/felipebornholdo/aviation/airport/application/port/out/AirportProvider.java), which returns an optional airport and accepts a deadline. A replacement provider can implement that interface without changing the controller or the public JSON. Automatic failover would also require a way to reconcile conflicting records and share the time budget between providers.

1. The filter starts a five-second deadline on a monotonic clock and assigns a request ID. The controller validates the path variable as four ASCII letters and normalizes it to uppercase.
2. The use case checks the deadline before and after the lookup. The cache can return a stored result, join work in progress or start a new lookup.
3. On a cache miss, the adapter checks quota, capacity and circuit state before calling `GET /api/data/airport?ids={icao}&format=json` at AWC.
4. The [mapper](src/main/java/dev/felipebornholdo/aviation/airport/adapter/out/aviationweather/AirportMapper.java) accepts a single matching record with a name, country and valid coordinates. It accepts numeric coordinates and numeric strings. AWC `204` or a valid empty array means confirmed absence. Only this outcome can produce `Optional.empty()` and a public `404`.

For example, an empty body with status `200` is an invalid response. Without a usable cached record the caller gets `503`. Caching that response as a missing airport would turn a temporary provider problem into five minutes of incorrect `404` responses.

## Cache and concurrency

Caffeine expires entries after writes. Reads never extend their lifetime. The table assumes the default settings and an entry that has not been evicted for capacity.

| State | Caller receives | Work triggered by the read |
| --- | --- | --- |
| Positive, under 1 hour | `200` with the cached record | None |
| Positive, 1 hour to under 24 hours | `200` immediately with the original `retrievedAt` | At most one eligible background refresh per ICAO |
| Confirmed absence, under 5 minutes | `404` | None |
| Missing or expired | The result of a shared lookup, or `503` if unavailable | Join existing work or start an admitted lookup |

A successful refresh replaces the cached record. Confirmed absence replaces it with a negative entry. A failed refresh preserves the previous timestamp and starts a 30-second cooldown for that ICAO. If the record expires during cooldown, a caller without an active lookup gets `503` until the cooldown ends.

The cache uses one outbound adapter for both `findByIcao` and `refresh`. Only the cache needs the extra operations on `RefreshableAirportProvider`. The application still sees just `AirportProvider`. Both operations share the same quota, circuit and I/O slots.

Before scheduling a refresh, the cache checks for existing work and cooldown, then calls `canRefresh` to check quota, capacity and circuit eligibility. The adapter rechecks at dispatch because another lookup might have taken the slot. Skips and local rejections leave the key eligible for the next read.

### Why coordinate lookups separately from Caffeine?

A record can expire while its refresh is still in progress. The next caller must stop using the old value and join that refresh without starting a second GET. `CachedAirportProvider` uses `ConcurrentHashMap.compute` to reserve the key and publish cache changes atomically per ICAO. Network I/O and future completion happen outside that operation.

Spring MVC and the lookup tasks run on virtual threads. Each `InFlightLookup` shares a `CompletableFuture` with its callers. A caller can stop waiting independently. If a second caller arrives three seconds after the first, it has at most two seconds left on that lookup, including the response margin. A background refresh gets its own five-second deadline.

## Time budget and admission

The service reserves 50 ms of the five-second budget for the HTTP response. Each attempt needs enough time for connection and reading, with a minimum I/O reservation of 1,300 ms. With the defaults, 300 ms for connection plus 2,000 ms for reading leaves at most **2,650 ms** for waiting before the first attempt.

The [AWC usage guidelines](https://aviationweather.gov/data/api/) specify a limit of 100 requests per minute. The [rate limiter](src/main/java/dev/felipebornholdo/aviation/airport/adapter/out/resilience/ProviderRateLimiter.java) leaves some headroom and uses the remaining deadline to decide whether a caller can afford to wait.

- **Spacing.** One permit every 700 ms across all codes, including retries and recovery probes. Idle time accumulates no credit. This allows at most 86 permits in a rolling minute.
- **Priority.** Foreground lookups wait in a bounded FIFO on their own virtual threads. Waiting releases the queue lock and holds no outbound I/O slot. Only the head can take the next permit. A refresh skips the queue and proceeds only when a permit is immediately available and nobody is waiting.
- **Feasibility.** With the defaults and an idle instance, four simultaneous distinct misses fit at 0, 700, 1,400 and 2,100 ms. The fifth would wait 2,800 ms, beyond the 2,650 ms available. It gets `503` even though the queue has room. This local rejection leaves the circuit's failure count unchanged.

The head wakes when the next permit is due. A departure, interruption or quota pause wakes the other waiters to recheck their deadlines. This keeps the queue independent of the HTTP cancellation timer. After acquiring an I/O slot, the adapter checks the remaining time, any new quota pause and the circuit before dispatch.

A foreground lookup may retry once after a transient connection failure, read timeout or HTTP 502, 503 or 504. It waits 100–200 ms or a longer valid `Retry-After` delay, provided the next attempt still fits. The retry needs a new permit and circuit check. Refreshes never retry.

### Cancellation

A server can keep a read timeout from firing by sending a byte every few milliseconds. Using Apache HttpClient directly gives the [AWC client](src/main/java/dev/felipebornholdo/aviation/airport/adapter/out/aviationweather/AviationWeatherClient.java) a separate `HttpGet` to cancel for each attempt while sharing one connection pool. A timer cancels that GET at the work cutoff. The response handler checks the declared length and reads at most one byte beyond the configured limit, even for chunked bodies.

The ICAO remains reserved until the local exchange exits. Late results are discarded. Cancellation cannot guarantee when remote processing or operating-system work such as DNS resolution ends.

## Failure isolation

The Resilience4j circuit breaker tracks the last ten eligible attempts across all ICAOs in one process. After at least five samples, a failure rate of 50% or more opens the circuit for 30 seconds. Subsequent demand can trigger two recovery probes. Both must succeed to close the circuit.

| Event | Effect |
| --- | --- |
| Timeout, transport failure, 5xx, malformed JSON or invalid response structure | Counts toward the shared circuit's failure rate |
| Invalid individual record, such as missing country or mismatched ICAO | Rejects that record and releases any recovery probe |
| HTTP 429 | Applies the quota policy across codes and releases any recovery probe |
| Local rejection due to capacity, budget or quota | Leaves the circuit sample unchanged |

For a `429`, the adapter reads `Retry-After` as seconds or an HTTP date. Zero and past dates preserve normal spacing. Missing or malformed values use a 60-second fallback. Pauses are capped at 365 days and cannot shorten an existing pause. Treating quota separately lets the service resume when the pause ends without also waiting for the circuit to recover.

## Request correlation

The filter sets `correlationId` and `lookupId` to the request's generated ID. Only `correlationId` is returned to the caller as `X-Correlation-ID`. When a caller joins work in progress, its `lookupId` changes to the initiator's ID. The worker keeps that ID for all attempts, including retries and background refreshes. Both threads clear their logging context when their work ends.

The exception handler logs one `Airport request failed` event per mapped `503` (WARN) or `500` (ERROR). The outcome is a failure category or exception class name. The event omits exception messages and response bodies. A shared failure still produces only one provider event per failed attempt. The IDs stay out of metric labels.

## Operational limits

- **Diagnostics.** A `CIRCUIT` rejection points to preceding failures and `circuitState`. For `RATE_LIMITER`, inspect `nextPermitInMs` and look for an earlier `RATE_LIMITED` outcome. Normal spacing and queue pressure can also cause rejections.
- **Metrics.** Micrometer records cache results, refreshes, permits, retries, latency and circuit transitions. The default configuration exposes only health over HTTP. Exporting metrics to a monitoring system requires a registry for that system.
- **Security.** The read-only endpoint is unauthenticated. The client uses a fixed HTTPS destination, disables redirects and implicit retries, and bounds response size. A single caller requesting many distinct codes could exhaust the shared quota. A public deployment would need per-client limits.
- **Scaling.** Caches, in-flight lookups, circuit state and quotas are process-local and disappear on restart. Replicas sharing an upstream quota would need coordinated admission or a divided allowance. The default capacities are starting estimates pending load testing.

## Verification

| Test | Behavior it verifies |
| --- | --- |
| [HTTP integration](src/test/java/dev/felipebornholdo/aviation/AirportLookupHttpTest.java) | Real HTTP requests against a local AWC stub, including four request IDs linked to one failed attempt. The circuit recovery test forces the half-open state and checks both probes. |
| [Cache](src/test/java/dev/felipebornholdo/aviation/airport/adapter/out/cache/CachedAirportProviderTest.java) | Concurrent callers share work, including when a cached record expires during a refresh. |
| [Rate limiter](src/test/java/dev/felipebornholdo/aviation/airport/adapter/out/resilience/ProviderRateLimiterTest.java) | Queue order, cancellation, the four-permit example and changes to the wait after a quota pause. |
| [Transport](src/test/java/dev/felipebornholdo/aviation/airport/adapter/out/aviationweather/AviationWeatherClientTest.java) | A streaming response is cancelled without interrupting another request, and chunked responses obey the size limit. |
