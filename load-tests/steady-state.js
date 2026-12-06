// Steady state (docs/06): constant arrival rate, stepping up through RATES (orders/s, default 5,10,20,30), STAGE
// seconds each (default 45). Random 1–3 items from 8 well-stocked SKUs, dropoffs around Gachibowli, buyers
// shopper1..1000. Each stage is its own scenario, so k6 reports POST /orders latency per rate.
// Run through load-tests/steady-state.sh: it restocks, then reports placed → CONFIRMED per stage from the database.
import { check } from 'k6';
import { login, placeOrder, problemCode } from './lib/quickcart.js';

const RATES = (__ENV.RATES || '5,10,20,30').split(',').map(Number);
const STAGE = parseInt(__ENV.STAGE || '45', 10);
const SKUS = ['BEV-003', 'STAPLE-007', 'DAIRY-004', 'FRUIT-004', 'VEG-002', 'VEG-004', 'STAPLE-008', 'HOME-003'];

const scenarios = {};
const thresholds = {};
RATES.forEach((rate, i) => {
  scenarios[`rate_${rate}`] = {
    executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration: `${STAGE}s`, startTime: `${i * STAGE}s`,
    preAllocatedVUs: Math.max(20, rate * 4), maxVUs: rate * 20, tags: { stage: `rate_${rate}` },
  };
  // Listed so the summary shows each stage; the pass/fail verdict is the stage table in results.md.
  thresholds[`http_req_duration{stage:rate_${rate}}`] = ['p(95)>=0'];
  thresholds[`checks{stage:rate_${rate}}`] = ['rate>=0'];
});

export const options = { setupTimeout: '300s', scenarios, thresholds,
  summaryTrendStats: ['med', 'p(90)', 'p(95)', 'p(99)', 'max'] };

export function setup() {
  return { tokens: login(Array.from({ length: 1000 }, (_, i) => `shopper${i + 1}`)) };
}

export default function (data) {
  const token = data.tokens[Math.floor(Math.random() * data.tokens.length)];
  const n = 1 + Math.floor(Math.random() * 3);
  const picked = [...SKUS].sort(() => Math.random() - 0.5).slice(0, n);
  const items = picked.map((sku) => ({ sku, quantity: 1 }));
  const dropoff = { lat: 17.4401 + (Math.random() - 0.5) * 0.02, lng: 78.3489 + (Math.random() - 0.5) * 0.02 };
  const res = placeOrder(token, items, { dropoff });
  check(res, { accepted: (r) => r.status === 202 });
  if (res.status !== 202) console.warn(`${res.status} ${problemCode(res)}`);
}
