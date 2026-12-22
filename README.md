# Aviation API

Look up one airport by ICAO code with `GET /api/v1/airports/{icao}`. This Java 25 and Spring Boot 4.2.1 service retrieves airport details from the [Aviation Weather Center (AWC)](https://aviationweather.gov/data/api/).

Concurrent requests for the same airport share one lookup. During an outage, the service can return a previously validated record with its original retrieval time. If it has no usable record and cannot complete the lookup, it returns `503`.

## Run locally

Install **JDK 25** and put `java` and `javac` on your path. If set, `JAVA_HOME` must point to that JDK. The Maven Wrapper downloads Maven 3.10.2 on first use. Maven needs outbound HTTPS and a writable local cache to download dependencies. No separate Maven installation, Docker, database, API key or environment file is required.

From the repository root, run the following commands. On Windows PowerShell, use `.\mvnw.cmd` in place of `./mvnw` and `curl.exe` for the examples.

```sh
java -version
./mvnw -version
./mvnw spring-boot:run
```

In a second terminal, check the application and try a lookup.

```sh
# Local health check. Expect HTTP 200 and status UP.
curl -i http://localhost:8080/actuator/health

# Live lookup. Expect HTTP 200 when AWC is reachable and has data.
curl -i http://localhost:8080/api/v1/airports/KJFK

# Repeat immediately after a successful lookup. Expect the same retrievedAt.
curl -i http://localhost:8080/api/v1/airports/kjfk

# Invalid input. Expect HTTP 400 without an external call.
curl -i http://localhost:8080/api/v1/airports/AB1D
```

Health checks run locally, so health can be `UP` while a live lookup returns `503`. Stop the service with Ctrl+C. Set `SERVER_PORT` to change the port or `SERVER_ADDRESS=127.0.0.1` to restrict access to the local machine.

## Test and package

Run `./mvnw test` for the full test suite or `./mvnw -Dtest=AirportLookupHttpTest test` for the [HTTP integration tests](src/test/java/dev/felipebornholdo/aviation/AirportLookupHttpTest.java) alone. The integration tests start Spring Boot and WireMock on local ports and exercise the service over HTTP. They simulate slow responses, outages and rate limits without calling AWC.

To run all checks and build the executable JAR, use the first command below. Stop any previous instance before starting the JAR with the second command.

```sh
./mvnw clean verify
java -jar target/aviation-api-0.0.1-SNAPSHOT.jar
```

Once Maven, dependencies and plugins are cached, `./mvnw -o clean verify` also works offline. The tests still need permission to open local sockets.

## Airport lookup

`GET /api/v1/airports/{icao}` returns one airport. The `iata` and `location.state` fields can be `null`. Coordinates are decimal degrees. The example for KJFK uses an illustrative timestamp.

The ICAO value that Spring MVC extracts from the path must contain exactly four ASCII letters. The service validates it before consulting the cache or AWC. For example, `AB1D` fails validation, while `kjfk`, `KjFk` and `KJFK` share one cache key.

`retrievedAt` is the UTC instant when the service last retrieved and validated the record. Cache hits and failed refreshes preserve this timestamp.

```json
{
  "icao": "KJFK",
  "iata": "JFK",
  "name": "NEW YORK/JOHN F KENNEDY INTL",
  "location": {
    "country": "US",
    "state": "NY",
    "latitude": 40.6399,
    "longitude": -73.7787
  },
  "retrievedAt": "2026-12-19T14:30:00Z"
}
```

### Error contract

| HTTP status | Code | Meaning |
| --- | --- | --- |
| 400 | `INVALID_ICAO_CODE` | Invalid ICAO syntax. |
| 404 | `AIRPORT_NOT_FOUND` | AWC confirmed absence with HTTP 204 or an empty JSON array. This result is cached for five minutes by default. |
| 500 | `INTERNAL_SERVER_ERROR` | An unexpected application error occurred. |
| 503 | `SERVICE_TEMPORARILY_UNAVAILABLE` | The lookup is temporarily unavailable. Try again later. |

Lookup errors use Problem Details (`application/problem+json`). Clients can rely on `code` without parsing the message. Timeouts, invalid upstream responses and exhausted quota all produce the same `503` when there is no usable cached record. The [logs](#troubleshooting) distinguish these cases.

```json
{
  "type": "urn:problem:service-unavailable",
  "title": "Service temporarily unavailable",
  "status": 503,
  "detail": "The service is temporarily unavailable. Please try again later.",
  "instance": "/api/v1/airports/KJFK",
  "code": "SERVICE_TEMPORARILY_UNAVAILABLE"
}
```

## Assumptions and design decisions

- **Scope.** The endpoint reads public airport data without authentication. It accepts one ICAO code per request. IATA is an optional response field.
- **Data source.** AWC is the only provider. The `AirportProvider` interface keeps its JSON format and HTTP behavior outside the use case, so clients receive a stable airport object.
- **Freshness.** Airport details usually change slowly. By default, a read after one hour can trigger a background refresh while returning the cached record immediately. At 24 hours the record expires, even during an outage.
- **Resilience.** The five-second lookup budget covers queueing, network calls and at most one retry for selected transient failures. A rate limiter protects the upstream quota. A circuit breaker pauses calls during sustained failures.
- **Deployment.** The service assumes one instance. The in-memory cache and rate limiter need no external infrastructure. Replicas sharing a quota would need to coordinate requests or divide the allowance.

See [Architecture](ARCHITECTURE.md) for the timing calculations, concurrency rules and trade-offs.

## Configuration

Defaults are in [application.properties](src/main/resources/application.properties). Override them via Spring Boot arguments, for example `java -jar target/aviation-api-0.0.1-SNAPSHOT.jar --airport.soft-ttl=30m --airport.hard-ttl=12h`. Startup validation requires positive durations and capacities, a soft TTL shorter than the hard TTL, and a combined connect and read timeout below 4,950 ms. This leaves room for dispatch within the five-second deadline. The body size limit must leave space for one extra byte to detect overflow.

| Property under `airport.` | Default | Purpose |
| --- | --- | --- |
| `soft-ttl`, `hard-ttl` | 1h, 24h | Refresh eligibility and maximum record age |
| `negative-ttl`, `cooldown` | 5m, 30s | Confirmed absence and failed refresh windows |
| `cache-size`, `negative-size` | 10000, 1000 | Maximum positive and negative records |
| `spacing`, `queue-size` | 700ms, 7 | Outbound admission interval and waiters |
| `rate-limit-fallback` | 60s | Pause after a 429 with missing or invalid Retry-After |
| `workers` | 8 | Maximum concurrent outbound calls, including refreshes |
| `connect-timeout`, `read-timeout` | 300ms, 2s | Per-attempt connection and read limits |
| `max-response-bytes` | 65536 | Maximum airport JSON size |

## Troubleshooting

For a `500` or `503`, find the `Airport request failed` JSON event whose `correlationId` matches the response header `X-Correlation-ID`. It includes the HTTP `status`, public error `code` and internal `outcome`.

Search for the same `lookupId` to find related provider attempts or a rejection `reason`. Four clients sharing one failed attempt will have four distinct request IDs and one lookup ID. A request can also fail locally before any outbound call. See [operational limits](ARCHITECTURE.md#operational-limits) for quota and circuit diagnostics.

## AI-generated code and verification

I used OpenAI Codex to generate and revise substantial parts of the Java implementation, including the HTTP endpoint, AWC client and mapper, cache coordination, rate limiter and retry logic. Codex also wrote automated tests and helped draft the documentation. Spring Initializr provided the project skeleton and Maven Wrapper.

I chose Java 25 and Spring Boot 4. During review, I asked Codex to replace the Spring HTTP client wrapper with direct Apache HttpClient calls while preserving the five-second request budget. The [transport test](src/test/java/dev/felipebornholdo/aviation/airport/adapter/out/aviationweather/AviationWeatherClientTest.java) checks that cancelling a slow response leaves a concurrent request unaffected.

Codex ran the Maven build and tests locally and checked the running service against AWC using KJFK and SBFL. I take responsibility for the submitted code and design decisions.
