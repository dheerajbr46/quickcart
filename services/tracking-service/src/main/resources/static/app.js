// QuickCart demo tracking page. No framework: Keycloak login (authorization code + PKCE, public client
// quickcart-web), the API through the gateway, and the SSE stream read with fetch() so the token travels in the
// Authorization header instead of the URL (ADR-0012).
'use strict';

const $ = (id) => document.getElementById(id);
const STATUS_TEXT = {
  PENDING: 'Order placed', STOCK_RESERVED: 'Items reserved', CONFIRMED: 'Payment authorized, packing',
  RIDER_ASSIGNED: 'Rider on the way to the store', PICKED_UP: 'Out for delivery', DELIVERED: 'Delivered',
  CANCELLING: 'Cancelling', CANCELLED: 'Cancelled',
};
let config, auth, map, layers = {}, stream, view = {};

// ---------- auth (PKCE) ----------
const b64url = (bytes) => btoa(String.fromCharCode(...new Uint8Array(bytes))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const randomString = () => b64url(crypto.getRandomValues(new Uint8Array(32)));
const endpoint = (path) => `${config.keycloakUrl}/protocol/openid-connect/${path}`;
const redirectUri = () => location.origin + '/';

async function login() {
  const verifier = randomString(), state = randomString();
  sessionStorage.setItem('pkce', JSON.stringify({ verifier, state }));
  const challenge = b64url(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier)));
  location.assign(endpoint('auth') + '?' + new URLSearchParams({
    client_id: config.clientId, redirect_uri: redirectUri(), response_type: 'code', scope: 'openid',
    code_challenge: challenge, code_challenge_method: 'S256', state }));
}

async function tokenRequest(params) {
  const response = await fetch(endpoint('token'), { method: 'POST', body: new URLSearchParams({ client_id: config.clientId, ...params }) });
  if (!response.ok) throw new Error('Keycloak: ' + response.status + ' ' + await response.text());
  const t = await response.json();
  auth = { access: t.access_token, refresh: t.refresh_token, expiresAt: Date.now() + t.expires_in * 1000,
           claims: JSON.parse(atob(t.access_token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/'))) };
  sessionStorage.setItem('auth', JSON.stringify(auth));   // demo only; a production SPA keeps tokens in memory
}

async function finishLogin() {
  const params = new URLSearchParams(location.search);
  if (!params.has('code')) return;
  const pkce = JSON.parse(sessionStorage.getItem('pkce') || '{}');
  history.replaceState(null, '', location.pathname);
  if (params.get('state') !== pkce.state) throw new Error('Login state mismatch; try again');
  await tokenRequest({ grant_type: 'authorization_code', code: params.get('code'), redirect_uri: redirectUri(), code_verifier: pkce.verifier });
}

async function accessToken() {
  if (auth && Date.now() > auth.expiresAt - 30_000) await tokenRequest({ grant_type: 'refresh_token', refresh_token: auth.refresh });
  return auth.access;
}

function logout() {
  sessionStorage.clear();
  location.assign(endpoint('logout') + '?' + new URLSearchParams({ client_id: config.clientId, post_logout_redirect_uri: redirectUri() }));
}

// ---------- API ----------
async function api(path, options = {}) {
  const response = await fetch(config.apiBaseUrl + path, { ...options,
    headers: { ...options.headers, Authorization: 'Bearer ' + await accessToken() } });
  const body = response.status === 204 ? null : await response.json().catch(() => null);
  if (!response.ok) throw new Error(`${response.status} ${body?.code || ''} ${body?.detail || ''}`.trim());
  return body;
}

async function placeDemoOrder() {
  $('place').disabled = true;
  try {
    const order = await api('/orders', { method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ dropoff: { lat: 17.4450, lng: 78.3520 }, paymentMethodToken: 'tok_visa',
        items: [{ sku: 'DAIRY-001', quantity: 2 }, { sku: 'SNACK-001', quantity: 1 }] }) });
    track(order.orderId);
  } catch (e) { showError(e); } finally { $('place').disabled = false; }
}

async function loadOrders() {
  const orders = await api('/orders?size=8');
  $('orders').replaceChildren(...orders.map((o) => {
    const li = document.createElement('li');
    li.innerHTML = `<span class="id">${o.id.slice(0, 8)}…</span><span>${o.status}</span>`;
    li.onclick = () => track(o.id);
    return li;
  }));
}

// ---------- tracking ----------
async function track(orderId) {
  showError(null);
  stream?.abort();
  view = { orderId, timeline: [] };
  $('order').hidden = false;
  $('timeline').replaceChildren();
  const order = await api('/orders/' + orderId);
  $('total').textContent = `₹${(order.totalMinor / 100).toFixed(2)} · ${order.items.map((i) => `${i.quantity}× ${i.sku}`).join(', ')}`;
  order.history.forEach((h) => addStatus(h.toStatus, h.at));
  placeMarker('store', [order.pickup.lat, order.pickup.lng], '🏪', 'Store');
  placeMarker('home', [order.dropoff.lat, order.dropoff.lng], '🏠', 'Drop-off');
  map.fitBounds([[order.pickup.lat, order.pickup.lng], [order.dropoff.lat, order.dropoff.lng]], { padding: [60, 60] });
  stream = new AbortController();
  follow(orderId, stream.signal, 0);
}

/** Reads the stream; reconnects with backoff until the order is finished (the server closes the stream then). */
async function follow(orderId, signal, attempt) {
  try {
    const response = await fetch(`${config.apiBaseUrl}/track/${orderId}`,
      { headers: { Accept: 'text/event-stream', Authorization: 'Bearer ' + await accessToken() }, signal });
    if (response.status === 404) throw new Error('tracking not ready yet');
    if (!response.ok) throw new Error('stream: ' + response.status);
    setConn('live');
    attempt = 0;
    const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
    let buffer = '';
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += value;
      let cut;
      while ((cut = buffer.indexOf('\n\n')) >= 0) {
        handleEvent(buffer.slice(0, cut));
        buffer = buffer.slice(cut + 2);
      }
    }
  } catch (e) {
    if (signal.aborted) return;
    setConn(e.message);
  }
  if (signal.aborted || ['DELIVERED', 'CANCELLED'].includes(view.status)) { setConn('finished'); return; }
  const delay = Math.min(10_000, 500 * 2 ** attempt);
  setConn(`reconnecting in ${(delay / 1000).toFixed(1)}s`);
  setTimeout(() => follow(orderId, signal, attempt + 1), delay);
}

