# resilient-integration-gateway

A Spring Boot gateway for a synchronous, unreliable partner API. It accepts shipment submissions,
calls the partner, and owns the failure handling instead of leaving it inside a controller.

## The problem

The partner contract is synchronous: the client needs to know whether the shipment was accepted, so
fire-and-forget is not an option. The partner is also unreliable. It times out during peak load,
returns 5xx while it deploys, and occasionally refuses a payload outright.

Calling it directly from a controller has predictable consequences:

- a slow partner consumes servlet threads until the gateway stops answering anything;
- a client retry after a timeout creates a second shipment because nothing deduplicates it;
- a failed submission disappears with no record and no way to retry it.

This service puts a boundary around the partner call. It deduplicates submissions, bounds every
attempt in time and concurrency, classifies failures, and parks unrecoverable ones in a dead letter
queue that an operator can replay.

## Endpoints

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/api/shipments/submit` | Submit a shipment. Requires `Idempotency-Key`. Returns 200 with `status` `ACCEPTED` or `FAILED`. |
| POST | `/api/shipments/{id}/replay` | Re-attempt a dead-lettered submission. 409 if it is not parked. |
| GET | `/api/shipments/{id}` | Local state of one shipment. |
| GET | `/api/dead-letters` | Parked failures, newest first. |
| GET | `/actuator/health`, `/actuator/metrics`, `/actuator/prometheus` | Operational views. |

Submission request:

```json
{"reference": "SHP-1001", "origin": "RUH", "destination": "JED", "weightKg": 12.5}
```

Submission response:

```json
{
  "shipmentId": "3f6a...",
  "status": "ACCEPTED",
  "downstreamReference": "PARTNER-ACK-1",
  "duplicate": false,
  "updatedAt": "2026-01-01T00:00:00Z"
}
```

A `FAILED` response carries `failureReason` and always has a matching dead letter row.

## Request path

```
client
  |
  v
CorrelationIdFilter        reads or generates X-Correlation-Id, puts it in MDC, echoes it
  |
  v
ShipmentController         validates the body, requires Idempotency-Key
  |
  v
ShipmentService
  |-- INSERT shipment (unique idempotency_key)  <-- duplicate detection happens here
  |-- DownstreamClient.submit(...)
  |     Retry -> CircuitBreaker -> TimeLimiter -> Bulkhead -> RestClient
  |-- success: update row ACCEPTED, delete any dead letter
  |-- failure: update row FAILED, upsert dead letter, return FAILED
  |
  v
