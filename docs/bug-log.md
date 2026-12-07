# Bug and issue log

Every bug, spec error and process failure found while building QuickCart, with root cause, fix, and what stops it
from coming back. "Guard" names a test or check that fails if the bug returns. Where a guard was checked by
mutation (re-introducing the bug and watching the guard fail), it says so.

Status: **all entries resolved** except where marked *open* (one: B21 root cause unknown, mitigated).

## Summary

| # | Phase | Area | Bug | Guard |
|---|---|---|---|---|
| B1 | 0.2 | infra | Any service user could connect to any database | `make check-isolation` (negative control verified) |
| B2 | 0.2 | infra | `rider.locations.DLT` topic missing | kafka-init topic list |
| B3 | 0.2 | infra | 1-hour location retention not effective | topic config `segment.ms` |
| B4 | 0.2 | infra | Postgres healthcheck passed while init was still running | compose healthcheck over TCP |
| B5 | 0.3 | contracts | A message missing a list field failed to deserialize → DLT | `EnvelopeJsonTest.missingListField_becomesEmptyList` |
| B6 | 0.3 | contracts | "Add fields only" evolution rule was incomplete (primitives) | rule in `03-events.md` |
| B7 | 0.4 | messaging | **Spec bug:** row-lock relays publish one key's events out of order | `OutboxRelayConcurrencyIT` (old design fails 6/6) |
| B8 | 0.4 | messaging | **Spec bug:** `order by created_at` undefined within a transaction | `seq` identity column; same IT |
| B9 | 0.4 | messaging | Wrong claim in my own code comment about DLT partitions | `KafkaDefaultsIT` dead-letter test |
| B10 | 1.4 | messaging | New consumer groups started at `latest` and skipped a command | `KafkaDefaultsIT` asserts the default |
| B11 | 1.3 | order | **Spec issue:** stale saga replies threw → retries + DLT of harmless duplicates | `OrderTest` STALE cases |
| B12 | 1.5 | order | Concurrent replies for one order could lose an update | `SagaFlowIT` concurrent compensation acks (mutation-verified) |
| B13 | 1.2 | inventory | Multi-row stock updates could deadlock; read-check-write oversells | `ReservationIT` (both mutation-verified) |
| B14 | 1.6/1.7 | config | Unset `PSP_WEBHOOK_SECRET` bound as literal text; app started | `WebhookSecretRequiredTest` ×2 (mutation-verified) |
| B15 | 1.7 | payment | JDK client's h2c upgrade reset by Jetty: every PSP call looked like an outage | `PaymentFlowIT` (WireMock) |
| B16 | 1.7 | payment | Text-block SQL concatenation produced `returningid` | `PaymentFlowIT` |
| B17 | 1.7 | payment | Append-only trigger error surfaced as `BadSqlGrammarException` | `PaymentFlowIT` asserts `DataIntegrityViolationException` |
| B18 | 1.7 | tests | `NewTopic` bean name clashed with the `PaymentEvents` component | context starts in every IT |
| B19 | 1.9 | simulator | A `JsonMapper` @Bean replaced Boot's and broke ProblemDetail JSON | `RiderSimulatorIT` asserts top-level `code` |
| B20 | 1.3–1.5 | tests | Tests that could not fail (wrong probe, weak concurrency test, unit test failing for the wrong reason) | replaced; each new test mutation-verified |
| B21 | 1.7 | tests | *Open:* MockPspIT got HTML instead of JSON in one full build | diagnostics in the test; not reproduced since |
| B22 | 1.7 | process | Commit `550fc91` made while the full build was red | commits gated on `verify &&` |
| B23 | 1.x | process | Mutation runs gave false results (missing `-am`, zsh variable-as-command) | baseline-must-pass rule |
| B24 | 1.10 | environment | Smoke runs "hung": the laptop slept mid-run | smoke uses server time, curl timeouts, `caffeinate -s` |
| B25 | 1.7 → 2.3 | correctness (latent) | A void answered by *any* 404 marked the payment VOIDED ("nothing held") | only the PSP's `AUTHORIZATION_NOT_FOUND` code counts; test with and without it |
| B26 | 2.3 | test | Resolver ITs all "PSP unavailable": stubs expected `:` but the client sent `%3A` | stubs accept both; mock-psp test proves it decodes `%3A` |
| B27 | 2.7 | data (found by the checker) | A CAPTURED payment with no order in the dev database | left by the 1.7 manual check; kept (ledger is append-only); explained, not hidden |
| B28 | 3.2 | infra | Keycloak answered every token request from the host with `HTTPS required` | realm `sslRequired: none` (local realm only), smoke logs in on every run |
| B29 | 1.8 → 3.3 | messaging (latent) | `@KafkaListener(id=…)` made the listener id the **consumer group**: dispatch's pings ran in group `rider-locations` | `idIsGroup = false`; ITs assert every container's group is the service name |
| B30 | 3.4 | gateway | Browser CORS preflight for `/api/track/**` failed: the route matches GET only, so OPTIONS matched no route | `globalcors.add-to-simple-url-handler-mapping`; `GatewayIT` preflight test (fails without it) |
| B31 | 3.5 (test) | tracking tests | `TwoInstancesIT` failed once in a full build: instance A got partitions 48s after start | wait for A's assignment before publishing; test session timeout 6s |
| B32 | 4.2 | order ← inventory (cold start) | 3 of 4 concurrent orders right after a restart: 503 `INVENTORY_UNAVAILABLE`, cause not logged anywhere | cause now logged; measured: first `/prices` calls took 0.85–1.45s vs a 500ms client budget; warm-up before load tests; options documented |
| B33 | 4.2 | saga after restart | orders placed just after an order-service restart were cancelled `STOCK_TIMEOUT` although inventory answered | not a consistency bug (late reply compensated); the restarted consumer got partitions ~30s later — investigated in chaos C5 |
| B34 | 4.3 | mock-psp | Container crash-looped: `No implementation of the random number generator algorithm "L64X128MixRandom"` | `ThreadLocalRandom`-backed `RandomGenerator` (java.base only, thread-safe); `PspConfigRandomTest` |
| B35 | 4.3 | build | `make images` ran every IT although it passed `-DskipTests`; one (`DeadLetterAdminIT`) failed under the load of 8 starting containers | `-DskipITs` too; the test now fails with the endpoint's answer instead of an NPE |
| B36 | 4.4 | dispatch | Orders stuck in RIDER_ASSIGNED / PICKED_UP forever, riders "busy" (6 in the first flash run) | Repeat of a successful accept/pickup/deliver succeeds again, no event (ADR-0015); `DispatchIT` retry test |
| B37 | 4.4 | gateway | A burst turned away every buyer for 10s with `CIRCUIT_OPEN` | Explicit bulkhead (200, no wait), breaker ignores `BulkheadFullException`, 503 `UPSTREAM_BUSY`; `GatewayIT` burst test |
| B38 | 4.4 | infra | Load test: the VM's OOM killer took Kafka; recreating it lost every topic, offset and unconsumed event | Kafka log on a volume, `restart: unless-stopped` on infra; memory budget documented |
| B39 | 4.4 | order + dispatch | Two orders delivered but their payment voided and stock released (`check-invariants`) | Cancel the assignment first; dispatch refuses a cancel after pickup and re-announces; saga pivots forward (ADR-0016) |
| B40 | 4.4 | gateway | Under load some calls got 500 `INTERNAL_ERROR`: `AbortedException: Connection has been closed BEFORE send operation` | Pool retires idle connections (10s) before Tomcat closes them; a closed connection is 502 `UPSTREAM_CONNECTION_CLOSED` + Retry-After (never sent, safe to retry); `ProblemErrorHandlerTest` |
| B41 | 4.5 | order saga + Kafka | Chaos C5: killing one of two order-service instances cancelled 57 orders `STOCK_TIMEOUT` although inventory had reserved (C3: 9 `PAYMENT_TIMEOUT` after a payment restart) | Crashed consumer's partitions idle for the 45s default session timeout > 10s stock timeout. Session timeout 10s / heartbeat 3s in the shared consumer defaults; stock timeout 20s (ADR-0017); `MessagingAutoConfigurationTest`; C5 re-run |
| B42 | 4.5 | tracking | `./mvnw verify`: "Surefire is going to kill self fork JVM … 30 seconds after System.exit(0)" in tracking-service; in production every shutdown would hang 30s | Graceful shutdown waited for open SSE streams, which never end on their own. `SseHub` is a `SmartLifecycle` stopping before the graceful-shutdown phase and ends every stream; clients reconnect with backoff; `SseHubTest` |
| B43 | perf | messaging | First wake-on-commit build (ADR-0019): trace volume jumped, Tempo OOM-killed, Keycloak killed, load test collapsed | The OpenTelemetry agent propagates the submitting thread's context into executor tasks, so each relay pass became spans of the order that committed. Pass submitted under `Context.root()`; lgtm CPU back to normal |
| B44 | perf | measurement | Load results swung from 451/451 to 0/291 accepted for identical code and settings; a cold restart of all containers did not help | Not the code: macOS had 8.8 GB of 10 GB swap in use and the Docker VM was mostly paged out to the host's SSD (VM load average 32 at idle). Docker Desktop restarted before every run, runs ordered baseline/new/new/baseline; earlier contaminated runs discarded |
| B45 | e2e | rider-simulator + dispatch | After Docker restarts mid-run, all 20 simulated riders stayed ASSIGNED to old orders forever: `online` → 409 busy, retried every 2 s; every new order waited for a rider until its 10-minute deadline (`make e2e` smoke timed out) | Was a "known limitation". Dispatch `GET /riders/{id}/assignment` returns the held order; the simulator resumes it (to the store, or to the customer if picked up). `DispatchIT`, 3 `SimulatedRiderTest` cases; the 20 stuck riders recovered on the live stack |

