// Browser checks of sign-in and token handling (ADR-0021) against the running stack (`make up-all`), as a customer
// uses the tracking page: login, reload without the password form, one refresh for parallel callers, refused
// refresh with and without a Keycloak session. Exit 1 if any check fails. The password comes from the environment
// (SEED_USER_PASSWORD, from .env) and is never printed.
//   make e2e            (installs Playwright from load-tests/e2e/package.json on first use)
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const BASE = process.env.TRACKING_URL || 'http://localhost:8085/';
if (!process.env.SEED_USER_PASSWORD) throw new Error('SEED_USER_PASSWORD not set (source .env)');

let failed = 0;
const ok = (name, cond, extra = '') => {
  if (!cond) failed++;
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name} ${extra}`);
};

const browser = await chromium.launch();
const page = await (await browser.newContext()).newPage();
const tokenCalls = [];
page.on('request', (r) => { if (r.url().includes('/openid-connect/token')) tokenCalls.push(r.postData() || ''); });
const grants = () => tokenCalls.map((body) => new URLSearchParams(body).get('grant_type'));
const expireAccessToken = (refresh) => page.evaluate((r) => {
  auth.expiresAt = 0;
  if (r) auth.refresh = r;
  accessToken().catch(() => {});   // a refused refresh navigates to Keycloak
}, refresh);

try {
  // Sign in with the password form
  await page.goto(BASE);
  await page.click('#login');
  await page.fill('#username', 'customer1');
  await page.fill('#password', process.env.SEED_USER_PASSWORD);
  await page.click('#kc-login');
  await page.waitForSelector('#place:visible', { timeout: 30000 });
  ok('login: signed in', (await page.textContent('#user')) === 'customer1');
  const stored = await page.evaluate(() => JSON.stringify(Object.fromEntries(Object.entries(sessionStorage))));
  ok('no token in sessionStorage', !/eyJ/.test(stored), stored);

  // Reload of a tracked order: silent sign-in (no password form), same order
  await page.click('#place');
  await page.waitForFunction(() => !$('order').hidden || $('error').textContent.trim(), null, { timeout: 15000 });
  const placeError = (await page.textContent('#error')).trim();
  if (placeError) {   // e.g. the demo SKU is sold out after load tests: track the latest order instead
    console.log(`      (demo order not placed: ${placeError}; tracking the latest order)`);
    await page.locator('#orders li').first().click();
    await page.waitForSelector('#order:visible');
  }
  const orderId = await page.evaluate(() => view.orderId);
  await page.goto(BASE + '?order=' + orderId);
  await page.waitForSelector('#place:visible', { timeout: 15000 });
  ok('reload: signed in again without the password form', (await page.textContent('#user')) === 'customer1');
  await page.waitForFunction((id) => view.orderId === id, orderId, { timeout: 15000 });
  ok('reload: same order tracked', true, orderId.slice(0, 8));

  // Two callers needing a refresh at once: one refresh request (refresh tokens are single-use), both get the token
  tokenCalls.length = 0;
  const parallel = await page.evaluate(async () => {
    auth.expiresAt = 0;
    const [a, b] = await Promise.all([accessToken(), accessToken()]);
    return { same: a === b, fresh: auth.expiresAt > Date.now() };
  });
  ok('parallel refresh: exactly one refresh request', grants().filter((g) => g === 'refresh_token').length === 1,
    JSON.stringify(grants()));
  ok('parallel refresh: both callers got the new token', parallel.same && parallel.fresh);
  await page.evaluate(() => loadOrders());
  ok('API works with the refreshed token', true);

  // Refused refresh while the Keycloak session is alive: back in through Keycloak, no password form
  await expireAccessToken('not-a-valid-token');
  await page.waitForURL(/[?&]code=/, { timeout: 15000 });
  await page.waitForSelector('#place:visible', { timeout: 15000 });
  ok('refused refresh, Keycloak session alive: signed in again without the password form',
    (await page.textContent('#user')) === 'customer1');

  // Refused refresh and no Keycloak session: the password form
  await page.context().clearCookies();
  await expireAccessToken('not-a-valid-token');
  await page.waitForSelector('#username', { timeout: 15000 });
  ok('refused refresh, Keycloak session gone: the login form', page.url().includes('/protocol/openid-connect/auth'));

  // Reload with the signed-in hint but no Keycloak session: login button, no redirect loop
  await page.goto(BASE);
  await page.evaluate(() => sessionStorage.setItem('signedIn', '1'));
  await page.goto(BASE);
  await page.waitForSelector('#login:visible', { timeout: 15000 });
  ok('no Keycloak session: silent sign-in falls back to the login button', page.url().startsWith(BASE));
} catch (e) {
  failed++;
  console.log(`FAIL  ${e.message.split('\n')[0]}`);
} finally {
  await browser.close();
}
console.log(failed ? `${failed} check(s) failed` : 'all checks passed');
process.exit(failed ? 1 : 0);