H2 (in-memory, create-drop)
```

### Idempotency

The `shipment` table has a unique constraint on `idempotency_key`. A submission inserts first; if
another request already owns the key the insert fails and the gateway returns the stored outcome
without calling the partner. There is no read-then-write window.

The stored row also contains a SHA-256 fingerprint of the payload. Reusing a key with a different
payload returns 422. A duplicate that arrives while the original is still `PENDING` returns 409.
Repeating a settled submission returns its stored `ACCEPTED` or `FAILED` result with
`"duplicate": true`; it never re-calls the partner.

### Transaction boundaries

The downstream call is deliberately outside any database transaction. The row is committed as
`PENDING` in one short transaction, the partner call runs with no connection held, and the outcome
is written in another short transaction. This is why the service class is not annotated
`@Transactional`: wrapping the whole method would hold a pooled connection for the length of three
network attempts.

### Failure classification

Retries are for transient failures only: connection errors, read timeouts, and 5xx. A 4xx means the
partner understood and refused the payload; repeating it cannot help, so it goes straight to the
dead letter queue. The circuit breaker ignores 4xx for the same reason: a bad payload is not
evidence that the partner is down.

The circuit breaker sits inside retry. Each attempt therefore looks like a separate call to the
partner, which is what the breaker is measuring: real calls that failed, not logical submissions.
`CallNotPermittedException` is on the retry ignore list, so once the breaker opens the remaining
attempts fail fast instead of hammering it.

## Failure modes

| Failure | What the gateway does | Why |
| --- | --- | --- |
| Downstream is down (connection refused) | Attempt 1 fails immediately, retries with exponential backoff and jitter, then parks the submission as `FAILED` with `UNAVAILABLE`. | Connection refusal is transient; a short retry rides out a restart. Retrying forever does not. |
| Downstream is slow | Connect timeout 1s and read timeout 1s per attempt; a 1.5s time limiter caps the whole attempt; 10 concurrent calls maximum. On timeout the submission is retried, then parked as `TIMEOUT`. | Slow is worse than down because it consumes threads. Time and concurrency are bounded per attempt, so one bad partner cannot exhaust the servlet pool. |
| Downstream returns 5xx | Counted as a failure by the circuit breaker, retried up to 3 attempts in total, then parked as `UNAVAILABLE` with the partner's status and error body. | 5xx is the partner saying "not now". A few attempts are cheap; after that the breaker protects both sides. |
| Duplicate client request (same key) | The unique index rejects the second insert. If the payload matches, the stored outcome is returned with `duplicate: true` and no downstream call. If the payload differs, 422. If the first is still in flight, 409. | A timeout does not mean the partner did not accept the shipment. Deduplicating locally is the only safe answer when the partner may have received the first call. |
| Circuit is open | No HTTP request is made. The submission fails fast with `CIRCUIT_OPEN` and is parked for replay. | When the partner is down, every additional call makes recovery slower and burns the gateway's own capacity. The open state is a deliberate load shed. |
| Partner rejects payload (4xx) | No retry. The submission is parked as `REJECTED` with the partner's error body. | The same bytes will be rejected again. A human or the sender must correct the payload before replay. |

## Resilience settings

All values live under `resilience4j.*` in `src/main/resources/application.yml`.

| Setting | Value | Reasoning |
| --- | --- | --- |
| Connect timeout | 1s | A submission is a write to a partner that should answer quickly. One second separates "slow network" from "not there". |
| Read timeout | 1s | Matches the connect budget. Anything slower than a second per attempt is a degraded partner, not a normal variance. |
| Time limiter | 1.5s per attempt | Backstop above the read timeout. It also covers time spent waiting for a worker thread, which a socket timeout cannot. |
| Retry attempts | 3 (two retries) | Enough to cross a rolling restart or a single dropped connection, small enough that a dead partner is not hammered. |
| Retry backoff | 200ms initial, x2, 50% jitter, 1s cap | Jitter prevents every caller retrying in lockstep after a partner restart. The cap keeps the worst case bounded. |
| Retry exceptions | `DownstreamUnavailableException`, `TimeoutException` | Only transient failures. 4xx and local rejections are explicitly ignored. |
| Circuit breaker window | 10 calls, minimum 5, 50% failure rate | Five recorded calls is roughly two failing submissions with retries. Opening earlier would trip on a single bad payload burst. |
| Open state | 10s, then 2 trial calls | Ten seconds is long enough to stop the stampede during a partner restart, short enough to recover without an operator. |
| Bulkhead | 10 concurrent, 0 wait | Ten matches the worker pool. Zero wait means callers fail fast instead of queueing behind a slow partner. |
| Worker pool | 10 threads, queue 100 | Keeps the blocking HTTP call off servlet threads without unbounded queuing. |

Worst-case waiting time for one submission is roughly 3 x 1.5s plus two backoffs, under 5.5 seconds.
That bound is a property of the configuration, not an observed measurement.

## Run it

Requires JDK 17 and Maven. Docker is optional; H2 is in-memory and the application starts with no
external services.

```bash
mvn spring-boot:run
```

The default downstream URL is `http://localhost:9091`, which is where the WireMock container
listens:

```bash
docker compose up -d
```

Submit a shipment:

```bash
curl -i -X POST http://localhost:8080/api/shipments/submit \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: 7d3c2b1a-0001' \
  -d '{"reference":"SHP-1001","origin":"RUH","destination":"JED","weightKg":12.5}'
```

Repeat the same command and the response is identical except for `"duplicate": true`; WireMock will
still show only one request.

Other WireMock modes are separate paths, so switching modes does not require editing mappings:

```bash
# slow partner: 3s delay, above the 1s read timeout
DOWNSTREAM_SUBMISSION_PATH=/slow/v1/shipments mvn spring-boot:run

# failing partner: always 503
DOWNSTREAM_SUBMISSION_PATH=/error/v1/shipments mvn spring-boot:run

# flaky partner: two 503s, then success (restart the container to reset the scenario)
DOWNSTREAM_SUBMISSION_PATH=/flaky/v1/shipments mvn spring-boot:run
```

