# ADR-0010: PSP retries, circuit breaker and one resolver for every unknown payment outcome
Status: Accepted (extends step 6 of the AuthorizePayment flow in docs/services/payment-service.md)

## Context
A PSP call can end three ways: an answer (2xx accepted, 4xx refused), or no answer (5xx, timeout, connection error).
"No answer" does not mean "not done": the PSP may have authorized the card and the response was lost. The spec asks
for retry + circuit breaker on the client and a resolver for `AUTH_PENDING`/`AUTH_UNKNOWN`. Three questions were open:
1. What is retried, and in what order are retry and breaker composed?
2. What counts as "the PSP says not found"? The resolver *fails* a payment on it, so a false positive loses an order
   the customer was charged for.
3. Capture and void have the same problem (a lost webhook, a timed-out call, a crash after our commit) but the spec's
   resolver only covers authorizations.

## Options
- Retry on every non-2xx / on exceptions only / **only on "unavailable" (5xx, timeout, I/O)**.
- Retry outside the breaker (each attempt counted) / breaker outside retry (one logical call counted).
- "Not found" = any 404 / **a 404 with the PSP's own problem code**.
- Resolver for authorizations only / **one resolver for every non-terminal status**.

## Decision
- **Retry(3 attempts, 200 ms × 2 backoff) wraps CircuitBreaker(20-call window, 50 %, 10 s open)**, around one HTTP
  attempt. Only `Unavailable` is retried: a 4xx is the PSP's answer, retrying it changes nothing. Retrying is safe
  only because every attempt carries the same `Idempotency-Key` (`paymentId:OPERATION`); the PSP returns the
  original result for a repeated key. Every attempt is written to `payment_attempt`, so retries are visible.
  Each attempt is recorded by the breaker, so a dead PSP opens it after ~4 commands; an open breaker answers
  `Unavailable(CIRCUIT_OPEN)` without a network call, and the payment goes to `AUTH_UNKNOWN` like any other
  unanswered call. The resolver's lookups bypass both (one attempt per pass; the next pass is the retry).
- **"Not found" requires code `AUTHORIZATION_NOT_FOUND`** in mock-psp's 404 problem body. A 404 from a wrong base
  URL, a proxy or a load balancer is treated as "unavailable". The same rule applies to a void answered 404 (before
  this change any 404 marked the payment `VOIDED`).
- **`PaymentResolver`** (every 10 s, batch 50, no row locks) takes `AUTH_UNKNOWN` at once and `AUTH_PENDING`,
  `CAPTURE_PENDING`, `VOID_PENDING` once untouched for 30 s, and looks up the authorization by key:

  | PSP says | our status | action |
  |---|---|---|
  | not found | AUTH_PENDING/UNKNOWN | → AUTH_FAILED (`PSP_UNAVAILABLE`); nothing was held |
  | not found | VOID_PENDING | → VOIDED (`NOT_AT_PSP`) |
  | AUTHORIZED | AUTH_PENDING/UNKNOWN | → AUTHORIZED (+ store the PSP reference) |
  | AUTHORIZED | VOID_PENDING / CAPTURE_PENDING | send the void / capture again (same key) |
  | DECLINED | awaiting / VOID_PENDING | → AUTH_FAILED / VOIDED |
  | CAPTURED | CAPTURE_PENDING | → CAPTURED + journal |
  | VOIDED | VOID_PENDING | → VOIDED |
  | PENDING | VOID_PENDING | send the void (the PSP lets a void overtake a pending authorization) |
  | PENDING | other | wait for the webhook |
  | lookup failed | any | nothing; next pass |
- Webhooks and the resolver apply outcomes through one class (`PaymentOutcomes`), each a compare-and-set on status,
  so whichever arrives second changes nothing and emits nothing.

## Consequences
+ A lost response, a lost webhook, a crash between our commit and the PSP call, and a void sent before the PSP
  reference was known all converge without a human.
+ No row locks in the resolver: two instances may look up the same payment, but only one transition wins.
- Up to 3 × timeout (6 s) + backoff of latency on a command thread when the PSP is down; the breaker bounds how
  long that lasts. Acceptable for a Kafka consumer; it would not be for a synchronous API.
- A payment the PSP keeps answering `PENDING` stays pending; it is visible in the resolver metrics
  (`quickcart.payment.resolver{status,outcome}`), not escalated yet.
- The error code is now part of the PSP contract. A real PSP integration would need its own mapping.
