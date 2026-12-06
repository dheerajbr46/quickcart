// Flash sale (docs/06): VUS buyers (default 2,000) each try to buy 1 × FLASH-001 at the Gachibowli store, which
// has exactly 100 available. Arrivals are spread over RAMP seconds (default 10).
// Each buyer behaves like the app would: a 429/503/504 is retried after Retry-After with the same Idempotency-Key,
// until a definite answer (accepted / out of stock) or DEADLINE seconds (default 60).
// Run it through load-tests/flash-sale.sh, which resets the stock first and checks the databases afterwards:
// the HTTP answers alone cannot prove "no oversell" (POST /orders only quotes availability; the reservation
// happens later, in the saga).
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { login, placeOrderWithRetries } from './lib/quickcart.js';

const VUS = parseInt(__ENV.VUS || '2000', 10);
const SHOPPERS = parseInt(__ENV.SHOPPERS || '1000', 10);   // realm users shopper1..N (infra/keycloak/gen-realm.py)
const RAMP = parseFloat(__ENV.RAMP || '10');
const DEADLINE_MS = parseFloat(__ENV.DEADLINE || '60') * 1000;

const outcomes = new Counter('flash_outcomes');            // final answer per buyer, tagged by outcome
const attemptsPerBuyer = new Trend('flash_attempts');
const timeToAnswer = new Trend('flash_time_to_answer', true);   // first try → definite answer, retries included

export const options = {
  setupTimeout: '300s',
  scenarios: {
    flash: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: '3m' },
  },
  summaryTrendStats: ['min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    // Every buyer gets a definite answer (accepted or out of stock) within the deadline.
    'checks{check:definite answer}': ['rate==1'],
    // Per-outcome counts appear in the summary only for metrics named in thresholds; these always pass.
    'flash_outcomes{outcome:ACCEPTED}': ['count>=0'],
    'flash_outcomes{outcome:OUT_OF_STOCK}': ['count>=0'],
  },
};

export function setup() {
  const users = Array.from({ length: Math.min(VUS, SHOPPERS) }, (_, i) => `shopper${i + 1}`);
  const t0 = Date.now();
  const tokens = login(users);
  console.log(`logged in ${tokens.length} shoppers in ${((Date.now() - t0) / 1000).toFixed(1)}s`);
  return { tokens };
}

export default function (data) {
  sleep(Math.random() * RAMP);                                 // arrivals spread over the ramp window
  const vu = exec.vu.idInTest;
  const token = data.tokens[(vu - 1) % data.tokens.length];    // ≤ VUS/SHOPPERS orders per user: under the burst of 10
  const r = placeOrderWithRetries(token, [{ sku: 'FLASH-001', quantity: 1 }], DEADLINE_MS);
  outcomes.add(1, { outcome: r.outcome });
  attemptsPerBuyer.add(r.attempts);
  if (r.definite) timeToAnswer.add(r.ms, { outcome: r.outcome });
  check(r, { 'definite answer': (x) => x.definite });
  if (!r.definite) console.warn(`VU ${vu}: no answer after ${r.attempts} attempts: ${r.res.status} ${String(r.res.body).slice(0, 160)}`);
}