Inspect the parked failures and replay one:

```bash
curl -s http://localhost:8080/api/dead-letters
curl -i -X POST http://localhost:8080/api/shipments/<shipmentId>/replay
```

Metrics:

```bash
curl -s http://localhost:8080/actuator/metrics/gateway.shipments.submitted
curl -s http://localhost:8080/actuator/prometheus | grep gateway_
```

The application uses `spring.jpa.hibernate.ddl-auto=create-drop` and an in-memory H2 database. All
shipments and dead letters are lost on restart. That is deliberate: the demo must start with no
infrastructure. A real deployment would use a persistent database and a migration tool.

## Tests

```bash
mvn -B test
```

The suite runs against an embedded WireMock server; it needs no Docker and no internet.

| Test | Covers |
| --- | --- |
| `acceptsOnceAndAnswersRepeatsFromLocalState` | Happy path, correlation header in and out, second submission with the same key does not reach the partner. |
| `retriesTransientFailureThenSucceeds` | First call 503, second call accepted; exactly two downstream requests. |
| `rejectsKeyReuseWithDifferentPayload` | Same key with a different body returns 422 and does not call the partner. |
| `parksExhaustedSubmissionInDeadLetterQueue` | Three failed attempts, `FAILED` response, one dead letter row, no fourth attempt. |
| `replayAfterDeadLetterClearsTheFailureOnSuccess` | Replay after recovery returns `ACCEPTED`, clears the dead letter row, makes one new call. |
| `doesNotRetryClientErrors` | A 400 is parked immediately with exactly one downstream request. |
| `stopsCallingPartnerWhenCircuitIsOpen` | Five failed calls open the breaker; the next submission makes no downstream call and is parked with `CIRCUIT_OPEN`. |

## Observability

- Every log line includes `[correlationId]`. The id is read from `X-Correlation-Id` or generated,
  returned in the response, forwarded downstream, and copied into worker threads.
- `gateway.shipments.submitted{outcome=accepted|failed|duplicate}` is the business outcome counter.
- `gateway.downstream.attempts`, `gateway.downstream.successes`, and
  `gateway.downstream.failures{reason=...}` describe the partner calls.
- `gateway.downstream.latency` times a single HTTP attempt.
- `gateway.downstream.circuit.state` is 0 closed, 1 half-open, 2 open, 3 disabled or metrics-only,
  4 forced open. Resilience4j also publishes its own decorator metrics.
- `/actuator/health` includes the circuit breaker state; an open breaker makes the component
  unhealthy, which is the intended signal for an alert.

## What this does not cover

Honest limits of the sample:

- **No distributed tracing backend.** The correlation id is propagated and logged, but there is no
  OpenTelemetry exporter or trace viewer. Adding one is a dependency and an endpoint, not a rewrite.
- **No message broker or outbox pattern.** Dead letters live in the same H2 database as shipments.
  There is no durable queue, no delivery guarantee across a process crash, and no ordering.
- **No real authentication or partner credentials.** The gateway exposes unauthenticated endpoints.
  Production needs mTLS or signed requests to the partner, caller authentication, and secret
  rotation.
- **No per-partner rate limiting.** The bulkhead limits concurrency, not request rate. A rate limiter
  belongs here if the partner has a quota.
- **No idempotency key expiry.** Keys are kept forever in this sample. Real systems need a retention
  window and a cleanup job.
- **No concurrent replay coordination.** Two replays of the same shipment can run at once; the
  partner's own idempotency is the last line of defence. A per-shipment lock or a claim column would
  fix it.
- **No pagination or filtering** on `/api/dead-letters`. It returns everything.
- **No dashboards, alerts, or load tests.** Metric names and a health signal are provided; the
  operational layer around them is not.
- **H2 only.** The SQL and JPA mapping are portable, but no migration tooling or production database
  profile is included.

## Layout

```
src/main/java/com/khaderbasha/gateway
  config/          RestClient and worker-pool wiring, downstream properties
  downstream/      partner client, wire DTOs, failure types
  shipment/        HTTP API, state machine, idempotent persistence
  deadletter/      parked failures, listing, replay support
  observability/   correlation filter, Micrometer meters
src/main/resources/application.yml
src/test/java/...  WireMock-backed integration tests
wiremock/mappings/ ok, slow, error, flaky stub mappings for docker compose
```