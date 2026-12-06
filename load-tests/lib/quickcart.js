// Shared k6 helpers: Keycloak logins (in setup(), per docs/06) and order placement through the gateway.
import http from 'k6/http';
import { sleep } from 'k6';

export const API = __ENV.API || 'http://localhost:8080/api';
const KEYCLOAK = __ENV.KEYCLOAK || 'http://localhost:8180/realms/quickcart';

// Password grant on the confidential load-test client, in batches so 1,000 logins take seconds, not minutes.
// Returns tokens in user order; throws if any login fails (a load test with missing users measures nothing).
export function login(usernames, batch = 50) {
  const secret = __ENV.LOADTEST_CLIENT_SECRET;
  const password = __ENV.SEED_USER_PASSWORD;
  if (!secret || !password) throw new Error('LOADTEST_CLIENT_SECRET and SEED_USER_PASSWORD must be set (.env)');
  const tokens = [];
  for (let i = 0; i < usernames.length; i += batch) {
    const reqs = usernames.slice(i, i + batch).map((u) => ({
      method: 'POST',
      url: `${KEYCLOAK}/protocol/openid-connect/token`,
      body: { grant_type: 'password', client_id: 'quickcart-loadtest', client_secret: secret, username: u, password },
      params: { tags: { name: 'keycloak-token' }, timeout: '30s' },
    }));
    http.batch(reqs).forEach((r, j) => {
      // A reset connection (status 0) is retried a few times: Keycloak drops some while the box is busy.
      for (let attempt = 1; r.status === 0 && attempt <= 3; attempt++) {
        sleep(attempt);
        r = http.request(reqs[j].method, reqs[j].url, reqs[j].body, reqs[j].params);
      }
      if (r.status !== 200) throw new Error(`login ${usernames[i + j]} -> ${r.status} ${r.body}`);
      tokens.push(r.json('access_token'));
    });
  }
  return tokens;
}

// ~650 m from the Gachibowli store (the flash-sale store), same point as load-tests/smoke.sh.
export const NEAR_GACHIBOWLI = { lat: 17.445, lng: 78.352 };

// One attempt. Pass the same idempotencyKey to retry an order: the server answers a repeat with the first result.
export function placeOrder(token, items, { dropoff = NEAR_GACHIBOWLI, paymentMethodToken = 'tok_visa', tags = {},
  idempotencyKey = crypto.randomUUID() } = {}) {
  return http.post(`${API}/orders`, JSON.stringify({ dropoff, items, paymentMethodToken }), {
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${token}`,
      'Idempotency-Key': idempotencyKey,
    },
    tags: Object.assign({ name: 'POST /orders' }, tags),
    timeout: '30s',
    responseCallback: http.expectedStatuses(202, 409),   // 409 OUT_OF_STOCK is a correct answer in a flash sale
  });
}

// What a client app does: retry 429/503/504/network errors after Retry-After (+ jitter) with the SAME key, until a
// definite answer (202 accepted, 409 out of stock) or the deadline. Returns { res, attempts, ms, outcome }.
export function placeOrderWithRetries(token, items, deadlineMs, options = {}) {
  const key = crypto.randomUUID();
  const started = Date.now();
  let attempts = 0;
  for (;;) {
    attempts++;
    const res = placeOrder(token, items, Object.assign({}, options, { idempotencyKey: key }));
    const outcome = res.status === 202 ? 'ACCEPTED' : problemCode(res);
    const definite = res.status === 202 || outcome === 'OUT_OF_STOCK';
    const retryable = res.status === 0 || res.status === 429 || res.status === 503 || res.status === 504;
    if (definite || !retryable || Date.now() - started > deadlineMs) {
      return { res, attempts, ms: Date.now() - started, outcome, definite };
    }
    const after = parseFloat(res.headers['Retry-After'] || '1');
    sleep(after * (0.5 + Math.random()));                       // jitter: do not come back as one wave
  }
}

export function problemCode(res) {
  try {
    return res.json('code') || `HTTP_${res.status}`;
  } catch (e) {
    return `HTTP_${res.status}`;
  }
}