## Details

### B1 — Database-per-service was not enforced (0.2)
- **Symptom:** `order_svc` could open `payment_db`, and so on: "one database per service" existed only on paper.
- **Root cause:** Postgres grants `CONNECT` on every new database to `PUBLIC`. Separate databases do not isolate anything by themselves.
- **Fix:** `REVOKE CONNECT ON DATABASE <db> FROM PUBLIC` for all four (`infra/postgres/init.sql`); owners keep access.
- **Guard:** `infra/check-db-isolation.sh` (`make check-isolation`) tries all 16 user × database combinations.
  Verified both ways: passes on the real setup, fails after `GRANT CONNECT ON DATABASE payment_db TO order_svc`.

### B2 — Missing dead-letter topic for locations (0.2)
- **Symptom:** `rider.locations.DLT` was not created; a poison ping would have had nowhere to go.
- **Fix:** created by `kafka-init` with the other `.DLT` topics.

### B3 — Location retention not effective (0.2)
- **Root cause:** Kafka only deletes *closed* log segments. With the default 7-day segment roll, `retention.ms=1h` did nothing in practice.
- **Fix:** `segment.ms` = 10 minutes on `rider.locations`. Actual retention can run slightly over an hour (documented).

### B4 — Postgres "healthy" before init finished (0.2)
- **Root cause:** during first start the image runs init scripts against a temporary server that listens only on the Unix socket; `pg_isready` over the socket passed then.
- **Fix:** healthcheck over TCP (`pg_isready -h 127.0.0.1`), which only opens after init completes.

