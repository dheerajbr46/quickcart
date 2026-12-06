// Records the happy path in a browser: log in to Keycloak as customer1 on the tracking page (:8085), place a demo
// order and follow it live (SSE) until DELIVERED. Writes docs/demo/video/*.webm and one screenshot per status.
// The password comes from the environment (SEED_USER_PASSWORD, as in load-tests/smoke.sh), never from this file.
//   set -a; . ./.env; set +a; NODE_PATH=<dir with playwright> node load-tests/demo/record-happy-path.mjs
import { createRequire } from 'node:module';
import { mkdirSync, renameSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const out = join(root, 'docs', 'demo');
const password = process.env.SEED_USER_PASSWORD;
if (!password) throw new Error('SEED_USER_PASSWORD not set (source .env)');
mkdirSync(join(out, 'video'), { recursive: true });

const browser = await chromium.launch();
const ctx = await browser.newContext({ viewport: { width: 1280, height: 760 },
  recordVideo: { dir: join(out, 'video'), size: { width: 1024, height: 608 } } });
const page = await ctx.newPage();
await page.goto(process.env.TRACKING_URL || 'http://localhost:8085/');
await page.click('#login');
await page.fill('#username', 'customer1');
await page.fill('#password', password);
await page.click('#kc-login');
await page.waitForSelector('#place:visible', { timeout: 30000 });
await page.waitForTimeout(1500);
await page.click('#place');

const seen = [];
const t0 = Date.now();
while (Date.now() - t0 < 150000) {
  // The pill shows friendly text; its class carries the status ("pill CONFIRMED").
  const s = ((await page.getAttribute('#status', 'class').catch(() => '')) || '').replace('pill', '').trim();
  const err = ((await page.textContent('#error').catch(() => '')) || '').trim();
  if (err) { console.log(`page error: ${err}`); break; }
  if (s && !seen.includes(s)) {
    seen.push(s);
    await page.waitForTimeout(300);   // let the map/timeline render the new state
    await page.screenshot({ path: join(out, `happy-${seen.length}-${s.replace(/\W+/g, '_')}.png`) });
    console.log(`${((Date.now() - t0) / 1000).toFixed(1)}s  ${s}`);
  }
  if (/DELIVERED|CANCELLED/.test(s)) break;
  await page.waitForTimeout(250);
}
await page.waitForTimeout(3000);
const video = await page.video().path();
await ctx.close();
await browser.close();
renameSync(video, join(out, 'video', 'happy-path.webm'));
console.log(`statuses: ${seen.join(' -> ')}`);
if (!seen.includes('DELIVERED')) process.exit(1);
