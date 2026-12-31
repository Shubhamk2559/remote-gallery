const test = require('node:test'), assert = require('node:assert'), crypto = require('node:crypto'), fs = require('node:fs'), os = require('node:os');
const { create } = require('./server');
const sha = b => crypto.createHash('sha256').update(b).digest('hex');

test('approval, consent, resumable upload, paging, range, revoke', async () => {
  const server = create({ dir: fs.mkdtempSync(os.tmpdir() + '/rg'), secret: 'test-secret-123456', quota: 1000 });
  await new Promise(r => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  const device = () => { const k = crypto.generateKeyPairSync('ec', { namedCurve: 'P-256' }); return { key: k.privateKey, pub: k.publicKey.export({ type: 'spki', format: 'der' }).toString('base64') }; };
  async function call(d, method, url, body, headers = {}) {
    const raw = Buffer.isBuffer(body) ? body : Buffer.from(body ? JSON.stringify(body) : '');
    const time = String(Date.now()), nonce = crypto.randomBytes(16).toString('hex');
    const sig = crypto.sign('sha256', Buffer.from([method, url, time, nonce, sha(raw)].join('\n')), d.key).toString('base64');
    const res = await fetch(base + url, { method, body: raw.length ? raw : undefined, headers: { 'x-device': d.id || '', 'x-time': time, 'x-nonce': nonce, 'x-sig': sig, ...headers } });
    const data = Buffer.from(await res.arrayBuffer());
    return { status: res.status, data, json: res.headers.get('content-type') === 'application/json' ? JSON.parse(data) : null };
  }
  try {
    const a = device(), b = device();
    const g = (await call(a, 'POST', '/groups', { group: 'NURTURE', name: 'A', pubkey: a.pub }, { 'x-setup': 'test-secret-123456' })).json; a.id = g.device;
    b.id = (await call(b, 'POST', '/join', { invite: g.invite, name: 'B', pubkey: b.pub })).json.device;
    assert.equal((await call(b, 'GET', '/media')).status, 403);
    assert.equal((await call(a, 'POST', `/devices/${b.id}`)).status, 200);
    assert.equal((await call(a, 'GET', `/media?device=${b.id}`)).status, 403, 'group owner cannot view without consent');
    const photo = Buffer.from('encrypted-photo-bytes'), url = `/media/${'ab'.repeat(16)}/orig`, info = { size: photo.length, sha: sha(photo) };
    await call(b, 'PUT', url, info);
    await call(b, 'PATCH', url + '?offset=0', photo.subarray(0, 5));
    assert.equal((await call(b, 'PUT', url, info)).json.offset, 5, 'resume');
    assert.equal((await call(b, 'PATCH', url + '?offset=0', photo)).status, 409);
    assert.equal((await call(b, 'PATCH', url + '?offset=5', photo.subarray(5))).json.done, true);
    assert.equal((await call(b, 'PUT', url, info)).json.done, true, 'no duplicate upload');
    assert.equal((await call(b, 'PUT', `/media/${'cd'.repeat(16)}/orig`, { size: 5000, sha: sha('x') })).status, 507);
    await call(b, 'PUT', `/grants/${a.id}`);
    const list = (await call(a, 'GET', `/media?device=${b.id}`)).json;
    assert.equal(list.items.length, 1);
    assert.equal((await call(a, 'GET', `/media?device=${b.id}&after=${list.next}`)).json.items.length, 0);
    const part = await call(a, 'GET', `${url}?device=${b.id}`, null, { range: 'bytes=0-8' });
    assert.equal(part.status, 206); assert.equal(part.data.toString(), 'encrypted');
    await call(b, 'DELETE', `/grants/${a.id}`);
    assert.equal((await call(a, 'GET', `${url}?device=${b.id}`)).status, 403);
    await call(a, 'DELETE', `/devices/${b.id}`);
    assert.equal((await call(b, 'GET', '/me')).status, 401);
  } finally { server.closeAllConnections(); server.close(); }
});
