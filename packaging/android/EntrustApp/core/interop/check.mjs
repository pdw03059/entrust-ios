// 안드로이드 core 가 만든 QR 을 웹 검표 코드(live-core.js)로 검사하고, 웹이 만든 ET1 을 내보낸다.
import { createPublicKey, generateKeyPairSync, sign, verify } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
const L = await import(process.argv[2]);
const v = JSON.parse(readFileSync(process.argv[3], 'utf8'));
const out = {};
if (v.record) {
  const row = v.record;
  const binding = JSON.stringify(['ENTRUST-gate-record-v1', 'fixture-tenant', row.show, row.ticket,
    row.requestKey, row.gate, row.kind, row.count, row.keyVersion, row.scannedAt]);
  const key = createPublicKey({ key: Buffer.from(v.recordKey, 'base64url'), type: 'spki', format: 'der' });
  out.gateRecord = verify('sha256', Buffer.from(binding), { key, dsaEncoding: 'ieee-p1363' },
    Buffer.from(row.sig, 'base64url'));
  if (!out.gateRecord) process.exitCode = 1;
}
const shop = await L.parseShopQr(v.es1); out.es1 = !!shop;
const tk = await L.openTicket(v.et1); out.et1 = tk.ok ? 'ok' : tk.code;
const lr = await L.readLockQr(v.el2, { shopOf: (id) => (id === shop.id ? shop : null) }); out.el2 = lr.ok ? 'ok' : lr.code;
const er = await L.verifyEntryQr(v.eq2, { lockOf: (ck) => (ck === lr.lock.ck ? lr.lock : null), entered: () => null, gate: '1', now: v.now });
out.eq2 = er.ok ? 'ok' : er.code;
const er2 = await L.verifyEntryQr(v.eq2, { lockOf: () => lr.lock, entered: () => null, gate: '1', now: v.now + 11 }); out.eq2_expired = er2.code;
const er3 = await L.verifyEntryQr(v.eq2, { lockOf: () => lr.lock, entered: () => ({ at: 1 }), gate: '1', now: v.now }); out.eq2_again = er3.code;
if (v.eq3) {
  const challenge = await L.verifyGateChallenge(v.eg1, { gate: '1', publicKey: v.gatePk, now: v.now });
  out.eg1 = Boolean(challenge);
  let used = false;
  const challenges = { gate: '1', consume(id) {
    if (!challenge || id !== challenge.id || used) return false;
    used = true;
    return true;
  } };
  const policy = { lockOf: () => lr.lock, entered: () => null, gate: '1', now: v.now, allowLegacy: false, challenges };
  const result = await L.verifyEntryQr(v.eq3, policy);
  out.eq3 = result.ok ? 'ok' : result.code;
  out.eq3_again = (await L.verifyEntryQr(v.eq3, policy)).code;
  if (!out.eg1 || out.eq3 !== 'ok' || out.eq3_again !== 'BAD_CHALLENGE') process.exitCode = 1;
}
// 웹 예매처가 표 발급 → 안드로이드가 열 수 있어야 함
const kp = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign', 'verify']);
const pk = L.b64u(new Uint8Array(await crypto.subtle.exportKey('raw', kp.publicKey)));
const now = Math.floor(Date.now() / 1000);
const terms = { v: 1, ck: 'tk_' + L.b64u(crypto.getRandomValues(new Uint8Array(16))), no: 'WEB-1', show: '웹 공연', venue: '웹 장소', seat: 'B-1', gate: '2', qty: 1,
  lat: 37.5714, lon: 127.0017, r: 300, from: now - 60, to: now + 3600, shop: await L.shopId(pk) };
out.webEt1 = await L.signTicket(terms, { priv: kp.privateKey, pk });
if (process.argv[4]) {
  const gateKeys = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign']);
  const gatePk = L.b64u(await crypto.subtle.exportKey('raw', gateKeys.publicKey));
  const issuer = L.createGateChallenges({ gate: '2', privateKey: gateKeys.privateKey });
  const eg1 = await issuer.issue(now);
  const challenge = await L.verifyGateChallenge(eg1, { gate: '2', publicKey: gatePk, now });
  const session = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign']);
  const sx = L.b64u(await crypto.subtle.exportKey('raw', session.publicKey));
  const device = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const spki = L.b64u(device.publicKey.export({ type: 'spki', format: 'der' }));
  const rp = 'fixture.invalid';
  const org = 'https://fixture.invalid';
  const ad = new Uint8Array(37);
  ad.set(await L.sha256(L.utf8(rp)));
  ad[32] = 5;
  const cd = L.utf8(JSON.stringify({ type: 'webauthn.get', origin: org, challenge: L.b64u(await L.bioChallenge(terms.ck, sx, now, challenge.id)) }));
  const bs = sign('sha256', Buffer.concat([ad, await L.sha256(cd)]), device.privateKey);
  const eq3 = await L.makeEntryQr(terms, { priv: session.privateKey, sx }, { bts: now, cd: L.b64u(cd), ad: L.b64u(ad), bs: L.b64u(bs) }, { now, challenge });
  const opened = await L.openTicket(out.webEt1);
  const el2 = L.lockQr({ tt: opened.t, ts: opened.s, pk: spki, rp, org });
  const manifestKey = generateKeyPairSync('ed25519');
  const manifest = JSON.stringify({ tenant: 'fixture-tenant', show: 'fixture-show', gate: '1', issuedAt: now,
    expiresAt: now + 60, showEndsAt: now + 60, entries: [{ ticket: 'fixture-ticket-001', terms: { ck: terms.ck, qty: 3 },
      keyVersion: 1, pk: null, cancelled: true, channel: 'paper', used: 1, deviceProof: null }] });
  const manifestEnvelope = { manifest,
    signature: sign(null, Buffer.from('ENTRUST-manifest|v1|' + manifest), manifestKey.privateKey).toString('base64url') };
  const manifestSpki = manifestKey.publicKey.export({ format: 'der', type: 'spki' }).toString('base64url');
  writeFileSync(process.argv[4], JSON.stringify({ manifestEnvelope, manifestKey: manifestSpki, now, gatePk, eg1, eq3, el2, es1: L.shopQr({ name: '시험 예매처', pk }) }));
}
console.log(JSON.stringify(out));
