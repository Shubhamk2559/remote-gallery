const test = require('node:test'), assert = require('node:assert'), crypto = require('node:crypto'), fs = require('node:fs'), os = require('node:os');
const { create } = require('./server');

test('register, login, enrol, approve, revoke, restart', async () => {
  const dir = fs.mkdtempSync(os.tmpdir() + '/acc-'), secret = 'x'.repeat(16);
  let server, base;
  const start = async () => { server = create({ dir, secret }); await new Promise(r => server.listen(0, r)); base = `http://127.0.0.1:${server.address().port}`; };
  const stop = () => new Promise(r => { server.closeAllConnections(); server.close(r); });
  const device = () => { const k = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' }); return { ...k, pub: k.publicKey.export({ type: 'spki', format: 'der' }).toString('base64') }; };
  async function call(method, url, body, { dev, token } = {}) {
    const raw = body ? JSON.stringify(body) : '', headers = token ? { authorization: `Bearer ${token}` } : {};
    if (dev) {
      const time = String(Date.now()), nonce = crypto.randomBytes(16).toString('hex');
      const text = [method, url, time, nonce, crypto.createHash('sha256').update(raw).digest('hex')].join('\n');
      Object.assign(headers, { 'x-device': dev.id, 'x-time': time, 'x-nonce': nonce, 'x-sig': crypto.sign('sha256', Buffer.from(text), dev.privateKey).toString('base64') });
    }
    const r = await fetch(base + url, { method, headers, body: raw || undefined });
    return { status: r.status, ...await r.json() };
  }
  await start();
  const login = { email: 'a@example.com', password: 'correct horse battery' };
  const { token } = await call('POST', '/auth/register', login);
  assert.ok(token);
  assert.equal((await call('POST', '/auth/login', { ...login, password: 'wrong password!' })).status, 401);
  const phone = device(), tablet = device();
  const enrol = d => call('POST', '/enroll', { pubkey: d.pub, name: 'd' }, { dev: d, token });
  const a = await enrol(phone); phone.id = a.device;
  const b = await enrol(tablet); tablet.id = b.device;
  assert.deepEqual([a.status, b.status], ['active', 'pending']);
  assert.equal((await call('GET', '/media', null, { dev: tablet })).status, 403);
  await call('POST', `/devices/${tablet.id}`, null, { dev: phone });
  assert.equal((await call('GET', `/media?device=${phone.id}`, null, { dev: tablet })).status, 403, 'approval alone grants no media');
  const put = (version, blob) => call('PUT', '/vault', { version, blob }, { token });
  assert.equal((await put(1, 'wrapped-1')).version, 1);
  assert.equal((await put(1, 'overwrite')).status, 409);
  await stop(); await start();
  const again = await call('POST', '/auth/login', login);
  assert.equal((await call('GET', '/vault', null, { token: again.token })).blob, 'wrapped-1');
  assert.ok((await call('POST', '/auth/login', login)).token);
  const proof = crypto.randomBytes(32).toString('base64');
  assert.ok((await call('PUT', '/recovery', { proof }, { token })).ok);
  const newPassword = 'a brand new password';
  assert.equal((await call('POST', '/auth/reset', { email: login.email, password: newPassword, proof: 'wrong' })).status, 401);
  const reset = await call('POST', '/auth/reset', { email: login.email, password: newPassword, proof });
  assert.equal((await call('GET', '/vault', null, { token })).status, 401, 'reset ends old sessions');
  assert.equal((await call('GET', '/vault', null, { token: reset.token })).blob, 'wrapped-1');
  assert.equal((await call('POST', '/auth/login', login)).status, 401);
  const rejected = device(); rejected.id = (await call('POST', '/enroll', { pubkey: rejected.pub }, { dev: rejected, token: reset.token })).device;
  assert.ok((await call('DELETE', `/devices/${rejected.id}`, null, { dev: phone })).ok);
  assert.equal((await call('GET', '/me', null, { dev: rejected })).status, 401);
  await call('DELETE', `/devices/${tablet.id}`, null, { dev: phone });
  assert.equal((await call('GET', '/me', null, { dev: tablet })).status, 401);
  await call('POST', '/auth/logout', null, { token: reset.token });
  assert.equal((await call('GET', '/vault', null, { token: reset.token })).status, 401);
  await stop();
});