function handleEvent(raw) {
  let name = 'message', data = '';
  for (const line of raw.split('\n')) {
    if (line.startsWith('event:')) name = line.slice(6).trim();
    else if (line.startsWith('data:')) data += line.slice(5).trim();
  }
  if (!data) return;                                       // heartbeat comment
  const d = JSON.parse(data);
  if (name === 'snapshot') {
    if (d.status) addStatus(d.status, d.statusAt);
    if (d.riderId) view.rider = { etaSeconds: d.etaSeconds, assignedAt: Date.parse(d.assignedAt) };
    if (d.riderLat != null) moveRider(d.riderLat, d.riderLng, d.locationAt);
  } else if (name === 'status') addStatus(d.status, d.at);
  else if (name === 'rider') view.rider = { etaSeconds: d.etaSeconds, assignedAt: Date.now() };
  else if (name === 'location') moveRider(d.lat, d.lng, d.at);
}

/** Updates carry their own time: an older one (duplicate after a reconnect, or reordered) never goes backwards. */
function addStatus(status, at) {
  const time = Date.parse(at);
  if (view.timeline.some((t) => t.status === status)) return;
  view.timeline.push({ status, time });
  view.timeline.sort((a, b) => a.time - b.time);
  const latest = view.timeline[view.timeline.length - 1];
  view.status = latest.status;
  $('status').textContent = STATUS_TEXT[view.status] || view.status;
  $('status').className = 'pill ' + view.status;
  $('timeline').replaceChildren(...view.timeline.map((t) => {
    const li = document.createElement('li');
    li.innerHTML = `<time>${new Date(t.time).toLocaleTimeString()}</time>${STATUS_TEXT[t.status] || t.status}`;
    return li;
  }));
  renderEta();   // not on the next tick: no stale ETA next to "Delivered"
  if (['DELIVERED', 'CANCELLED'].includes(view.status)) { layers.rider?.remove(); delete layers.rider; loadOrders().catch(() => {}); }
}

function moveRider(lat, lng, at) {
  const time = Date.parse(at);
  if (view.locationAt && time < view.locationAt) return;
  view.locationAt = time;
  if (['DELIVERED', 'CANCELLED'].includes(view.status)) return;
  placeMarker('rider', [lat, lng], '🛵', 'Rider');
  (layers.trail ||= L.polyline([], { color: '#0c7c59', weight: 3, opacity: .6 }).addTo(map)).addLatLng([lat, lng]);
}

function placeMarker(key, latlng, emoji, title) {
  if (layers[key]) { layers[key].setLatLng(latlng); return; }
  layers[key] = L.marker(latlng, { title, icon: L.divIcon({ className: 'marker', html: emoji, iconSize: [24, 24] }) }).addTo(map);
}

function renderEta() {
  if (!view.rider || ['PICKED_UP', 'RIDER_ASSIGNED'].indexOf(view.status) < 0) { $('eta').textContent = ''; return; }
  const left = Math.max(0, Math.round((view.rider.assignedAt + view.rider.etaSeconds * 1000 - Date.now()) / 1000));
  $('eta').textContent = `ETA ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}`;
}
setInterval(renderEta, 1000);

const setConn = (text) => { $('conn').textContent = 'stream: ' + text; };
const showError = (e) => { $('error').textContent = e ? String(e.message || e) : ''; };

// ---------- start ----------
(async function start() {
  map = L.map('map').setView([17.4401, 78.3489], 14);
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', { maxZoom: 19, attribution: '© OpenStreetMap contributors' }).addTo(map);
  config = await (await fetch('/config.json')).json();
  $('login').onclick = login;
  $('logout').onclick = logout;
  $('place').onclick = placeDemoOrder;
  $('track-form').onsubmit = (e) => { e.preventDefault(); const id = $('order-id').value.trim(); if (id) track(id).catch(showError); };
  try {
    await finishLogin();
    auth ||= JSON.parse(sessionStorage.getItem('auth') || 'null');
    if (!auth) { $('login').hidden = false; return; }
    $('user').textContent = auth.claims.preferred_username;
    $('logout').hidden = false;
    $('actions').hidden = false;
    $('anon').hidden = true;
    await loadOrders();
    const id = new URLSearchParams(location.search).get('order');
    if (id) await track(id);
  } catch (e) { showError(e); $('login').hidden = false; }
})();