### B5 — Missing list field crashed deserialization (0.3)
- **Symptom:** a `StockReservationFailed` without `unavailableSkus` failed to deserialize and would be dead-lettered, breaking "tolerate older messages".
- **Fix:** missing lists become empty lists in the records' compact constructors.
- **Guard:** `EnvelopeJsonTest.missingListField_becomesEmptyList`.

### B6 — Schema evolution rule incomplete (0.3)
- **Root cause:** Jackson 3 rejects a message that lacks a *primitive* field, so "add fields only" breaks old producers if the new field is `int`.
- **Fix:** rule added to `docs/03-events.md`: added fields must be nullable reference types (`Integer`, not `int`).

### B7 — Spec bug: relays lose per-key order (0.4)
- **Symptom:** the spec's relay (`select … for update skip locked limit 200`) with two instances published e.g. `…9, 14, 15, 10…` for one key.
- **Root cause:** row locks split work *by row*; ordering is needed *by key*. Relay A locks rows 1–200 (incl. `ReserveStock` for order X), relay B skips them and locks 201–400 (incl. `ReleaseStock` for X) and can publish first.
- **Fix:** ADR-0007. Rows carry `bucket = floorMod(key.hashCode(), 8)`; a relay takes a bucket with `pg_try_advisory_xact_lock`, sends that bucket's rows in `seq` order, stops at the first failure.
- **Guard:** `OutboxRelayConcurrencyIT` (1,000 rows, 50 keys, 2 relays). The original design failed 6/6 runs; the bucket design passed 5/5. The test first caught it only 2/3 times, so batches were made smaller until it was reliable.

### B8 — Spec bug: `created_at` cannot order rows (0.4)
- **Root cause:** `now()` is fixed for the whole transaction, so e.g. `VoidPayment` and `ReleaseStock` written together share a timestamp.
- **Fix:** `seq bigint generated always as identity`; the relay orders by `seq`.

### B9 — My wrong assumption about dead-letter partitions (0.4)
- **Claim:** "the default recoverer reuses the source partition (0–5), so a 1-partition DLT would fail."
- **Test result:** a mutant using Spring's default routing *passed*: Spring checks the partition exists and lets Kafka choose otherwise. The code comment was corrected; explicit routing kept but documented as not required.
- **Lesson:** verify claims in comments with a test, the same way as code.

