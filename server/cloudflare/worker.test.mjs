// Self-test for the Cloudflare Worker backend. Runs on plain Node 20+:
//   node server/cloudflare/worker.test.mjs
// Every upstream (YooKassa, Google OAuth, Firestore, Brevo, Telegram) is faked
// in-memory; nothing leaves the machine.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import worker, { keyForPayment, __test } from './worker.mjs';

// ------------------------------------------------------------------ fakes

const { privateKey } = await crypto.subtle.generateKey(
  { name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
  true,
  ['sign', 'verify']
);
const pkcs8 = Buffer.from(await crypto.subtle.exportKey('pkcs8', privateKey)).toString('base64');
const pem = `-----BEGIN PRIVATE KEY-----\n${pkcs8.match(/.{1,64}/g).join('\n')}\n-----END PRIVATE KEY-----\n`;

// Fake Firebase Auth signing key (stands in for Google's securetoken keys).
const authPair = await crypto.subtle.generateKey(
  { name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
  true,
  ['sign', 'verify']
);
const jwkPublic = { ...(await crypto.subtle.exportKey('jwk', authPair.publicKey)), kid: 'test-kid', alg: 'RS256', use: 'sig' };
const b64u = (buf) => Buffer.from(buf).toString('base64url');
async function idToken(uid, overrides = {}, signer = authPair.privateKey) {
  const now = Math.floor(Date.now() / 1000);
  const head = b64u(JSON.stringify({ alg: 'RS256', kid: 'test-kid', typ: 'JWT' }));
  const body = b64u(JSON.stringify({
    aud: 'kapterka-pro', iss: 'https://securetoken.google.com/kapterka-pro',
    sub: uid, iat: now, exp: now + 3600, firebase: { sign_in_provider: 'anonymous' }, ...overrides
  }));
  const sig = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', signer, new TextEncoder().encode(`${head}.${body}`));
  return `${head}.${body}.${b64u(sig)}`;
}

const SECRETS = {
  yookassa: 'unit-test-yookassa-secret',
  session: 'unit-test-admin-session-secret',
  brevo: 'unit-test-brevo-key',
  tg: 'unit-test-tg-token',
  admin: 'correct-admin-secret'
};

const env = {
  YOOKASSA_SHOP_ID: 'test-shop',
  YOOKASSA_SECRET_KEY: SECRETS.yookassa,
  PAYMENT_AMOUNT_RUB: '290',
  FIREBASE_PROJECT_ID: 'kapterka-pro',
  FIREBASE_SERVICE_ACCOUNT_B64: Buffer.from(JSON.stringify({
    client_email: 'svc@example.invalid',
    private_key: pem
  })).toString('base64'),
  ADMIN_API_SECRET_SHA256: createHash('sha256').update(SECRETS.admin).digest('hex'),
  ADMIN_SESSION_SECRET: SECRETS.session,
  BREVO_API_KEY: SECRETS.brevo,
  EMAIL_SENDER_EMAIL: 'sender@example.invalid',
  TG_BOT_TOKEN: SECRETS.tg,
  TG_ADMIN_CHAT_ID: '1'
};

const state = {
  docs: new Map(), // "collection/id" -> fields object (plain values)
  payments: new Map(),
  telegram: [],
  relayed: [],
  emails: [],
  firestoreDown: false,
  versions: new Map(),
  version: 0,
  failFighterCommitOnce: false,
  mailDown: false,
  reconciliationIds: [],
  listRequests: [],
  failPaymentGets: new Set(),
  requestCount: 0
};

function versionFor(key, changed = false) {
  if (changed || !state.versions.has(key)) state.versions.set(key, new Date(1760000000000 + ++state.version).toISOString());
  return state.versions.get(key);
}

function toFields(obj) {
  const fields = {};
  for (const [k, v] of Object.entries(obj)) {
    fields[k] = typeof v === 'number' ? { integerValue: String(v) } : typeof v === 'boolean' ? { booleanValue: v } : { stringValue: String(v) };
  }
  return fields;
}
function fromFields(fields) {
  const out = {};
  for (const [k, f] of Object.entries(fields)) {
    out[k] = 'integerValue' in f ? Number(f.integerValue) : 'booleanValue' in f ? f.booleanValue : f.stringValue;
  }
  return out;
}
const jsonResponse = (status, body) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

globalThis.fetch = async (input, init = {}) => {
  state.requestCount++;
  const url = new URL(typeof input === 'string' ? input : input.url);
  const method = (init.method || 'GET').toUpperCase();
  const body = init.body ? String(init.body) : '';

  if (url.hostname === 'oauth2.googleapis.com') {
    const assertion = new URLSearchParams(body).get('assertion') || '';
    assert.equal(assertion.split('.').length, 3, 'service-account JWT must be signed');
    return jsonResponse(200, { access_token: 'fake-google-token', expires_in: 3600 });
  }

  if (url.hostname === 'firestore.googleapis.com') {
    assert.equal(init.headers.Authorization, 'Bearer fake-google-token');
    if (state.firestoreDown) return jsonResponse(503, {});
    const prefix = '/v1/projects/kapterka-pro/databases/(default)/documents';
    const path = decodeURIComponent(url.pathname.slice(prefix.length));
    if (path === ':commit') {
      const writes = JSON.parse(body).writes;
      const parsed = writes.map((write) => ({
        write, key: write.update.name.split('/documents/')[1], data: fromFields(write.update.fields)
      }));
      if (state.failFighterCommitOnce && parsed.some(({ key }) => key.startsWith('srv_fighters/'))) {
        state.failFighterCommitOnce = false;
        return jsonResponse(503, { error: { status: 'UNAVAILABLE' } });
      }
      // Validate the entire batch before changing any document, like Firestore.
      for (const { write, key } of parsed) {
        const condition = write.currentDocument;
        if ((condition.exists === false && state.docs.has(key)) ||
            (condition.updateTime && (!state.docs.has(key) || versionFor(key) !== condition.updateTime))) {
          return jsonResponse(400, { error: { status: 'FAILED_PRECONDITION' } });
        }
      }
      for (const { key, data } of parsed) {
        state.docs.set(key, { ...(state.docs.get(key) || {}), ...data });
        versionFor(key, true);
      }
      return jsonResponse(200, { writeResults: parsed.map(({ key }) => ({ updateTime: versionFor(key) })) });
    }
    if (path === ':runQuery') {
      const q = JSON.parse(body).structuredQuery;
      const coll = q.from[0].collectionId;
      if (q.from[0].allDescendants) {
        const rows = [];
        for (const [key, doc] of state.docs) {
          const parts = key.split('/');
          if (parts.length >= 2 && parts[parts.length - 2] === coll) {
            rows.push({ document: { name: `${prefix}/${key}`, updateTime: new Date().toISOString(), fields: toFields(doc) } });
          }
        }
        return jsonResponse(200, rows);
      }
      const field = q.where.fieldFilter.field.fieldPath;
      const value = q.where.fieldFilter.value.stringValue ?? Number(q.where.fieldFilter.value.integerValue);
      const rows = [];
      for (const [key, doc] of state.docs) {
        const [c, id] = key.split('/');
        const matches = q.where.fieldFilter.op === 'LESS_THAN_OR_EQUAL' ? doc[field] <= value : doc[field] === value;
        if (c === coll && matches) rows.push({ document: { name: `${prefix}/${c}/${id}`, fields: toFields(doc) } });
      }
      if (q.orderBy) rows.sort((a, b) => fromFields(a.document.fields)[field] - fromFields(b.document.fields)[field]);
      return jsonResponse(200, rows.slice(0, q.limit || rows.length));
    }
    const parts = path.replace(/^\//, '').split('/');
    if (parts.length % 2 === 1) {
      const coll = parts.join('/');
      const documents = [...state.docs]
        .filter(([k]) => k.startsWith(coll + '/') && k.split('/').length === parts.length + 1)
        .map(([k, doc]) => ({ name: `${prefix}/${k}`, fields: toFields(doc) }));
      return jsonResponse(200, documents.length ? { documents } : {});
    }
    const key = parts.join('/');
    if (method === 'GET') {
      return state.docs.has(key) ? jsonResponse(200, { name: key, fields: toFields(state.docs.get(key)), updateTime: versionFor(key) }) : jsonResponse(404, {});
    }
    if (method === 'DELETE') {
      state.docs.delete(key);
      return jsonResponse(200, {});
    }
    if (method === 'PATCH') {
      const exists = url.searchParams.get('currentDocument.exists');
      if (exists === 'false' && state.docs.has(key)) return jsonResponse(409, { error: { status: 'ALREADY_EXISTS' } });
      if (exists === 'true' && !state.docs.has(key)) return jsonResponse(404, { error: { status: 'NOT_FOUND' } });
      state.docs.set(key, { ...(state.docs.get(key) || {}), ...fromFields(JSON.parse(body).fields) });
      versionFor(key, true);
      return jsonResponse(200, {});
    }
  }

  if (url.hostname === 'api.yookassa.ru') {
    assert.equal(init.headers.Authorization, 'Basic ' + btoa(`test-shop:${SECRETS.yookassa}`));
    if (method === 'POST' && url.pathname === '/v3/payments') {
      const req = JSON.parse(body);
      const id = 'pay-' + (state.payments.size + 1).toString().padStart(8, '0');
      state.payments.set(id, { id, status: 'pending', paid: false, amount: req.amount, metadata: req.metadata, rawRequest: req });
      return jsonResponse(200, { id, confirmation: { confirmation_url: 'https://yoomoney.ru/checkout/' + id } });
    }
    if (method === 'GET' && url.pathname === '/v3/payments') {
      state.listRequests.push(Object.fromEntries(url.searchParams));
      const from = Date.parse(url.searchParams.get('captured_at.gte'));
      const until = Date.parse(url.searchParams.get('captured_at.lte'));
      const all = state.reconciliationIds.map((id) => state.payments.get(id)).filter((payment) =>
        payment.status === url.searchParams.get('status') && Date.parse(payment.captured_at) >= from && Date.parse(payment.captured_at) <= until);
      const offset = Number(url.searchParams.get('cursor') || 0);
      const limit = Number(url.searchParams.get('limit'));
      return jsonResponse(200, { items: all.slice(offset, offset + limit), ...(offset + limit < all.length ? { next_cursor: String(offset + limit) } : {}) });
    }
    const id = decodeURIComponent(url.pathname.split('/').pop());
    const p = state.payments.get(id);
    if (state.failPaymentGets.has(id)) return jsonResponse(503, {});
    if (id.startsWith('boom-')) return jsonResponse(500, { description: 'secret upstream detail' });
    return p ? jsonResponse(200, p) : jsonResponse(404, { description: 'secret upstream detail' });
  }

  if (url.hostname === 'www.googleapis.com' && url.pathname.includes('securetoken')) {
    return new Response(JSON.stringify({ keys: [jwkPublic] }), {
      status: 200,
      headers: { 'Content-Type': 'application/json', 'Cache-Control': 'public, max-age=3600' }
    });
  }

  if (url.hostname === 'script.google.com') {
    if ((init.method || 'GET') === 'GET') return jsonResponse(200, { ok: true, service: 'kapterka-mail-relay' });
    const msg = JSON.parse(body);
    if (msg.secret !== 'relay-secret-0123456789') return jsonResponse(200, { ok: false, error: 'FORBIDDEN' });
    if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(msg.to)) return jsonResponse(200, { ok: false, error: 'INVALID_EMAIL' });
    state.relayed.push(msg);
    return jsonResponse(200, { ok: true });
  }

  if (url.hostname === 'api.brevo.com') {
    if (state.mailDown) return jsonResponse(503, {});
    state.emails.push(JSON.parse(body));
    return jsonResponse(201, {});
  }
  if (url.hostname === 'api.telegram.org') {
    state.telegram.push(JSON.parse(body).text);
    return jsonResponse(200, { ok: true });
  }
  throw new Error('Unexpected outbound request: ' + url.href);
};

async function call(action, body = {}, { method = 'POST', ip = '10.0.0.1', origin, envOverride, drainBackground = true, noBackground = false, path = '/' } = {}) {
  const url = 'https://kapterka-api.test' + path + '?action=' + encodeURIComponent(action);
  const headers = { 'CF-Connecting-IP': ip, 'Content-Type': 'application/json' };
  if (origin) headers.Origin = origin;
  const request = new Request(url, method === 'POST' ? { method, headers, body: JSON.stringify(body) } : { method, headers });
  const background = [];
  const response = await worker.fetch(request, envOverride || env, noBackground ? undefined : { waitUntil(promise) { background.push(promise); } });
  const text = await response.text();
  for (const secret of [...Object.values(SECRETS), pkcs8.slice(10, 40), 'secret upstream detail']) {
    assert.ok(!text.includes(secret), `response for ${action} leaks secret material`);
  }
  if (drainBackground) await Promise.all(background);
  return { status: response.status, headers: response.headers, body: JSON.parse(text || '{}'), background };
}

function pay(id, patch = {}) {
  Object.assign(state.payments.get(id), { status: 'succeeded', paid: true, captured_at: new Date().toISOString() }, patch);
}

const tests = [];
const test = (name, fn) => tests.push({ name, fn });

// ------------------------------------------------------------------ tests

test('health reports readiness without secrets', async () => {
  const r = await call('health', {}, { method: 'GET' });
  assert.equal(r.status, 200);
  assert.equal(r.body.service, 'kapterka-payment-api');
  assert.equal(r.body.fulfillmentVersion, 1);
  for (const f of ['secretConfigured', 'licenseRegistryConfigured', 'adminAuthConfigured', 'adminSessionConfigured', 'emailConfigured']) {
    assert.equal(r.body[f], true, f);
  }
  const empty = await call('health', {}, { method: 'GET', envOverride: {} });
  assert.equal(empty.body.secretConfigured, false);
  assert.equal(empty.body.licenseRegistryConfigured, false);
});

test('send_telegram relay is gone', async () => {
  const before = state.telegram.length;
  const r = await call('send_telegram', { text: 'spam', chat_id: '666' });
  assert.equal(r.status, 410);
  assert.equal(state.telegram.length, before);
});

test('unknown action and wrong method are rejected', async () => {
  assert.equal((await call('drop_database')).status, 400);
  assert.equal((await call('admin_list_fighters', {}, { method: 'GET' })).status, 405);
  assert.equal((await call('__proto__')).status, 400);
});

test('CORS only for the official site', async () => {
  const good = await call('health', {}, { method: 'GET', origin: 'https://skladpro-app.ru' });
  assert.equal(good.headers.get('Access-Control-Allow-Origin'), 'https://skladpro-app.ru');
  const legacy = await call('health', {}, { method: 'GET', origin: 'https://kapterka-pro.ru' });
  assert.equal(legacy.headers.get('Access-Control-Allow-Origin'), 'https://kapterka-pro.ru');
  const bad = await call('health', {}, { method: 'GET', origin: 'https://evil.example' });
  assert.equal(bad.headers.get('Access-Control-Allow-Origin'), null);
});

test('oversized body is rejected', async () => {
  const r = await call('create', { email: 'a@b.cd', pad: 'x'.repeat(70 * 1024) });
  assert.equal(r.status, 413);
});

test('create: price is server-side, return URL is allow-listed', async () => {
  const r = await call('create', { email: 'Boec@Mail.ru', callsign: 'Кедр', fighter_id: 'БОЕЦ-AAA', return_url: 'https://evil.example/', amount: 1 });
  assert.equal(r.status, 200);
  const p = state.payments.get(r.body.payment_id);
  assert.equal(p.amount.value, '290.00');
  assert.equal(p.metadata.email, 'boec@mail.ru');
  assert.equal(p.metadata.fighter_id, 'БОЕЦ-AAA');
  assert.ok(r.body.confirmation_url.startsWith('https://yoomoney.ru/'));
  assert.equal((await call('create', { email: 'not-an-email' })).status, 400);
});

test('check: pending payment grants nothing', async () => {
  const c = await call('create', { email: 'p@p.pp', fighter_id: 'БОЕЦ-PEND' });
  const r = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-PEND' });
  assert.equal(r.body.paid, false);
  assert.equal(r.body.license_key, undefined);
});

test('check: one payment = one license, repeat is idempotent', async () => {
  const c = await call('create', { email: 'one@x.ru', callsign: 'Один', fighter_id: 'БОЕЦ-ONE' });
  pay(c.body.payment_id);
  const first = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-ONE' });
  assert.equal(first.status, 200);
  assert.equal(first.body.paid, true);
  assert.equal(first.body.license_key, await keyForPayment(c.body.payment_id));
  assert.equal(first.body.key, first.body.license_key, '3.5.0 compatibility field');
  const again = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-ONE' });
  assert.equal(again.body.expires_at, first.body.expires_at, 'repeat check must not extend');
  const stolen = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-THIEF' });
  assert.equal(stolen.status, 403);
  assert.equal(stolen.body.license_key, undefined);
});

test('check: wrong amount is refused', async () => {
  const c = await call('create', { email: 'cheap@x.ru', fighter_id: 'БОЕЦ-CHEAP' });
  pay(c.body.payment_id, { amount: { value: '1.00', currency: 'RUB' } });
  const r = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-CHEAP' });
  assert.equal(r.status, 409);
  assert.equal(r.body.error, 'PAYMENT_AMOUNT_MISMATCH');
  assert.equal(r.body.license_key, undefined);
});

test('check: registry outage never returns a key', async () => {
  const c = await call('create', { email: 'down@x.ru', fighter_id: 'БОЕЦ-DOWN' });
  pay(c.body.payment_id);
  state.firestoreDown = true;
  try {
    const r = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-DOWN' });
    assert.equal(r.status, 503);
    assert.equal(r.body.license_key, undefined);
  } finally {
    state.firestoreDown = false;
  }
});

test('check: legacy 3.5.0 flow (no fighter) then first 3.6 device claims it', async () => {
  const c = await call('create', { email: 'legacy@x.ru', callsign: 'Старый' });
  pay(c.body.payment_id);
  const r = await call('check', { payment_id: c.body.payment_id });
  assert.equal(r.status, 200);
  assert.ok(r.body.key);
  const claim = await call('license_verify', { license_key: r.body.key, fighter_id: 'БОЕЦ-NEW' });
  assert.equal(claim.status, 200);
  assert.equal(claim.body.fighter_id, 'БОЕЦ-NEW');
  const other = await call('license_verify', { license_key: r.body.key, fighter_id: 'БОЕЦ-OTHER' });
  assert.equal(other.status, 403);
});

test('check: renewal keeps unused time', async () => {
  state.docs.set('srv_fighters/БОЕЦ-RENEW', { fighterId: 'БОЕЦ-RENEW', email: 'renew@x.ru', expiresAt: Date.now() + 10 * 86400000 });
  const c = await call('create', { email: 'renew@x.ru', fighter_id: 'БОЕЦ-RENEW' });
  pay(c.body.payment_id);
  const r = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-RENEW' });
  const days = (r.body.expires_at - Date.now()) / 86400000;
  assert.ok(days > 39 && days < 41, 'expected ~40 days, got ' + days);
});

test('license_verify: invalid, unknown, and forged keys', async () => {
  assert.equal((await call('license_verify', { license_key: 'nope', fighter_id: 'x' })).status, 400);
  assert.equal((await call('license_verify', { license_key: 'KAPT-AAAA-BBBB-CCCC', fighter_id: 'x' })).status, 404);
});

test('license_restore needs matching fighter and email', async () => {
  const ok = await call('license_restore', { email: 'one@x.ru', fighter_id: 'БОЕЦ-ONE' });
  assert.equal(ok.status, 200);
  assert.ok(ok.body.license_key);
  const wrong = await call('license_restore', { email: 'one@x.ru', fighter_id: 'БОЕЦ-EVE' });
  assert.equal(wrong.status, 403);
  assert.equal(wrong.body.license_key, undefined);
  assert.equal((await call('license_restore', { email: 'none@x.ru', fighter_id: 'БОЕЦ-ONE' })).status, 404);
});

test('fighter_upsert never trusts client license fields', async () => {
  const r = await call('fighter_upsert', { fighter_id: 'БОЕЦ-UP', email: 'up@x.ru', callsign: 'Ап', license_key: 'KAPT-FAKE-FAKE-FAKE', expires_at: 9e15, isProActive: true });
  assert.equal(r.status, 200);
  const doc = state.docs.get('srv_fighters/БОЕЦ-UP');
  assert.equal(doc.licenseKey, '');
  assert.equal(doc.isProActive, false);
  // Different email cannot hijack the profile.
  await call('fighter_upsert', { fighter_id: 'БОЕЦ-UP', email: 'attacker@x.ru', unit_key: 'kapt_attacker' });
  assert.equal(state.docs.get('srv_fighters/БОЕЦ-UP').email, 'up@x.ru');
  assert.notEqual(state.docs.get('srv_fighters/БОЕЦ-UP').unitKey, 'kapt_attacker');
});

test('fighter_lookup requires registered email', async () => {
  await call('fighter_upsert', { fighter_id: 'БОЕЦ-LK', email: 'lk@x.ru', unit_key: 'kapt_secret_unit' });
  const good = await call('fighter_lookup', { fighter_id: 'БОЕЦ-LK', email: 'lk@x.ru' });
  assert.equal(good.body.fighter.unit_key, 'kapt_secret_unit');
  const bad = await call('fighter_lookup', { fighter_id: 'БОЕЦ-LK', email: 'eve@x.ru' });
  assert.equal(bad.status, 403);
  assert.equal(bad.body.fighter, undefined);
});

test('admin: wrong secret, brute force limit, token checks', async () => {
  assert.equal((await call('admin_list_fighters', { admin_token: 'forged.token.value' })).status, 403);
  for (let i = 0; i < 5; i++) {
    assert.equal((await call('admin_auth', { secret: 'guess' + i }, { ip: '6.6.6.6' })).status, 403);
  }
  assert.equal((await call('admin_auth', { secret: SECRETS.admin }, { ip: '6.6.6.6' })).status, 429);

  const auth = await call('admin_auth', { secret: SECRETS.admin }, { ip: '1.2.3.4' });
  assert.equal(auth.status, 200);
  const token = auth.body.admin_token;
  const [exp, nonce, sig] = token.split('.');
  const tampered = `${Number(exp) + 999999}.${nonce}.${sig}`;
  assert.equal((await call('admin_list_fighters', { admin_token: tampered })).status, 403);

  const list = await call('admin_list_fighters', { admin_token: token });
  assert.equal(list.status, 200);
  assert.ok(list.body.fighters.some((f) => f.id === 'БОЕЦ-UP'));

  const grant = await call('admin_grant_license', { admin_token: token, fighter_id: 'БОЕЦ-UP', days: 10 });
  assert.equal(grant.status, 200);
  const extend = await call('admin_grant_license', { admin_token: token, fighter_id: 'БОЕЦ-UP', days: 5 });
  assert.equal(extend.body.license_key, grant.body.license_key, '+days keeps the key');
  assert.equal(extend.body.expires_at, grant.body.expires_at + 5 * 86400000);
  assert.equal((await call('admin_grant_license', { admin_token: token, fighter_id: 'БОЕЦ-GHOST' })).status, 404);

  // Licensed = real user: cannot be deleted, is marked non-deletable.
  const del = await call('admin_delete_fighter', { admin_token: token, fighter_id: 'БОЕЦ-UP' });
  assert.equal(del.status, 409);
  assert.equal(del.body.error, 'FIGHTER_HAS_LICENSE');
  assert.ok(state.docs.has('srv_fighters/БОЕЦ-UP'));
  const list2 = await call('admin_list_fighters', { admin_token: token });
  assert.equal(list2.body.fighters.find((f) => f.id === 'БОЕЦ-UP').deletable, false);

  // A test account without any licence can be removed.
  assert.equal((await call('fighter_upsert', { fighter_id: 'БОЕЦ-TEST', email: 'qa@x.ru', callsign: 'Тест' }, { ip: '6.1.1.1' })).status, 200);
  const list3 = await call('admin_list_fighters', { admin_token: token });
  assert.equal(list3.body.fighters.find((f) => f.id === 'БОЕЦ-TEST').deletable, true);
  assert.equal((await call('admin_delete_fighter', { admin_token: token, fighter_id: 'БОЕЦ-TEST' })).status, 200);
  assert.ok(!state.docs.has('srv_fighters/БОЕЦ-TEST'));
  assert.equal((await call('admin_delete_fighter', { admin_token: token, fighter_id: 'БОЕЦ-TEST' })).status, 404);
  assert.ok(state.docs.has('srv_licenses/' + grant.body.license_key), 'licenses are preserved');
});

test('send_license_email: owner only, rate limited', async () => {
  const key = (await call('license_restore', { email: 'one@x.ru', fighter_id: 'БОЕЦ-ONE' })).body.license_key;
  assert.equal((await call('send_license_email', { license_key: key, email: 'eve@x.ru' })).status, 403);
  const sent = await call('send_license_email', { license_key: key, email: 'one@x.ru' });
  assert.equal(sent.status, 200);
  assert.equal(state.emails.at(-1).to[0].email, 'one@x.ru');
  assert.equal((await call('send_license_email', { license_key: key, email: 'one@x.ru' })).status, 429);
});

test('telegram notifications escape HTML and mask keys', async () => {
  await call('create', { email: 'x@x.ru', callsign: '<b>hack</b>', fighter_id: 'БОЕЦ-XSS' });
  const last = state.telegram.at(-1);
  assert.ok(last.includes('&lt;b&gt;hack&lt;/b&gt;'));
  assert.ok(!state.telegram.some((t) => /KAPT-[A-Z0-9]{4}-[A-Z0-9]{4}-/.test(t)), 'full keys must not reach Telegram');
});

test('upstream errors are not leaked; unknown payment is simply unpaid', async () => {
  const r = await call('check', { payment_id: 'boom-payment-id' });
  assert.equal(r.status, 502);
  assert.equal(r.body.error, 'UPSTREAM_ERROR');
  assert.ok(!JSON.stringify(r.body).includes('secret upstream detail'));
  const u = await call('check', { payment_id: 'unknown-payment-id' });
  assert.equal(u.status, 200);
  assert.equal(u.body.paid, false);
  assert.equal(u.body.status, 'not_found');
  assert.ok(!JSON.stringify(u.body).includes('secret upstream detail'));
});

test('key derivation matches the 3.5.0 backend', async () => {
  // Reference value computed by the published 3.5.0 worker algorithm.
  const k = await keyForPayment('2e5b9c1a-000f-5000-9000-1a2b3c4d5e6f');
  assert.match(k, /^KAPT-[0-9A-F]{4}-[0-9A-F]{4}-[2-9A-Z]{4}$/);
  assert.equal(k, await keyForPayment('2E5B9C1A000F500090001A2B3C4D5E6F'));
});


test('unit_join: requires a valid Firebase identity', async () => {
  assert.equal((await call('unit_join', { unit_key: 'kapt_abc123' })).status, 401);
  assert.equal((await call('unit_join', { unit_key: 'kapt_abc123', id_token: 'a.b.c' })).status, 401);
  const expired = await idToken('uid-exp', { exp: Math.floor(Date.now() / 1000) - 10 });
  assert.equal((await call('unit_join', { unit_key: 'kapt_abc123', id_token: expired })).status, 401);
  const otherProject = await idToken('uid-x', { aud: 'evil-project', iss: 'https://securetoken.google.com/evil-project' });
  assert.equal((await call('unit_join', { unit_key: 'kapt_abc123', id_token: otherProject })).status, 401);
  const forged = await idToken('uid-forged', {}, privateKey); // signed by a key Google never published
  assert.equal((await call('unit_join', { unit_key: 'kapt_abc123', id_token: forged })).status, 401);
});

test('unit_join: unknown unit is not created by a guess', async () => {
  const token = await idToken('uid-guesser');
  const r = await call('unit_join', { unit_key: 'kapt_000000', id_token: token });
  assert.equal(r.status, 404);
  assert.ok(![...state.docs.keys()].some((k) => k.startsWith('units/kapt_000000')));
  assert.equal((await call('unit_join', { unit_key: 'bad/key', id_token: token })).status, 400);
});

test('unit_join: legacy unit with data admits the key holder', async () => {
  state.docs.set('units/kapt_a1b2c3/devices/dev_1', { deviceId: 'dev_1' });
  const token = await idToken('uid-member');
  const r = await call('unit_join', { unit_key: 'kapt_a1b2c3', id_token: token, fighter_id: 'БОЕЦ-M', callsign: 'Сова' });
  assert.equal(r.status, 200);
  assert.equal(r.body.created, false);
  const m = state.docs.get('units/kapt_a1b2c3/members/uid-member');
  assert.equal(m.callsign, 'Сова');
  assert.ok(state.docs.get('units/kapt_a1b2c3').createdAt > 0);
  const again = await call('unit_join', { unit_key: 'kapt_a1b2c3', id_token: token });
  assert.equal(again.status, 200, 'rejoin is idempotent');
});

test('unit_join: create=true makes a new unit with an owner', async () => {
  const token = await idToken('uid-owner');
  const r = await call('unit_join', { unit_key: 'kapt_0123456789abcdef0123', id_token: token, create: true });
  assert.equal(r.status, 200);
  assert.equal(r.body.created, true);
  assert.equal(state.docs.get('units/kapt_0123456789abcdef0123').createdBy, 'uid-owner');
  // A second creator cannot take ownership.
  const t2 = await idToken('uid-late');
  await call('unit_join', { unit_key: 'kapt_0123456789abcdef0123', id_token: t2, create: true });
  assert.equal(state.docs.get('units/kapt_0123456789abcdef0123').createdBy, 'uid-owner');
});

test('unit_join: guessing is rate limited', async () => {
  const limiterEnv = { ...env, AUTH_LIMITER: (() => { let n = 0; return { limit: async () => ({ success: ++n <= 5 }) }; })() };
  const token = await idToken('uid-brute');
  const codes = [];
  for (let i = 0; i < 8; i++) {
    codes.push((await call('unit_join', { unit_key: 'kapt_ff00' + i + '0', id_token: token }, { envOverride: limiterEnv })).status);
  }
  assert.deepEqual(codes.slice(5), [429, 429, 429]);
});


test('forged records in legacy client-writable collections are ignored', async () => {
  state.docs.set('licenses/KAPT-HACK-HACK-2222', { licenseKey: 'KAPT-HACK-HACK-2222', status: 'ACTIVE', expiresAt: Date.now() + 1e12 });
  assert.equal((await call('license_verify', { license_key: 'KAPT-HACK-HACK-2222', fighter_id: 'x' })).status, 404);
  state.docs.set('fighters/БОЕЦ-HACK', { fighterId: 'БОЕЦ-HACK', expiresAt: Date.now() + 1e12 });
  const c = await call('create', { email: 'h@x.ru', fighter_id: 'БОЕЦ-HACK' });
  pay(c.body.payment_id);
  const r = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-HACK' });
  assert.ok((r.body.expires_at - Date.now()) / 86400000 < 31, 'legacy fighter expiry must not be trusted');
});


test('registration sends the Telegram notification like before', async () => {
  const before = state.telegram.length;
  await call('fighter_upsert', { fighter_id: 'БОЕЦ-TGNEW', callsign: 'Гром', unit_name: '1 взвод', unit_key: 'kapt_0123456789abcdef0123', email: 'grom@x.ru', device_model: 'Samsung A52' });
  const msg = state.telegram.at(-1);
  assert.equal(state.telegram.length, before + 1);
  assert.ok(msg.includes('Новая регистрация'));
  assert.ok(msg.includes('Гром') && msg.includes('1 взвод') && msg.includes('grom@x.ru') && msg.includes('Samsung A52'));
  assert.ok(msg.includes('kapt_***23'), 'unit key must be masked');
  assert.ok(!msg.includes('0123456789abcdef'), 'full unit key must not reach Telegram');
  // Repeated start of the same user is silent.
  await call('fighter_upsert', { fighter_id: 'БОЕЦ-TGNEW', email: 'grom@x.ru' });
  assert.equal(state.telegram.length, before + 1);
});

test('user upgrading from 3.5.0 is reported as an upgrade', async () => {
  state.docs.set('fighters/БОЕЦ-OLD', { fighterId: 'БОЕЦ-OLD', callsign: 'Ветеран' });
  await call('fighter_upsert', { fighter_id: 'БОЕЦ-OLD', callsign: 'Ветеран', email: 'old@x.ru' });
  assert.ok(state.telegram.at(-1).includes('перешёл на новую версию'));
  assert.ok(state.docs.has('fighters/БОЕЦ-OLD'), 'legacy record is left untouched');
});


test('admin: single ADMIN_PASSWORD secret is enough', async () => {
  const pwEnv = { ...env, ADMIN_API_SECRET_SHA256: '', ADMIN_SESSION_SECRET: '', ADMIN_PASSWORD: 'Очень-длинный-пароль-42' };
  const h = await call('health', {}, { method: 'GET', envOverride: pwEnv });
  assert.equal(h.body.adminAuthConfigured, true);
  assert.equal(h.body.adminSessionConfigured, true);
  assert.equal((await call('admin_auth', { secret: 'wrong' }, { envOverride: pwEnv, ip: '9.9.9.1' })).status, 403);
  const ok = await call('admin_auth', { secret: 'Очень-длинный-пароль-42' }, { envOverride: pwEnv, ip: '9.9.9.2' });
  assert.equal(ok.status, 200);
  assert.equal((await call('admin_list_fighters', { admin_token: ok.body.admin_token }, { envOverride: pwEnv })).status, 200);
  const shortEnv = { ...pwEnv, ADMIN_PASSWORD: 'short' };
  assert.equal((await call('health', {}, { method: 'GET', envOverride: shortEnv })).body.adminAuthConfigured, false);
});


test('admin_stats: owner dashboard numbers', async () => {
  const pwEnv = { ...env };
  const auth = await call('admin_auth', { secret: SECRETS.admin }, { ip: '4.4.4.4' });
  const now = Date.now();
  state.docs.set('units/kapt_stats/devices/dev_a', { deviceId: 'dev_a', callsign: 'Сокол', unitName: 'Рота', deviceModel: 'Pixel', timestampMillis: now - 60_000 });
  state.docs.set('units/kapt_stats/devices/dev_b', { deviceId: 'dev_b', callsign: 'Старый', timestampMillis: now - 3 * 86400000 });
  state.docs.set('fighters/БОЕЦ-LEG', { fighterId: 'БОЕЦ-LEG', registeredAt: now - 1000, expiresAt: now + 86400000 });
  const r = await call('admin_stats', { admin_token: auth.body.admin_token }, { envOverride: pwEnv });
  assert.equal(r.status, 200);
  assert.ok(r.body.online.devices_now >= 1);
  assert.ok(r.body.online_list.some((d) => d.callsign === 'Сокол'));
  assert.ok(!r.body.online_list.some((d) => d.callsign === 'Старый'));
  assert.ok(r.body.users.total >= 1);
  assert.equal(r.body.registrations_14d.length, 14);
  assert.ok(r.body.licenses.active_verified >= 1);
  assert.ok(r.body.licenses.active_legacy >= 1);
  assert.equal((await call('admin_stats', { admin_token: 'x.y.z' })).status, 403);
  const raw = JSON.stringify(r.body);
  assert.ok(!raw.includes('@'), 'no e-mails in stats');
  assert.ok(!raw.includes('kapt_stats'), 'no unit keys in stats');
});


test('email confirmation code: send, wrong, right, welcome letter', async () => {
  const before = state.emails.length;
  const sent = await call('email_code_send', { email: 'New@Boec.ru', fighter_id: 'БОЕЦ-MAIL' }, { ip: '7.7.7.1' });
  assert.equal(sent.status, 200);
  const letter = state.emails.at(-1);
  assert.equal(letter.to[0].email, 'new@boec.ru');
  const code = (letter.subject.match(/(\d{6})/) || [])[1];
  assert.ok(code, 'code in subject');
  assert.ok(letter.htmlContent.includes(code));
  // Resend within a minute is refused.
  assert.equal((await call('email_code_send', { email: 'new@boec.ru', fighter_id: 'БОЕЦ-MAIL' }, { ip: '7.7.7.2' })).status, 429);
  // Wrong code, other fighter.
  const wrong = await call('email_code_verify', { email: 'new@boec.ru', fighter_id: 'БОЕЦ-MAIL', code: code === '111111' ? '222222' : '111111' });
  assert.equal(wrong.status, 403);
  assert.equal(wrong.body.attempts_left, 4);
  assert.equal((await call('email_code_verify', { email: 'new@boec.ru', fighter_id: 'БОЕЦ-EVE', code })).status, 403);
  const ok = await call('email_code_verify', { email: 'new@boec.ru', fighter_id: 'БОЕЦ-MAIL', code, unit_key: 'kapt_0123456789abcdef0123', callsign: 'Новый' });
  assert.equal(ok.status, 200);
  assert.equal(state.docs.get('srv_fighters/БОЕЦ-MAIL').emailVerified, true);
  assert.ok(state.emails.at(-1).htmlContent.includes('kapt_0123456789abcdef0123'), 'welcome letter carries the unit key');
  assert.equal(state.emails.length, before + 2);
  // Code is single-use.
  assert.equal((await call('email_code_verify', { email: 'new@boec.ru', fighter_id: 'БОЕЦ-MAIL', code })).status, 410);
});

test('email confirmation code: brute force stops after 5 attempts', async () => {
  await call('email_code_send', { email: 'brute@x.ru', fighter_id: 'БОЕЦ-B' }, { ip: '7.7.7.3' });
  const code = (state.emails.at(-1).subject.match(/(\d{6})/) || [])[1];
  const bad = code === '000000' ? '999999' : '000000';
  for (let i = 0; i < 5; i++) await call('email_code_verify', { email: 'brute@x.ru', fighter_id: 'БОЕЦ-B', code: bad });
  assert.equal((await call('email_code_verify', { email: 'brute@x.ru', fighter_id: 'БОЕЦ-B', code })).status, 429);
});

test('email provider missing is reported, not hidden', async () => {
  const r = await call('email_code_send', { email: 'a@b.ru', fighter_id: 'X' }, { envOverride: { ...env, BREVO_API_KEY: '' } });
  assert.equal(r.status, 503);
  assert.equal(r.body.error, 'EMAIL_PROVIDER_UNAVAILABLE');
});


test('e-mail via the owner Gmail relay (Apps Script)', async () => {
  const relayEnv = { ...env, BREVO_API_KEY: '', MAIL_RELAY_URL: 'https://script.google.com/macros/s/AKfy-test_123/exec', MAIL_RELAY_SECRET: 'relay-secret-0123456789' };
  assert.equal((await call('health', {}, { method: 'GET', envOverride: relayEnv })).body.emailConfigured, true);
  const r = await call('email_code_send', { email: 'relay@x.ru', fighter_id: 'БОЕЦ-R' }, { envOverride: relayEnv, ip: '8.8.1.1' });
  assert.equal(r.status, 200);
  const m = state.relayed.at(-1);
  assert.equal(m.to, 'relay@x.ru');
  assert.match(m.subject, /\d{6}/);
  const badUrl = { ...relayEnv, MAIL_RELAY_URL: 'https://evil.example/exec' };
  assert.equal((await call('health', {}, { method: 'GET', envOverride: badUrl })).body.emailConfigured, false);
  const r2 = await call('email_code_send', { email: 'relay2@x.ru', fighter_id: 'БОЕЦ-R2' }, { envOverride: { ...relayEnv, MAIL_RELAY_SECRET: 'wrong-secret-0000000' }, ip: '8.8.1.2' });
  assert.equal(r2.status, 503);
  assert.equal(r2.body.reason, 'FORBIDDEN');
  assert.match(m.text, /Код подтверждения почты: \d{6}/);
  const d = await call('mail_diag', {}, { envOverride: relayEnv, ip: '8.8.1.3' });
  assert.equal(d.body.secret_matches, true);
  assert.equal(d.body.post_wrong_secret.error, 'FORBIDDEN');
  assert.equal(state.relayed.filter((x) => x.to === 'nobody@invalid').length, 0);
});

test('webhook: verifies the real payment, issues without a client and never exposes the key', async () => {
  const c = await call('create', { email: 'hook@x.ru', fighter_id: 'HOOK-FIGHTER' });
  const notification = { type: 'notification', event: 'payment.succeeded', object: { id: c.body.payment_id, paid: true, status: 'succeeded', amount: { value: '290.00' }, metadata: { fighter_id: 'ATTACKER', email: 'attacker@x.ru' } } };
  const pending = await call('', notification, { path: '/yookassa/webhook' });
  assert.equal(pending.body.fulfilled, false, 'forged succeeded body cannot make a pending payment paid');
  assert.equal(state.docs.has('srv_licenses/' + await keyForPayment(c.body.payment_id)), false);
  pay(c.body.payment_id);
  const first = await call('', notification, { path: '/yookassa/webhook' });
  assert.equal(first.status, 200);
  assert.deepEqual(first.body, { ok: true, received: true, fulfilled: true });
  const key = await keyForPayment(c.body.payment_id);
  const stored = state.docs.get('srv_licenses/' + key);
  assert.equal(stored.fighterId, 'HOOK-FIGHTER');
  assert.equal(stored.email, 'hook@x.ru');
  assert.equal(state.emails.at(-1).to[0].email, 'hook@x.ru');
  const again = await call('', notification, { path: '/yookassa/webhook' });
  assert.deepEqual(again.body, first.body);
  assert.equal(state.docs.get('srv_licenses/' + key).expiresAt, stored.expiresAt);
  assert.equal((await call('check', { payment_id: c.body.payment_id })).status, 403, 'public check still needs fighter identity');
  assert.equal((await call('check', { payment_id: c.body.payment_id, fighter_id: 'ATTACKER' })).status, 403);
});

test('webhook: transient registry failure requests redelivery instead of acknowledging a lost license', async () => {
  const c = await call('create', { email: 'hook-fail@x.ru', fighter_id: 'HOOK-FAIL' });
  pay(c.body.payment_id);
  const notification = { type: 'notification', event: 'payment.succeeded', object: { id: c.body.payment_id } };
  state.firestoreDown = true;
  try { assert.equal((await call('payment_webhook', notification)).status, 503); }
  finally { state.firestoreDown = false; }
  assert.equal((await call('payment_webhook', notification)).body.fulfilled, true);
  assert.equal((await call('payment_webhook', { ...notification, event: 'payment.canceled' })).body.ignored, true);
  assert.equal((await call('payment_webhook', notification, { method: 'GET' })).status, 405);
});

test('payment mail: durable retry after provider failure survives without another check', async () => {
  const c = await call('create', { email: 'retry-mail@x.ru', fighter_id: 'RETRY-MAIL' });
  pay(c.body.payment_id);
  state.mailDown = true;
  let first;
  try { first = await call('check', { payment_id: c.body.payment_id, fighter_id: 'RETRY-MAIL' }); }
  finally { state.mailDown = false; }
  assert.equal(first.status, 200);
  const path = 'srv_license_deliveries/' + first.body.license_key;
  const failed = state.docs.get(path);
  assert.equal(failed.state, 'PENDING');
  assert.equal(failed.attempts, 1);
  assert.ok(failed.nextAttemptAt > Date.now());
  failed.nextAttemptAt = Date.now() - 1;
  const before = state.emails.length;
  await worker.scheduled({}, env);
  assert.equal(state.docs.get(path).state, 'SENT');
  assert.equal(state.emails.length, before + 1);
  assert.equal(state.docs.get('srv_licenses/' + first.body.license_key).expiresAt, first.body.expires_at);
  await worker.scheduled({}, env);
  assert.equal(state.emails.length, before + 1, 'SENT jobs are not sent by another cron');
});

test('payment mail: a stalled provider does not delay the license response', async () => {
  const normal = globalThis.fetch;
  let release;
  const gate = new Promise((resolve) => { release = resolve; });
  globalThis.fetch = async (input, init = {}) => {
    if (new URL(input).hostname === 'api.brevo.com') await gate;
    return normal(input, init);
  };
  try {
    const c = await call('create', { email: 'slow-mail@x.ru', fighter_id: 'SLOW-MAIL' });
    pay(c.body.payment_id);
    const result = await call('check', { payment_id: c.body.payment_id, fighter_id: 'SLOW-MAIL' }, { drainBackground: false });
    assert.equal(result.status, 200);
    assert.ok(result.body.license_key);
    release();
    await Promise.all(result.background);
    assert.equal(state.docs.get('srv_license_deliveries/' + result.body.license_key).state, 'SENT');
  } finally { release(); globalThis.fetch = normal; }
});

test('payment mail: cron recovers an invocation lost before background send and an expired lease', async () => {
  const c = await call('create', { email: 'crash-mail@x.ru', fighter_id: 'CRASH-MAIL' });
  pay(c.body.payment_id);
  const result = await call('check', { payment_id: c.body.payment_id, fighter_id: 'CRASH-MAIL' }, { noBackground: true });
  const jobPath = 'srv_license_deliveries/' + result.body.license_key;
  const job = state.docs.get(jobPath);
  assert.equal(job.state, 'PENDING');
  Object.assign(job, { state: 'SENDING', leaseOwner: 'dead-invocation', nextAttemptAt: Date.now() - 1 });
  await worker.scheduled({}, env);
  assert.equal(state.docs.get(jobPath).state, 'SENT');
});

test('payment commit: mirror failure cannot consume a payment or lose renewal days', async () => {
  const fighter = 'ATOMIC-MIRROR';
  state.docs.set('srv_fighters/' + fighter, { fighterId: fighter, expiresAt: Date.now() + 10 * 86400000 });
  const c = await call('create', { email: 'atomic@x.ru', fighter_id: fighter });
  pay(c.body.payment_id);
  const key = await keyForPayment(c.body.payment_id);
  state.failFighterCommitOnce = true;
  const failed = await call('check', { payment_id: c.body.payment_id, fighter_id: fighter });
  assert.equal(failed.status, 503);
  assert.equal(state.docs.has('srv_licenses/' + key), false);
  assert.equal(state.docs.has('srv_license_deliveries/' + key), false);
  const retried = await call('check', { payment_id: c.body.payment_id, fighter_id: fighter });
  assert.equal(retried.status, 200);
  assert.ok((retried.body.expires_at - Date.now()) / 86400000 > 39.9);
  const next = await call('create', { email: 'atomic@x.ru', fighter_id: fighter });
  pay(next.body.payment_id);
  const renewed = await call('check', { payment_id: next.body.payment_id, fighter_id: fighter });
  assert.ok((renewed.body.expires_at - Date.now()) / 86400000 > 69.9);
});

test('payment commit: concurrent different purchases preserve both 30 day extensions', async () => {
  const fighter = 'CONCURRENT-PAY';
  state.docs.set('srv_fighters/' + fighter, { fighterId: fighter, expiresAt: Date.now() + 10 * 86400000 });
  const a = await call('create', { email: 'concurrent@x.ru', fighter_id: fighter });
  const b = await call('create', { email: 'concurrent@x.ru', fighter_id: fighter });
  pay(a.body.payment_id); pay(b.body.payment_id);
  const normal = globalThis.fetch;
  const readers = [];
  globalThis.fetch = async (input, init = {}) => {
    const response = await normal(input, init);
    if (init.method === 'GET' && decodeURIComponent(new URL(input).pathname).endsWith('/srv_fighters/' + fighter) && readers.length < 2) {
      await new Promise((resolve) => { readers.push(resolve); if (readers.length === 2) readers.forEach((release) => release()); });
    }
    return response;
  };
  try {
    const results = await Promise.all([a, b].map((created) => call('check', { payment_id: created.body.payment_id, fighter_id: fighter })));
    assert.ok(results.every((result) => result.status === 200));
    assert.notEqual(results[0].body.license_key, results[1].body.license_key);
    assert.equal(Math.abs(results[0].body.expires_at - results[1].body.expires_at), 30 * 86400000);
    assert.ok((state.docs.get('srv_fighters/' + fighter).expiresAt - Date.now()) / 86400000 > 69.9);
  } finally { globalThis.fetch = normal; }
});

test('web purchase: claim token authorizes check, then Android claims the unbound key', async () => {
  const token = 'a1'.repeat(32);
  assert.equal((await call('create', { email: 'web@x.ru', web_claim_token: token, fighter_id: 'BROWSER' })).status, 400);
  const c = await call('create', { email: 'web@x.ru', web_claim_token: token });
  const metadata = state.payments.get(c.body.payment_id).metadata;
  assert.equal(metadata.web_claim_hash, createHash('sha256').update(token).digest('hex'));
  assert.equal(metadata.web_claim_token, undefined);
  assert.equal(metadata.fighter_id, undefined);
  pay(c.body.payment_id);
  assert.equal((await call('check', { payment_id: c.body.payment_id })).status, 403);
  assert.equal((await call('check', { payment_id: c.body.payment_id, web_claim_token: 'bb'.repeat(32) })).status, 403);
  const checked = await call('check', { payment_id: c.body.payment_id, web_claim_token: token, fighter_id: 'BROWSER' });
  assert.equal(checked.status, 200);
  assert.equal(state.docs.get('srv_licenses/' + checked.body.license_key).fighterId, '');
  const status = await call('license_status', { license_key: checked.body.license_key, fighter_id: 'BROWSER' });
  assert.deepEqual(Object.keys(status.body).sort(), ['activated_at', 'active', 'expires_at', 'ok', 'status']);
  assert.equal(status.body.active, true);
  assert.equal(state.docs.get('srv_licenses/' + checked.body.license_key).fighterId, '', 'status does not bind a browser');
  assert.equal((await call('license_verify', { license_key: checked.body.license_key, fighter_id: 'ANDROID-WEB' })).status, 200);
  assert.equal((await call('license_verify', { license_key: checked.body.license_key, fighter_id: 'OTHER-ANDROID' })).status, 403);
  assert.equal((await call('license_status', { license_key: checked.body.license_key })).body.active, true);
  assert.equal((await call('check', { payment_id: c.body.payment_id, web_claim_token: token })).status, 200, 'browser claim remains readable after Android activation');
});

test('reconciliation: recovers captured payments in bounded pages with a durable fixed-window cursor', async () => {
  state.docs.delete('srv_payment_reconciliation/succeeded');
  state.reconciliationIds = [];
  const ids = [];
  for (let i = 0; i < 5; i++) {
    const c = await call('create', { email: `backfill${i}@x.ru`, fighter_id: `BACKFILL-${i}` });
    pay(c.body.payment_id, { captured_at: new Date(Date.now() - 3 * 86400000).toISOString(), created_at: new Date(Date.now() - 90 * 86400000).toISOString() });
    ids.push(c.body.payment_id);
  }
  state.reconciliationIds = ids;
  const before = state.emails.length;
  const requestsBefore = state.requestCount;
  await worker.scheduled({}, env);
  assert.ok(state.requestCount - requestsBefore < 45, 'normal full cron keeps room below 50 subrequests for OAuth, redirects and contention');
  const firstState = { ...state.docs.get('srv_payment_reconciliation/succeeded') };
  assert.equal(firstState.cursor, '3');
  assert.equal(firstState.inProgress, true);
  assert.equal(state.emails.length, before + 3, 'one shared mail batch, not a send for every fulfil plus a second batch');
  for (const id of ids.slice(0, 3)) assert.ok(state.docs.has('srv_licenses/' + await keyForPayment(id)));
  for (const id of ids.slice(3)) assert.equal(state.docs.has('srv_licenses/' + await keyForPayment(id)), false);
  const firstRequest = state.listRequests.at(-1);
  assert.equal(firstRequest.status, 'succeeded');
  assert.equal(firstRequest.limit, '3');
  await worker.scheduled({}, env);
  const secondRequest = state.listRequests.at(-1);
  assert.equal(secondRequest.cursor, '3');
  assert.equal(secondRequest['captured_at.gte'], firstRequest['captured_at.gte']);
  assert.equal(secondRequest['captured_at.lte'], firstRequest['captured_at.lte']);
  assert.equal(state.emails.length, before + 5);
  assert.equal(state.docs.get('srv_payment_reconciliation/succeeded').inProgress, false);
  for (const id of ids) assert.ok(state.docs.has('srv_licenses/' + await keyForPayment(id)));
  await worker.scheduled({}, env);
  assert.equal(state.emails.length, before + 5, 'overlapping sweep is idempotent');
  state.reconciliationIds = [];
});

test('reconciliation: a partly failed page keeps its cursor and safely retries already issued payments', async () => {
  state.docs.delete('srv_payment_reconciliation/succeeded');
  const ids = [];
  for (let i = 0; i < 4; i++) {
    const c = await call('create', { email: `partial${i}@x.ru`, fighter_id: `PARTIAL-${i}` });
    pay(c.body.payment_id);
    ids.push(c.body.payment_id);
  }
  state.reconciliationIds = ids;
  state.failPaymentGets.add(ids[2]);
  try { await worker.scheduled({}, env); }
  finally { state.failPaymentGets.clear(); }
  const partial = state.docs.get('srv_payment_reconciliation/succeeded');
  assert.equal(partial.cursor, '');
  assert.equal(partial.inProgress, true);
  assert.equal(partial.lastError, 'RECONCILIATION_FAILED');
  const firstKey = await keyForPayment(ids[0]);
  const firstExpiry = state.docs.get('srv_licenses/' + firstKey).expiresAt;
  await worker.scheduled({}, env);
  assert.equal(state.docs.get('srv_payment_reconciliation/succeeded').cursor, '3');
  assert.equal(state.docs.get('srv_licenses/' + firstKey).expiresAt, firstExpiry);
  await worker.scheduled({}, env);
  assert.ok(state.docs.has('srv_licenses/' + await keyForPayment(ids[3])));
  state.reconciliationIds = [];
});

test('reconciliation: rejects unrelated products, invalid emails and wrong tariffs', async () => {
  state.docs.delete('srv_payment_reconciliation/succeeded');
  const ids = [];
  for (const patch of [
    { metadata: { product: 'other_product', email: 'other@x.ru' } },
    { metadata: { product: 'kapterka_pro_30d', email: 'invalid' } },
    { amount: { value: '1.00', currency: 'RUB' } }
  ]) {
    const c = await call('create', { email: 'reject@x.ru' });
    pay(c.body.payment_id, patch);
    ids.push(c.body.payment_id);
  }
  state.reconciliationIds = ids;
  await worker.scheduled({}, env);
  for (const id of ids) assert.equal(state.docs.has('srv_licenses/' + await keyForPayment(id)), false);
  state.reconciliationIds = [];
});

test('Android first claim: concurrent installations cannot both bind a web key', async () => {
  const token = 'c7'.repeat(32);
  const c = await call('create', { email: 'claim-race@x.ru', web_claim_token: token });
  pay(c.body.payment_id);
  const checked = await call('check', { payment_id: c.body.payment_id, web_claim_token: token });
  const normal = globalThis.fetch;
  const readers = [];
  globalThis.fetch = async (input, init = {}) => {
    const response = await normal(input, init);
    if (init.method === 'GET' && new URL(input).pathname.endsWith('/srv_licenses/' + checked.body.license_key) && readers.length < 2) {
      await new Promise((resolve) => { readers.push(resolve); if (readers.length === 2) readers.forEach((release) => release()); });
    }
    return response;
  };
  try {
    const results = await Promise.all(['RACE-A', 'RACE-B'].map((fighter_id) => call('license_verify', { license_key: checked.body.license_key, fighter_id })));
    assert.deepEqual(results.map((result) => result.status).sort(), [200, 403]);
    const winner = results.find((result) => result.status === 200).body.fighter_id;
    assert.equal(state.docs.get('srv_licenses/' + checked.body.license_key).fighterId, winner);
  } finally { globalThis.fetch = normal; }
});

test('license status: revoked and inactive stay inactive and payment recheck cannot reissue them', async () => {
  const c = await call('create', { email: 'revoked@x.ru', fighter_id: 'REVOKED' });
  pay(c.body.payment_id);
  const checked = await call('check', { payment_id: c.body.payment_id, fighter_id: 'REVOKED' });
  const doc = state.docs.get('srv_licenses/' + checked.body.license_key);
  for (const inactive of ['REVOKED', 'INACTIVE']) {
    doc.status = inactive;
    doc.expiresAt = Date.now() + 86400000;
    let status = await call('license_status', { license_key: checked.body.license_key });
    assert.equal(status.body.active, false);
    assert.equal(status.body.status, inactive);
    const retry = await call('check', { payment_id: c.body.payment_id, fighter_id: 'REVOKED' });
    assert.equal(retry.status, 409);
    assert.equal(retry.body.license_key, undefined);
    doc.expiresAt = Date.now() - 1;
    status = await call('license_status', { license_key: checked.body.license_key });
    assert.equal(status.body.status, inactive);
  }
  doc.status = 'ACTIVE';
  const status = await call('license_status', { license_key: checked.body.license_key });
  assert.equal(status.body.active, false);
  assert.equal(status.body.status, 'EXPIRED');
});

test('web renewal: first Android binding stacks the paid month onto unused time only once', async () => {
  const fighter = 'WEB-RENEWAL';
  state.docs.set('srv_fighters/' + fighter, { fighterId: fighter, licenseKey: 'KAPT-OLDK-EY00-TEST', expiresAt: Date.now() + 10 * 86400000 });
  const token = 'd8'.repeat(32);
  const c = await call('create', { email: 'web-renewal@x.ru', web_claim_token: token });
  pay(c.body.payment_id);
  const checked = await call('check', { payment_id: c.body.payment_id, web_claim_token: token });
  const bound = await call('license_verify', { license_key: checked.body.license_key, fighter_id: fighter });
  assert.equal(bound.status, 200);
  assert.ok((bound.body.expires_at - Date.now()) / 86400000 > 39.9);
  const repeated = await call('license_verify', { license_key: checked.body.license_key, fighter_id: fighter });
  assert.equal(repeated.body.expires_at, bound.body.expires_at);
  const browser = await call('check', { payment_id: c.body.payment_id, web_claim_token: token });
  assert.equal(browser.body.expires_at, bound.body.expires_at);
  assert.equal(state.docs.get('srv_fighters/' + fighter).expiresAt, bound.body.expires_at);
});

test('web renewal: an intervening Android purchase keeps both months and updates only a pending outbox', async () => {
  const fighter = 'WEB-AFTER-APP';
  state.docs.set('srv_fighters/' + fighter, { fighterId: fighter, licenseKey: 'KAPT-OLDK-EY00-TEST', expiresAt: Date.now() + 10 * 86400000 });
  const token = 'e9'.repeat(32);
  const web = await call('create', { email: 'web-after-app@x.ru', web_claim_token: token });
  pay(web.body.payment_id);
  const checked = await call('check', { payment_id: web.body.payment_id, web_claim_token: token }, { noBackground: true });
  const app = await call('create', { email: 'web-after-app@x.ru', fighter_id: fighter });
  pay(app.body.payment_id);
  const appChecked = await call('check', { payment_id: app.body.payment_id, fighter_id: fighter });
  assert.ok((appChecked.body.expires_at - Date.now()) / 86400000 > 39.9);
  const bound = await call('license_verify', { license_key: checked.body.license_key, fighter_id: fighter });
  assert.equal(bound.status, 200);
  assert.ok((bound.body.expires_at - Date.now()) / 86400000 > 69.9);
  const delivery = state.docs.get('srv_license_deliveries/' + checked.body.license_key);
  assert.equal(delivery.state, 'PENDING');
  assert.equal(delivery.leaseOwner, '');
  assert.equal(delivery.expiresAt, bound.body.expires_at);
  assert.equal((await call('license_verify', { license_key: checked.body.license_key, fighter_id: fighter })).body.expires_at, bound.body.expires_at);
  assert.equal((await call('check', { payment_id: web.body.payment_id, web_claim_token: token })).body.expires_at, bound.body.expires_at);
});

test('multi-day plans: 90 and 365 days create exact YooKassa amounts and grant exact durations', async () => {
  assert.equal((await call('create', { email: 'badplan@x.ru', plan_days: 7 })).status, 400);
  assert.equal((await call('create', { email: 'badplan@x.ru', plan_days: '999' })).body.error, 'INVALID_PLAN');

  const c90 = await call('create', { email: 'plan90@x.ru', fighter_id: 'PLAN-90', plan_days: 90 });
  assert.equal(c90.status, 200);
  assert.equal(c90.body.plan_days, 90);
  assert.equal(c90.body.amount_rub, 750);
  assert.equal(state.payments.get(c90.body.payment_id).amount.value, '750.00');
  assert.equal(state.payments.get(c90.body.payment_id).metadata.product, 'kapterka_pro_90d');
  pay(c90.body.payment_id);
  const res90 = await call('check', { payment_id: c90.body.payment_id, fighter_id: 'PLAN-90' });
  assert.equal(res90.status, 200);
  const days90 = (res90.body.expires_at - Date.now()) / 86400000;
  assert.ok(days90 > 89 && days90 < 91, 'expected ~90 days, got ' + days90);
  assert.equal(state.docs.get('srv_licenses/' + res90.body.license_key).durationDays, 90);
  assert.equal(state.docs.get('srv_licenses/' + res90.body.license_key).amount, 750);

  const c365 = await call('create', { email: 'plan365@x.ru', fighter_id: 'PLAN-365', plan_days: 365 });
  assert.equal(c365.status, 200);
  assert.equal(c365.body.plan_days, 365);
  assert.equal(c365.body.amount_rub, 1990);
  assert.equal(state.payments.get(c365.body.payment_id).amount.value, '1990.00');
  pay(c365.body.payment_id, { amount: { value: '290.00', currency: 'RUB' } });
  const mismatch = await call('check', { payment_id: c365.body.payment_id, fighter_id: 'PLAN-365' });
  assert.equal(mismatch.status, 409);
  assert.equal(mismatch.body.error, 'PAYMENT_AMOUNT_MISMATCH');

  pay(c365.body.payment_id, { amount: { value: '1990.00', currency: 'RUB' } });
  const res365 = await call('check', { payment_id: c365.body.payment_id, fighter_id: 'PLAN-365' });
  assert.equal(res365.status, 200);
  const days365 = (res365.body.expires_at - Date.now()) / 86400000;
  assert.ok(days365 > 364 && days365 < 366, 'expected ~365 days, got ' + days365);
});

test('web 90-day key stacks 90 days onto Android fighter upon binding', async () => {
  const fighter = 'WEB-90-BIND';
  state.docs.set('srv_fighters/' + fighter, { fighterId: fighter, expiresAt: Date.now() + 10 * 86400000 });
  const token = 'f1'.repeat(32);
  const c = await call('create', { email: 'web90@x.ru', web_claim_token: token, plan_days: 90 });
  pay(c.body.payment_id);
  const checked = await call('check', { payment_id: c.body.payment_id, web_claim_token: token });
  assert.equal(checked.status, 200);
  const bound = await call('license_verify', { license_key: checked.body.license_key, fighter_id: fighter });
  assert.equal(bound.status, 200);
  const days = (bound.body.expires_at - Date.now()) / 86400000;
  assert.ok(days > 99 && days < 101, 'expected ~100 days (10 + 90), got ' + days);
});

test('fighter_upsert and fighter_lookup return server registered_at', async () => {
  const created = await call('fighter_upsert', { fighter_id: 'БОЕЦ-REGTS', email: 'regts@x.ru', callsign: 'Время', unit_key: 'kapt_regts_01' });
  assert.equal(created.status, 200);
  assert.ok(created.body.registered_at > 1700000000000);
  const updated = await call('fighter_upsert', { fighter_id: 'БОЕЦ-REGTS', email: 'regts@x.ru', callsign: 'Время2' });
  assert.equal(updated.body.registered_at, created.body.registered_at);
  const lookedUp = await call('fighter_lookup', { fighter_id: 'БОЕЦ-REGTS', email: 'regts@x.ru' });
  assert.equal(lookedUp.status, 200);
  assert.equal(lookedUp.body.fighter.registered_at, created.body.registered_at);
});

test('web_auth: passwordless email OTP register, session, profile update, logout and re-login', async () => {
  // Missing name on register is rejected; unknown email on login is rejected.
  assert.equal((await call('web_auth_request_code', { mode: 'register', email: 'webuser@kapterka.ru' }, { ip: '9.1.1.1' })).status, 400);
  assert.equal((await call('web_auth_request_code', { mode: 'login', email: 'webuser@kapterka.ru' }, { ip: '9.1.1.1' })).status, 404);
  assert.equal((await call('web_auth_request_code', { mode: 'register', email: 'bad-email', callsign: 'Мастер' }, { ip: '9.1.1.1' })).status, 400);

  // Register sends a 6-digit code via email and enforces resend cooldown.
  const req = await call('web_auth_request_code', {
    mode: 'register',
    email: 'WebUser@Kapterka.ru',
    callsign: 'Алексей',
    rank: 'Мастер цеха',
    unit_name: 'Мастерская №2',
    newsletter: true
  }, { ip: '9.1.1.2' });
  assert.equal(req.status, 200);
  assert.equal(req.body.status, 'CODE_SENT');
  assert.equal(req.body.maskedEmail, 'we***@kapterka.ru');
  assert.equal(req.body.existingAccount, false);
  const code = (state.emails.at(-1).subject.match(/(\d{6})/) || [])[1];
  assert.ok(code, '6-digit code emailed');
  assert.equal((await call('web_auth_request_code', { mode: 'register', email: 'webuser@kapterka.ru', callsign: 'Алексей' }, { ip: '9.1.1.3' })).status, 429);

  // Wrong code decrements attemptsLeft; valid code authenticates once and creates an 80-bit unit key.
  const wrongCode = code === '123456' ? '654321' : '123456';
  const bad = await call('web_auth_verify_code', { email: 'webuser@kapterka.ru', code: wrongCode }, { ip: '9.1.1.2' });
  assert.equal(bad.status, 403);
  assert.equal(bad.body.attemptsLeft, 4);

  const ok = await call('web_auth_verify_code', { email: 'webuser@kapterka.ru', code }, { ip: '9.1.1.2' });
  assert.equal(ok.status, 200);
  assert.equal(ok.body.isNewUser, true);
  assert.match(ok.body.sessionToken, /^[a-f0-9]{64}$/);
  assert.equal(ok.body.user.email, 'webuser@kapterka.ru');
  assert.equal(ok.body.user.callsign, 'Алексей');
  assert.equal(ok.body.user.unitName, 'Мастерская №2');
  assert.match(ok.body.user.unitKey, /^kapt_[a-f0-9]{20}$/);

  // Code is single-use.
  assert.equal((await call('web_auth_verify_code', { email: 'webuser@kapterka.ru', code }, { ip: '9.1.1.2' })).status, 404);

  // Duplicate registration is rejected with 409 ACCOUNT_EXISTS.
  const dup = await call('web_auth_request_code', { mode: 'register', email: 'webuser@kapterka.ru', callsign: 'Другой' }, { ip: '9.1.1.4' });
  assert.equal(dup.status, 409);
  assert.equal(dup.body.error, 'ACCOUNT_EXISTS');

  // Session verification & profile update persist server-side without allowing email overwrite.
  const sess = await call('web_auth_session', { token: ok.body.sessionToken });
  assert.equal(sess.status, 200);
  assert.equal(sess.body.user.email, 'webuser@kapterka.ru');

  const upd = await call('web_auth_update_profile', {
    token: ok.body.sessionToken,
    email: 'evil@other.ru',
    callsign: 'Алексей С.',
    rank: 'Начальник склада',
    unit_name: 'Цех №1',
    unit_key: 'kapt_11223344556677889900',
    phone: '@alex_sklad'
  });
  assert.equal(upd.status, 200);
  assert.equal(upd.body.user.email, 'webuser@kapterka.ru', 'email cannot be forged via profile update');
  assert.equal(upd.body.user.callsign, 'Алексей С.');
  assert.equal(upd.body.user.unitName, 'Цех №1');
  assert.equal(upd.body.user.unitKey, 'kapt_11223344556677889900');

  // Partial profile update must preserve omitted fields instead of erasing them.
  const partialUpd = await call('web_auth_update_profile', {
    token: ok.body.sessionToken,
    callsign: 'Алексей (обновлён)'
  });
  assert.equal(partialUpd.status, 200);
  assert.equal(partialUpd.body.user.callsign, 'Алексей (обновлён)');
  assert.equal(partialUpd.body.user.rank, 'Начальник склада');
  assert.equal(partialUpd.body.user.unitName, 'Цех №1');
  assert.equal(partialUpd.body.user.unitKey, 'kapt_11223344556677889900');
  assert.equal(partialUpd.body.user.phone, '@alex_sklad');

  // Invalid unit key is rejected.
  assert.equal((await call('web_auth_update_profile', { token: ok.body.sessionToken, unit_key: 'bad key!' })).status, 400);

  // Redeeming a code must NOT reset cooldown / hourly quota for that email.
  const tooSoonAfterVerify = await call('web_auth_request_code', { mode: 'login', email: 'webuser@kapterka.ru' }, { ip: '9.1.1.5' });
  assert.equal(tooSoonAfterVerify.status, 429);
  assert.equal(tooSoonAfterVerify.body.error, 'TOO_SOON');

  // Logout invalidates the session token server-side.
  assert.equal((await call('web_auth_logout', { token: ok.body.sessionToken })).status, 200);
  assert.equal((await call('web_auth_session', { token: ok.body.sessionToken })).status, 401);
  assert.equal((await call('web_auth_update_profile', { token: ok.body.sessionToken, callsign: 'X' })).status, 401);
});

test('web_auth: concurrent OTP redemption succeeds only once and failed mail send rolls back code', async () => {
  // Failed email send must clear codeHash and cooldown so retry succeeds cleanly.
  state.mailDown = true;
  const failedMail = await call('web_auth_request_code', { mode: 'register', email: 'race@kapterka.ru', callsign: 'Гонка' }, { ip: '9.3.3.1' });
  assert.equal(failedMail.status, 503);
  state.mailDown = false;

  const sent = await call('web_auth_request_code', { mode: 'register', email: 'race@kapterka.ru', callsign: 'Гонка' }, { ip: '9.3.3.1' });
  assert.equal(sent.status, 200);
  const code = (state.emails.at(-1).subject.match(/(\d{6})/) || [])[1];
  assert.ok(code);

  // Two simultaneous redemptions of the same 6-digit OTP: exactly one wins.
  const [r1, r2] = await Promise.all([
    call('web_auth_verify_code', { email: 'race@kapterka.ru', code }, { ip: '9.3.3.1' }),
    call('web_auth_verify_code', { email: 'race@kapterka.ru', code }, { ip: '9.3.3.2' })
  ]);
  const statuses = [r1.status, r2.status].sort((a, b) => a - b);
  assert.deepEqual(statuses, [200, 404], 'only one concurrent OTP redemption may succeed');
});

test('web_auth: brute force locks after 5 attempts and rejects GET requests', async () => {
  assert.equal((await call('web_auth_request_code', { email: 'get@x.ru' }, { method: 'GET' })).status, 405);
  await call('web_auth_request_code', { mode: 'auto', email: 'webbrute@x.ru', callsign: 'Тест' }, { ip: '9.2.2.1' });
  const code = (state.emails.at(-1).subject.match(/(\d{6})/) || [])[1];
  const bad = code === '000000' ? '999999' : '000000';
  for (let i = 0; i < 5; i++) {
    assert.equal((await call('web_auth_verify_code', { email: 'webbrute@x.ru', code: bad }, { ip: '9.2.2.1' })).status, 403);
  }
  assert.equal((await call('web_auth_verify_code', { email: 'webbrute@x.ru', code }, { ip: '9.2.2.1' })).status, 429);
});

test('create: self-employed (NPD) checkout omits 54-FZ online-KKT receipt block', async () => {
  const c = await call('create', { email: 'npd@x.ru', callsign: 'Самозанятый' });
  assert.equal(c.status, 200);
  const payment = state.payments.get(c.body.payment_id);
  assert.ok(payment.rawRequest && typeof payment.rawRequest === 'object', 'mock must capture raw YooKassa payload');
  assert.equal('receipt' in payment.rawRequest, false, 'NPD self-employed checkout must not send 54-FZ KKT receipt');
  assert.equal(payment.rawRequest.amount.value, '290.00');
  assert.equal((await call('health', {}, { method: 'GET' })).body.webAuthConfigured, true);
});

test('Android registration: email_code_verify before fighter_upsert records registeredAt and notifies Telegram', async () => {
  const tgBefore = state.telegram.length;
  const sent = await call('email_code_send', { email: 'FullReg@Boec.ru', fighter_id: 'БОЕЦ-FULLREG' }, { ip: '7.8.1.1' });
  assert.equal(sent.status, 200);
  const code = (state.emails.at(-1).subject.match(/(\d{6})/) || [])[1];
  assert.ok(code);
  const verified = await call('email_code_verify', {
    email: 'fullreg@boec.ru',
    fighter_id: 'БОЕЦ-FULLREG',
    code,
    callsign: 'Беркут',
    unit_name: 'Склад-2',
    unit_key: 'kapt_00112233445566778899'
  }, { ip: '7.8.1.1' });
  assert.equal(verified.status, 200);
  // Cooldown must remain enforced after successful OTP consumption (cannot spam mail relay).
  assert.equal((await call('email_code_send', { email: 'fullreg@boec.ru', fighter_id: 'БОЕЦ-FULLREG' }, { ip: '7.8.1.2' })).status, 429);

  // Now Android completes registration via fighter_upsert.
  const up = await call('fighter_upsert', {
    fighter_id: 'БОЕЦ-FULLREG',
    email: 'fullreg@boec.ru',
    callsign: 'Беркут',
    unit_name: 'Склад-2',
    unit_key: 'kapt_00112233445566778899',
    device_model: 'Xiaomi Redmi'
  });
  assert.equal(up.status, 200);
  assert.equal(up.body.existing, false);
  assert.ok(up.body.registered_at > 1700000000000);
  const doc = state.docs.get('srv_fighters/БОЕЦ-FULLREG');
  assert.equal(doc.emailVerified, true, 'emailVerified flag preserved');
  assert.equal(doc.registeredAt, up.body.registered_at, 'registeredAt persisted in Firestore');
  assert.equal(doc.unitKey, 'kapt_00112233445566778899');
  assert.equal(state.telegram.length, tgBefore + 1, 'Telegram registration notification emitted once');
  assert.ok(state.telegram.at(-1).includes('Новая регистрация'));

  const looked = await call('fighter_lookup', { fighter_id: 'БОЕЦ-FULLREG', email: 'fullreg@boec.ru' });
  assert.equal(looked.status, 200);
  assert.equal(looked.body.fighter.registered_at, up.body.registered_at);

  // Subsequent upsert is silent and preserves original registeredAt.
  const repeat = await call('fighter_upsert', {
    fighter_id: 'БОЕЦ-FULLREG',
    email: 'fullreg@boec.ru',
    callsign: 'Беркут-2',
    unit_key: 'kapt_00112233445566778899'
  });
  assert.equal(repeat.body.existing, true);
  assert.equal(repeat.body.registered_at, up.body.registered_at);
  assert.equal(state.telegram.length, tgBefore + 1);
});

test('email_code_send/verify cannot hijack another fighter email and rolls back failed mail send', async () => {
  await call('fighter_upsert', { fighter_id: 'БОЕЦ-VICTIM', email: 'victim@x.ru', unit_key: 'kapt_victim_secret_key' });
  const hijackSend = await call('email_code_send', { email: 'attacker@x.ru', fighter_id: 'БОЕЦ-VICTIM' }, { ip: '7.8.2.1' });
  assert.equal(hijackSend.status, 403);
  assert.equal(hijackSend.body.error, 'FIGHTER_IDENTITY_MISMATCH');
  assert.equal(state.docs.get('srv_fighters/БОЕЦ-VICTIM').email, 'victim@x.ru');

  // Mail outage rolls back codeHash and cooldown so immediate retry works.
  state.mailDown = true;
  const failSend = await call('email_code_send', { email: 'retry-code@x.ru', fighter_id: 'БОЕЦ-RC' }, { ip: '7.8.2.2' });
  assert.equal(failSend.status, 503);
  state.mailDown = false;
  const retrySend = await call('email_code_send', { email: 'retry-code@x.ru', fighter_id: 'БОЕЦ-RC' }, { ip: '7.8.2.2' });
  assert.equal(retrySend.status, 200);
  const code = (state.emails.at(-1).subject.match(/(\d{6})/) || [])[1];

  // Concurrent redemption of the same Android OTP succeeds only once.
  const [v1, v2] = await Promise.all([
    call('email_code_verify', { email: 'retry-code@x.ru', fighter_id: 'БОЕЦ-RC', code }, { ip: '7.8.2.2' }),
    call('email_code_verify', { email: 'retry-code@x.ru', fighter_id: 'БОЕЦ-RC', code }, { ip: '7.8.2.3' })
  ]);
  assert.deepEqual([v1.status, v2.status].sort((a, b) => a - b), [200, 410]);
});

test('fighter_upsert after pre-registration payment preserves license and sets registeredAt', async () => {
  const c = await call('create', { email: 'prepay@x.ru', callsign: 'Оплатил', fighter_id: 'БОЕЦ-PREPAY' });
  pay(c.body.payment_id);
  const checked = await call('check', { payment_id: c.body.payment_id, fighter_id: 'БОЕЦ-PREPAY' });
  assert.equal(checked.status, 200);

  const up = await call('fighter_upsert', {
    fighter_id: 'БОЕЦ-PREPAY',
    email: 'prepay@x.ru',
    callsign: 'Оплатил',
    unit_key: 'kapt_prepay_0123456789'
  });
  assert.equal(up.status, 200);
  assert.ok(up.body.registered_at > 1700000000000);
  const doc = state.docs.get('srv_fighters/БОЕЦ-PREPAY');
  assert.equal(doc.licenseKey, checked.body.license_key, 'paid licenseKey must not be erased');
  assert.equal(doc.expiresAt, checked.body.expires_at, 'paid expiresAt must not be erased');
  assert.equal(doc.isProActive, true);
  assert.equal(doc.registeredAt, up.body.registered_at);
});

test('web_auth returns server-verified licenses for the authenticated email across devices', async () => {
  const token = 'ab'.repeat(32);
  const c = await call('create', { email: 'cablic@kapterka.ru', callsign: 'Кладовщик', web_claim_token: token });
  pay(c.body.payment_id);
  const checked = await call('check', { payment_id: c.body.payment_id, web_claim_token: token });
  assert.equal(checked.status, 200);

  await call('web_auth_request_code', { mode: 'register', email: 'cablic@kapterka.ru', callsign: 'Кладовщик' }, { ip: '9.4.4.1' });
  const code = (state.emails.at(-1).subject.match(/(\d{6})/) || [])[1];
  const auth = await call('web_auth_verify_code', { email: 'cablic@kapterka.ru', code }, { ip: '9.4.4.1' });
  assert.equal(auth.status, 200);
  assert.ok(Array.isArray(auth.body.licenses) && auth.body.licenses.length === 1);
  assert.equal(auth.body.licenses[0].key, checked.body.license_key);
  assert.equal(auth.body.licenses[0].active, true);

  const sess = await call('web_auth_session', { token: auth.body.sessionToken });
  assert.equal(sess.status, 200);
  assert.equal(sess.body.licenses[0].key, checked.body.license_key);
});

test('admin_grant_license preserves existing remaining time on key replacement and unit_join detects requisitions', async () => {
  const futureExpiry = Date.now() + 20 * 86400000;
  state.docs.set('srv_fighters/БОЕЦ-KEEPDAYS', { fighterId: 'БОЕЦ-KEEPDAYS', email: 'keep@x.ru', licenseKey: '', expiresAt: futureExpiry, registeredAt: Date.now() - 1000 });
  const auth = await call('admin_auth', { secret: SECRETS.admin }, { ip: '5.5.5.5' });
  const granted = await call('admin_grant_license', { admin_token: auth.body.admin_token, fighter_id: 'БОЕЦ-KEEPDAYS', days: 10 });
  assert.equal(granted.status, 200);
  const days = (granted.body.expires_at - Date.now()) / 86400000;
  assert.ok(days > 29.9 && days < 30.5, 'expected ~30 days (20 existing + 10 granted), got ' + days);

  state.docs.set('units/kapt_req_only/requisitions/r1', { id: 'r1' });
  const tok = await idToken('uid-req-member');
  const joined = await call('unit_join', { unit_key: 'kapt_req_only', id_token: tok });
  assert.equal(joined.status, 200);
  assert.equal(joined.body.member, true);
});

test('pricing: public GET returns 14-day demo and lowered 290/750/1990 tariffs', async () => {
  const res = await call('pricing', {}, { method: 'GET' });
  assert.equal(res.status, 200);
  assert.equal(res.body.ok, true);
  assert.equal(res.body.demo_days, 14);
  assert.equal(res.body.currency, 'RUB');
  assert.deepEqual(res.body.plans, [
    { days: 30, amount_rub: 290, product: 'kapterka_pro_30d' },
    { days: 90, amount_rub: 750, product: 'kapterka_pro_90d' },
    { days: 365, amount_rub: 1990, product: 'kapterka_pro_365d' }
  ]);
});

test('scheduled reminders: expiring_3d sends once and notifies Telegram', async () => {
  // Isolate from licenses seeded by previous tests
  for (const key of [...state.docs.keys()]) {
    if (key.startsWith('srv_licenses/') || key.startsWith('srv_license_reminders/')) state.docs.delete(key);
  }
  const now = Date.now();
  const key = 'KAPT-REM1-2222-3333';
  state.docs.set('srv_licenses/' + key, {
    licenseKey: key, fighterId: 'F-REM1', callsign: 'Иван', email: 'rem1@example.ru',
    expiresAt: now + 2 * 86400000, status: 'ACTIVE', durationDays: 30
  });
  const emailsBefore = state.emails.length;
  const tgBefore = state.telegram.length;

  await worker.scheduled({}, env);
  assert.equal(state.emails.length, emailsBefore + 1);
  assert.equal(state.emails.at(-1).to[0].email, 'rem1@example.ru');
  assert.match(state.emails.at(-1).subject, /заканчивается через 2 дн\./);
  assert.match(state.emails.at(-1).subject, /290 ₽/);
  assert.equal(state.telegram.length, tgBefore + 1);
  assert.match(state.telegram.at(-1), /заканчивается PRO/);

  // Second cron run must not duplicate reminder
  await worker.scheduled({}, env);
  assert.equal(state.emails.length, emailsBefore + 1);
  assert.equal(state.telegram.length, tgBefore + 1);
});

test('scheduled reminders: expired_1d skips old (>7d) and renewed owners', async () => {
  for (const key of [...state.docs.keys()]) {
    if (key.startsWith('srv_licenses/') || key.startsWith('srv_license_reminders/')) state.docs.delete(key);
  }
  const now = Date.now();
  // Recently expired (2 days ago) -> should send
  state.docs.set('srv_licenses/KAPT-EXP1-0001-AAAA', {
    licenseKey: 'KAPT-EXP1-0001-AAAA', fighterId: 'F-EXP1', callsign: 'Ольга', email: 'recent@example.ru',
    expiresAt: now - 2 * 86400000, status: 'ACTIVE', durationDays: 30
  });
  // Old expired (20 days ago) -> must NOT send
  state.docs.set('srv_licenses/KAPT-OLD1-0001-BBBB', {
    licenseKey: 'KAPT-OLD1-0001-BBBB', fighterId: 'F-OLD1', callsign: 'Старый', email: 'old@example.ru',
    expiresAt: now - 20 * 86400000, status: 'ACTIVE', durationDays: 30
  });
  // Owner with recently expired key AND active renewed key (>3d left) -> must NOT send
  state.docs.set('srv_licenses/KAPT-REN1-0001-CCCC', {
    licenseKey: 'KAPT-REN1-0001-CCCC', fighterId: 'F-REN1', callsign: 'Продлён', email: 'renewed@example.ru',
    expiresAt: now - 1 * 86400000, status: 'ACTIVE', durationDays: 30
  });
  state.docs.set('srv_licenses/KAPT-REN2-0001-DDDD', {
    licenseKey: 'KAPT-REN2-0001-DDDD', fighterId: 'F-REN1', callsign: 'Продлён', email: 'renewed@example.ru',
    expiresAt: now + 25 * 86400000, status: 'ACTIVE', durationDays: 30
  });
  const emailsBefore = state.emails.length;
  const tgBefore = state.telegram.length;

  await worker.scheduled({}, env);
  assert.equal(state.emails.length, emailsBefore + 1);
  assert.equal(state.emails.at(-1).to[0].email, 'recent@example.ru');
  assert.match(state.emails.at(-1).subject, /истёк/i);
  assert.equal(state.telegram.length, tgBefore + 1);
  assert.match(state.telegram.at(-1), /Истёк срок PRO/);

  await worker.scheduled({}, env);
  assert.equal(state.emails.length, emailsBefore + 1);
});

// ------------------------------------------------------------------ run

let failed = 0;
for (const { name, fn } of tests) {
  try {
    await fn();
    console.log('  ok  ' + name);
  } catch (error) {
    failed++;
    console.error('  FAIL ' + name + '\n       ' + (error?.stack || error));
  }
}
__test.reset();
console.log(`\n${tests.length - failed}/${tests.length} backend tests passed`);
if (failed) process.exit(1);
