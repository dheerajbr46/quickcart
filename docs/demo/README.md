# Demo recordings (2026-12-06, laptop stack via `make up-all`)

## Happy path
- `video/happy-path.webm` — browser: Keycloak login as customer1, "Place a demo order", live tracking over SSE
  (rider moving on the map) until Delivered, ~25 s end to end.
- `happy-1-PENDING.png` … `happy-4-DELIVERED.png` — one frame per status.
- `scenarios.txt` §1 — the same flow through the API with the server-side status history:
  PENDING → STOCK_RESERVED → CONFIRMED → RIDER_ASSIGNED → PICKED_UP → DELIVERED.

## Negative scenarios (API) — `scenarios.txt`, re-record with `make demo`
| # | Scenario | Result |
|---|---|---|
| 2 | Card declined | 202, then STOCK_RESERVED → CANCELLING → CANCELLED (`PAYMENT_DECLINED`), stock released |
| 3 | Out of stock | 409 `OUT_OF_STOCK` up front; a race lost after the 202 is cancelled `STOCK_UNAVAILABLE` (flash sale) |
| 3b, 6 | Quantity > 10, no items | 400 `VALIDATION_FAILED` |
| 4 | Unknown SKU | 422 `PRODUCT_NOT_AVAILABLE` |
| 5 | Drop-off outside every store's radius | 422 `NO_STORE_IN_RANGE` |
| 7 | Same Idempotency-Key twice / with a different body | same orderId (one order, one charge) / 422 `IDEMPOTENCY_KEY_REUSED` |
| 8–10 | No token / rider token / someone else's order | 401 / 403 / 404 (no existence leak) |
| 11 | 15 orders in a burst by one customer | 10 accepted (burst), 5 × 429 with Retry-After |

## Negative scenarios (infrastructure) — `chaos-C1.txt` … `chaos-C6.txt`, re-run with `make chaos`
Payment service killed, PSP timeouts/errors (breaker), duplicate webhooks + consumer restart, Postgres frozen,
order-service instance killed, settlement lines dropped (reconciliation). Summary table: [../results.md](../results.md).
Flash-sale oversell attempt: `load-tests/flash-sale.sh` (results.md).