### B10 — Consumers skipped messages published before they joined (1.4)
- **Symptom:** in the first end-to-end run, inventory never reserved stock for the first order.
- **Root cause:** a new consumer group starts at `auto.offset.reset=latest` (Kafka's default). The `ReserveStock` was written before inventory's group was assigned partitions, so it was skipped forever. The library's ITs set `earliest` in their own config and masked it.
- **Fix:** `MessagingKafkaAutoConfiguration` defaults consumers to `earliest` unless configured (`ee9d25b`). Safe because consumers are idempotent.
- **Guard:** `KafkaDefaultsIT` now asserts the library default, and the test config no longer sets it. Verified by deleting the group and watching it reprocess.

### B11 — Spec issue: stale replies threw (1.3)
- **Root cause:** the spec's `IllegalStateTransition` on a reply that doesn't fit the state would make the listener retry 3× and dead-letter a harmless duplicate or late reply.
- **Fix:** `Order.apply` returns a `Transition` with outcome `STALE` (also `ACK`, `LATE`, `ALERT`); logged and counted, never thrown. Docs updated.
- **Guard:** `OrderTest` (47 cases, parameterized transition table).

### B12 — Lost updates between concurrent saga replies (1.5)
- **Root cause:** replies for one order arrive on three topics (inventory, payment, dispatch), so two listener threads can process them at once. Two compensation acks both read `pending = {VOID_PAYMENT, RELEASE_STOCK}`, each removes one, last write wins → one ack lost → order stuck in CANCELLING.
- **Fix:** every reply, even an ack or stale one, bumps `orders.version` with an optimistic check; the loser gets `OptimisticLockingFailureException`, rolls back (dedupe row too) and is redelivered.
- **Guard:** `SagaFlowIT` sends three compensation acks in parallel, repeatedly; removing the version check loses an ack in the first round (mutation-verified).

### B13 — Deadlock and oversell risks in stock updates (1.2)
- **Deadlock:** a multi-row `UPDATE … FROM` locks rows in an unspecified order; two orders for {A, B} and {B, A} can deadlock. Fix: update one SKU at a time in SKU order everywhere (reserve, release, commit, expire).
- **Oversell:** read-check-write lets two buyers both see 1 unit. Fix: conditional `UPDATE … SET reserved = reserved + ? WHERE on_hand - reserved >= ?`; plus a `CHECK (reserved <= on_hand)` backstop.
- **Guard:** `ReservationIT`: 200 concurrent buyers for 100 units → exactly 100 succeed; opposite-order test. Both mutants caught (read-check-write oversells, stopped only by the CHECK; removing the sort deadlocks).

### B14 — Missing secret did not stop startup (1.6 / 1.7)
- **Symptom:** with `PSP_WEBHOOK_SECRET` unset, mock-psp started and signed webhooks with the HMAC key `"${PSP_WEBHOOK_SECRET}"`.
- **Root cause:** an unresolvable `${VAR}` placeholder (no default) is left as literal text when binding, which satisfies `@NotBlank`.
- **Fix:** `${PSP_WEBHOOK_SECRET:}` (empty default) + `@NotBlank` in mock-psp and payment-service: startup fails with a clear message.
- **Guard:** `WebhookSecretRequiredTest` in both modules loads the real `application.yml`. Mutation-verified: reverting to `${PSP_WEBHOOK_SECRET}` fails the test.

### B15 — HTTP/2 upgrade reset by the server (1.7)
- **Symptom:** every PSP call in tests failed, so every authorization looked like an outage (`PSP_UNAVAILABLE`).
- **Root cause:** the JDK `HttpClient` defaults to HTTP/2 and tries an h2c upgrade on plain HTTP; Jetty (WireMock) answered with `RST_STREAM`.
- **Fix:** pin `HttpClient.Version.HTTP_1_1` for the PSP client (and the simulator's dispatch client).
- **Guard:** every `PaymentFlowIT` test calls WireMock through that client.

### B16 — SQL glued together without a space (1.7)
- **Root cause:** the `COLUMNS` text block has its incidental indentation stripped, so it starts with `id`; the
  `returning` keyword was glued to it without a space (`returningid, order_id, …`). Text blocks also strip
  trailing spaces on each line, so a space at the end of a line cannot be relied on either.
- **Fix:** `""" + " returning " + COLUMNS` with explicit spaces on both sides.

### B17 — Append-only violation looked like a SQL bug (1.7)
- **Root cause:** the trigger's `raise exception` used the default SQLSTATE `P0001`, which Spring translates to `BadSqlGrammarException`.
- **Fix:** `using errcode = 'restrict_violation'` → `DataIntegrityViolationException`, which is what it is.
- **Guard:** `PaymentFlowIT` asserts the exception type and the trigger message for UPDATE and DELETE.

### B18 — Bean name clash in test infrastructure (1.7)
- `NewTopic paymentEvents()` had the same bean name as the `PaymentEvents` component. Renamed to `paymentEventsTopic`.

### B19 — Declaring a `JsonMapper` bean broke error responses (1.9)
- **Symptom:** ProblemDetail rendered as `{"properties":{"code":…}}` instead of a top-level `code`.
- **Root cause:** Boot's mapper backs off when the app defines its own `JsonMapper`; the replacement lacked Boot's customizations, including the ProblemDetail mixin.
- **Fix:** the wire mapper is a constant (`WireJson.MAPPER`), not a bean. Searched all modules; no other one defines a mapper bean.
- **Guard:** `RiderSimulatorIT` asserts `code` at the top level.

### B20 — Tests that could not fail (1.3–1.5)
- A `SagaFlowIT` probe counted `processedReplies` in a way that passed regardless; replaced by checking `orders.version == 8`.
- The first concurrency test for saga replies did not create real contention; replaced with the parallel compensation-acks test, then proven by mutation (B12).
- A contracts unit test meant to check a missing `eventId` failed earlier because its JSON also lacked `version`; fixed so it tests what its name says.
- **Rule since:** every test that protects a concurrency or safety property is mutation-checked.

### B21 — MockPspIT got HTML instead of JSON once (1.7) — *open (mitigated)*
- **Symptom:** in one `clean verify`, all 11 MockPspIT tests failed within milliseconds with `Unexpected character ('<')`: every response body was HTML. The module passed alone, and the full build passed before and after.
- **Root cause:** not established. Something other than the app (or the app's container-level error page) answered on the test's port. The first guess, `localhost` resolving to `::1`, is weak: Java prefers IPv4 by default.
- **Mitigation:** the test calls `127.0.0.1` explicitly; on a non-JSON response it now fails with the status, `Content-Type`, `Server` header and first lines of the body, so a recurrence identifies who answered.
- **Evidence since:** not reproduced in the 5 full `clean verify` builds that followed (2026-12-04/05).

### B22 — Committed while the build was red (1.7, process)
- **What happened:** `./mvnw verify; echo $?; git commit …` committed `550fc91` after verify exited 1, because `echo` reset the exit status.
- **Fix:** commits are gated on the build: `./mvnw … && git commit …`. B21 was the red test; it was fixed in `d46a447`.

### B23 — Mutation runs that proved nothing (1.x, process)
- Running a single module without `-am` failed to resolve sibling modules, so "mutant killed" was a build failure, not a test failure. A zsh variable used as a command did not run at all.
- **Rule since:** the baseline (unmutated) run must pass with the same command before a mutant's failure counts.

### B24 — Smoke test "hung" (1.10, environment)
- **Symptom:** orders appeared stuck at RIDER_ASSIGNED / PICKED_UP for 15 minutes.
- **Root cause:** the Mac entered maintenance sleep mid-run (`pmset -g log`; Hikari "clock leap"; the Docker VM clock froze, so DB timestamps lagged host time). The orders completed on wake.
- **Fix:** smoke sets curl timeouts, reports duration from server-side history, and takes `EXPECT=`; run with `caffeinate -s` on a laptop.

### B25 — Any 404 on a void meant "nothing held" (found in 2.3 design review; latent since 1.7)
- **Symptom:** none observed. Found while writing the resolver's "PSP says not found → safe to fail" rule.
- **Root cause:** `voidPayment` treated `404` from `/v1/voids` as "the PSP has no such authorization" and marked the
  payment `VOIDED`. A 404 also comes from a wrong base URL, a proxy, or a route change: we would stop trying to void
  money that is still held on the customer's card. The resolver's "not found → AUTH_FAILED" had the same risk, worse:
  it would fail an order the customer was charged for.
- **Fix:** mock-psp answers an unknown authorization with problem code `AUTHORIZATION_NOT_FOUND`; payment-service
  trusts only that code, for lookups and voids; any other 404 is "unavailable" and retried later (ADR-0010).
  `voidAnswered404_onlyThePspsOwnCodeMeansNothingIsHeld` and `aLookupThatIsAGeneric404_orA5xx_changesNothing`;
  each fails when the code check is removed.

### B26 — Resolver tests all saw "PSP unavailable" (2.3, test)
- **Symptom:** every resolver IT failed; logs showed `Resolver: PSP unavailable … HTTP 404` even for stubbed keys.
- **Root cause:** `uri("/v1/authorizations/{key}", key)` encodes URI variables strictly, so `paymentId:AUTHORIZE` is
  sent as `paymentId%3AAUTHORIZE`; the WireMock stubs matched the literal `:`. Correct client behaviour, wrong stub.
- **Fix:** stubs match `(:|%3A)`. Because the real PSP must also accept the encoded form, `MockPspIT` sends the
  encoded URI and checks the lookup succeeds. Lesson: a stub that disagrees with the real server hides bugs in both
  directions; test the real server for the same wire format.

### B27 — Captured payment with no order (found by the invariant checker on its first run, 2.7)
- **Symptom:** `captured_without_pickup | b1ba19ff-… | order missing`.
- **Root cause:** in task 1.7 I verified payment-service against the real mock-psp by sending `AuthorizePayment` /
  `CapturePayment` straight to Kafka for made-up order ids (customer `c1`); no order, reservation or assignment
  exists for them. Not a defect in the services.
- **Decision:** left in place. The ledger is append-only by design, and an operator tool that "cleans up" findings
  would hide real ones. A fresh environment (`make down` + volume removal) starts clean. Lesson: verify through the
  real entry point (POST /orders) or mark test data, otherwise it pollutes every later check.

### B28 — "HTTPS required" from Keycloak (3.2, infra)
- **Symptom:** the first password-grant call returned `{"error":"invalid_request","error_description":"HTTPS required"}`.
- **Root cause:** realm `sslRequired: external` allows plain HTTP only from localhost and private addresses. With
  Docker Desktop the host's request reaches the container through Docker's NAT, and Keycloak did not treat the
  source as local.
- **Fix:** `sslRequired: none` in the generated local realm (comment says why). A deployed realm keeps `external`
  behind a TLS-terminating ingress. Two related traps avoided up front: Keycloak 24+ refuses a direct grant for
  users without email/first/last name ("Account is not fully set up"), so the generator sets them; and the realm
  import is `IGNORE_EXISTING`, so a changed realm file needs the container recreated.

### B29 — A listener id silently became the consumer group (latent since 1.8, found in 3.3)
- **Symptom:** a new tracking IT waited 30s for a dispatch event; the log showed `groupId=tracking-dispatch`.
  `kafka-consumer-groups --list` on the dev broker then showed dispatch's location consumer in group
  `rider-locations`, not `dispatch-service`.
- **Root cause:** Spring Kafka uses `@KafkaListener(id)` as `group.id` unless `idIsGroup = false`, overriding the
  service-wide group the lib sets. It worked, but broke the "group = service name" convention, and two services
  using the same listener id would have shared a group and each received only part of the stream, silently.
- **Fix:** `idIsGroup = false` on every listener with an id. Regression guard: `DispatchIT` and `TrackingIT` assert
  every listener container's group id. Side effect on existing environments: dispatch's `dispatch-service` group
  starts reading `rider.locations` from the earliest retained ping (≤ 1h), a short burst of stale positions that
  the next ping overwrites.

### B30 — The tracking page could not open its stream: CORS preflight failed (3.4, gateway)
- **Symptom:** in the browser (Playwright), `fetch('/api/track/…')` failed: "No 'Access-Control-Allow-Origin'
  header" on the preflight. The API calls to `/api/orders` worked.
- **Root cause:** the request has an `Authorization` header, so the browser sends `OPTIONS` first. Gateway CORS is
  applied by route matching; the track route has `Method=GET`, so the OPTIONS request matched no route and got no
  CORS headers. `/api/orders` only worked because its read route has no method predicate. `GatewayIT` tested a
  preflight on `/api/orders` only.
- **Fix:** `globalcors.add-to-simple-url-handler-mapping: true`; `GatewayIT` now preflights the track route (fails
  without the setting, verified). Lesson: drive the real client (a browser) at least once; curl does not do CORS.

### B31 — Flaky two-instance test: a dead group member held the partitions for 45s (test only)
- **Symptom:** passed alone and in one full build, failed in the next: the first event never reached instance B
  within 30s.
- **Root cause (from the consumer logs):** instance B starts (and stops its listeners) before instance A; its
  consumers stopped mid-rebalance (`NotCoordinatorException`, the topics were still being created), so they left the
  group uncleanly and the broker kept them as members until `session.timeout.ms` (45s). A's consumers were assigned
  partitions 48s after A started; the test published at once and waited 30s.
- **Fix:** the test waits until A owns all 6 partitions of each topic before publishing, and test consumers use
  `session.timeout.ms=6000`. Production note: the same 45s stall happens when an instance is killed (not stopped)
  during a deploy — a reason to keep graceful shutdown and to consider a lower session timeout (Phase 4 chaos C-test).
- **Follow-up (4.3):** a full build later failed `TrackingIT`'s throttle test (0 location pushes in 1.5s). Same class
  of race — the test timed a burst without proving the `rider.locations` consumer was live — plus my own slip in the
  fix above: 6s session with the default 3s heartbeat leaves one missed heartbeat before eviction (Kafka's guidance:
  heartbeat ≤ 1/3 of the session). Now heartbeat 2s in tests, and the test first waits for a ping to land, then for
  the throttle window to close, before the measured burst. 3/3 green; the throttle mutant still fails it.

### B32 — 503s after every restart, and no trace of why in the logs (found while building the dashboard)
- **Symptom:** the new HTTP panel showed `POST /orders` 500/503 although every smoke run I had looked at passed —
  I had launched 4 runs in parallel and discarded their output (process slip: never discard output you haven't read).
  Rerun: 3 of 4 concurrent orders → 503 `INVENTORY_UNAVAILABLE`, minutes after `run-apps start`.
- **Diagnosis (Tempo, not guesses):** in both failing traces inventory answered `GET /stores/{id}/prices` with 200,
  but after 1.45s and 0.85s; the SQL only started at +2.03s in both. The order service gives each attempt 500ms (2
  retries), so all attempts timed out. With warm JVMs, 8/8 and then 12/12 concurrent orders succeeded. Cause: first
  execution of that code path — class loading/JIT plus the agent instrumenting classes as they load.
- **Second problem:** `ApiExceptionHandler` returned the 503 without logging the cause — the only evidence was the
  trace. Now logged at WARN with the cause.
- **Decision:** behaviour is as designed (503 + `Retry-After: 2`, client retries with the same Idempotency-Key, so no
  duplicate orders). Mitigations, not built: warm-up traffic before readiness, or a larger first-call budget.
  Load tests run a warm-up stage first. Open observation: 8 rider requests through the gateway recorded no status code
  (client gave up) before 00:21 UTC that day, none since; data was reset with lgtm, so the cause isn't proven.

### B33 — Orders cancelled right after an order-service restart (observation, chaos C5 follow-up)
- Orders placed 2s after order-service restarted were cancelled `STOCK_TIMEOUT` 10s later; `StockReserved` arrived
  after ~30s ("Late StockReserved … sending ReleaseStock"). The restarted instance got its reply partitions ~30s
  after start (group rebalance after the previous instance left), while its timeout scanner was already running.
- Consistency held: the late reservation was released, nothing charged. But every deploy can cancel in-flight orders.
  Options to evaluate in C5: KIP-848 consumer protocol (`group.protocol=consumer`, faster rebalances), static
  membership (`group.instance.id`), or pausing the timeout scanner until partitions are assigned.

### B34 — The PSP mock only worked on a full JDK (found by containerizing)
- **Symptom:** in `make up-all`, mock-psp restarted forever; every other app was fine.
- **Root cause:** `RandomGenerator.of("L64X128MixRandom")` — that algorithm is in the optional `jdk.random` module.
  My JDK has it; the Paketo Liberica JRE (49 modules, checked with `--list-modules`) does not. Second, quieter
  problem: that generator is not thread-safe, yet one bean was shared by all request threads.
- **Fix:** a `RandomGenerator` lambda over `ThreadLocalRandom` (java.base; every other method derives from
  `nextLong()`). `PspConfigRandomTest`: not a `jdk.random` class; bounded values from 8 threads stay in range.
- **Lesson:** "works on my JDK" ≠ works on the runtime image; run the real artifact (the compose profile) early.

### B35 — `-DskipTests` did not skip integration tests; a DLT test failed under load
- `./mvnw -DskipTests install` printed "Tests are skipped" for surefire, then failsafe ran all ITs anyway (failsafe
  3.6.1 in this build; `-DskipITs` does skip them). `run-apps.sh` never hit this because it stops at `package`.
- During that accidental run, with 8 app containers starting on the same Docker VM, `DeadLetterAdminIT` failed once:
  `GET /admin/dlt` returned 500 (`TimeoutException` reading the DLT) and the helper threw an NPE on the missing
  `entries` field. It passed twice when rerun on an idle machine, and in every full build before.
- Fix: `make images` passes `-DskipITs`; the helper now asserts the status and prints the response, so a recurrence
  explains itself. Not "fixed" by retrying: a slow admin read is acceptable, a hidden one is not.

### B36 — A retried rider action stranded the order
- **Symptom:** after the first flash-sale run, 2 orders in RIDER_ASSIGNED and 4 in PICKED_UP for 13+ minutes.
- **Evidence:** dispatch set the assignment ASSIGNED at 01:21:16.049; the simulator's accept got a 5xx through the
  gateway, it retried at 01:21:17.378 and got `409 OFFER_NOT_AVAILABLE` — "No open offer" because it was already
  *its* order. The simulator then went idle; dispatch still had the rider busy. Pickup had the same shape (409
  `INVALID_STATE` "is PICKED_UP").
- **Fix (ADR-0015):** a repeat of a successful action succeeds again for the owning rider, publishing nothing.
  The 6 stranded orders were then finished through the public API as their riders (retrying the same calls).
- **Lesson:** every state-changing endpoint a client may retry must be idempotent; "409 on the second call" is
  only correct when the second call means something different.

### B37 — The gateway's invisible bulkhead opened the breaker
- **Symptom:** in a burst, ~1,950 of 2,000 buyers got 503 `CIRCUIT_OPEN` within the first seconds.
- **Finding:** I made the fallback log the cause it had been discarding: `BulkheadFullException: Bulkhead
  'order-service' is full`. Spring Cloud CircuitBreaker silently wraps each breaker in a semaphore bulkhead
  (enabled when missing, Resilience4j default 25 calls, 0 wait — confirmed in the library's bytecode and with a
  test asserting the registry). Rejections counted as breaker failures, so local saturation read as "order-service
  is down" and the breaker shut everyone out for 10s.
- **Fix:** bulkhead explicit (200, no wait); breaker `ignore-exceptions: BulkheadFullException`; a full bulkhead is
  503 `UPSTREAM_BUSY` with `Retry-After: 1`. `GatewayIT` bursts 32 calls at a 2-call bulkhead: >16 `UPSTREAM_BUSY`,
  never `CIRCUIT_OPEN`, breaker CLOSED; removing `ignore-exceptions` fails it.

### B38 — Resource exhaustion on the laptop, and a broker that forgot
- **Symptoms:** multi-second stalls with no span; then every reservation timed out (`STOCK_TIMEOUT` ×279).
- **Evidence:** the Docker VM (8 CPUs, 7.75 GiB) was at 7.0 GiB used with 1 GiB swap full and ~350k swap-ins; a
  gateway thread dump mid-burst showed all 8 event loops RUNNABLE on ordinary work (RSA JWT checks, OTel
  instrumentation) yet each got ~0.35s of CPU in 5.4s. `docker inspect`: Kafka `OOMKilled=true`, exit 137; `dmesg`:
  the OOM killer had also taken Tempo. With no restart policy Kafka stayed down.
- **Then my mistake:** adding `restart:` changed Kafka's config, so `up` recreated the container; it had no volume,
  so topics, offsets and events already acknowledged to producers were gone. Outboxes stalled ("Topic … not present
  in metadata"), and events published in between were lost by a second recreate — which led straight to B39.
- **Fix:** Kafka log on a named volume (`KAFKA_LOG_DIRS`, verified: topics survive `--force-recreate`);
  `restart: unless-stopped` on infra. The memory budget and the measured limits are in `docs/results.md`.
- **Lesson:** an outbox guarantees delivery only as far as the broker keeps what it acknowledged; a single broker
  without persistence quietly breaks at-least-once.

### B39 — Delivered, then refunded: compensation raced a pickup
- **Found by:** `check-invariants` after B38: two orders CANCELLED (`RIDER_TIMEOUT`) whose assignments were
  DELIVERED, payment VOIDED, reservation RELEASED.
- **Timeline (order …8ff5):** CONFIRMED 01:52:47 → rider delivered over HTTP at 01:55:08 while Kafka was down →
  dispatch's three events waited in its outbox → rider timeout 02:02:47 → saga sent CancelAssignment, VoidPayment
  and ReleaseStock together → dispatch "always acknowledged" the cancel → CANCELLED.
- **Root cause:** a design gap, not the outage: compensation ignored the saga's pivot (after pickup the order can
  only go forward) and the participant that knew (dispatch) acknowledged anyway. Any lag longer than the remaining
  deadline reproduces it.
- **Fix (ADR-0016):** assignment cancelled first and alone; payment/stock only after `AssignmentCancelled`;
  dispatch refuses a cancel after pickup and re-announces OrderPickedUp (+ OrderDelivered); the saga moves
  CANCELLING → PICKED_UP on that. Unit, IT and dispatch tests; 3 mutants killed.
- **The two affected orders** stay as they are in the local database (goods out, payment voided): the invariant
  checker keeps reporting them, which is the point — in production this is a refund-reversal / ops case.

## Known limitations (deliberate, tracked)
- A rider who declined or let an offer expire is never re-offered that order; if every nearby rider passes, the order waits for new riders until the 10-minute search deadline, then fails and is cancelled.
- A payment the PSP keeps answering `PENDING` stays pending (visible in `quickcart.payment.resolver` metrics, not escalated).
- Kafka keeps its log on the `kafkadata` volume (B38): `make down` keeps messages, `make reset` (down -v) discards them.
- mock-psp keeps authorizations in memory: after it restarts, reconciliation of that day reports the earlier
  captures as MISSING_IN_PSP (true from the mock's point of view; a real PSP does not forget).
- The outbox relay sends sequentially (one broker round trip per row); pipelining is the upgrade if load tests need it.
- Load numbers on this laptop are only comparable from a freshly restarted Docker Desktop (B44); the host swaps the VM after a few runs.
