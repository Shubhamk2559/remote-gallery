const test = require('node:test'), assert = require('node:assert'), crypto = require('node:crypto'), fs = require('node:fs'), os = require('node:os'), http = require('node:http');
const { create } = require('./server');
const { sign, s3Store } = require('./storage');
const sha = b => crypto.createHash('sha256').update(b).digest('hex');
const listen = s => new Promise(r => s.listen(0, () => r(`http://127.0.0.1:${s.address().port}`)));
const stop = s => { s.closeAllConnections(); s.close(); };

test('SigV4 matches the published AWS GET Object example', () => {
  const h = sign({ method: 'GET', url: 'https://examplebucket.s3.amazonaws.com/test.txt', headers: { range: 'bytes=0-9' }, payload: sha(''),
    region: 'us-east-1', keyId: 'AKIAIOSFODNN7EXAMPLE', secret: 'wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY', now: new Date('2013-05-24T00:00:00Z') });
  assert.ok(h.authorization.endsWith('Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41'), h.authorization);
});

async function setup(options = {}) {
  const server = create({ dir: fs.mkdtempSync(os.tmpdir() + '/rg'), secret: 'test-secret-123456', ...options });
  const base = await listen(server);
  const device = () => { const k = crypto.generateKeyPairSync('ec', { namedCurve: 'P-256' }); return { key: k.privateKey, pub: k.publicKey.export({ type: 'spki', format: 'der' }).toString('base64') }; };
  async function call(d, method, url, body, headers = {}) {
    const raw = Buffer.isBuffer(body) ? body : Buffer.from(body ? JSON.stringify(body) : '');
    const time = String(Date.now()), nonce = crypto.randomBytes(16).toString('hex');
    const sig = crypto.sign('sha256', Buffer.from([method, url, time, nonce, sha(raw)].join('\n')), d.key).toString('base64');
    const sent = { 'x-device': d.id || '', 'x-time': time, 'x-nonce': nonce, 'x-sig': sig, ...headers };
    const res = await fetch(base + url, { method, body: raw.length ? raw : undefined, headers: sent });
    const data = Buffer.from(await res.arrayBuffer());
    return { status: res.status, data, sent, json: res.headers.get('content-type') === 'application/json' ? JSON.parse(data) : null };
  }
  const a = device(), b = device();
  const g = (await call(a, 'POST', '/groups', { group: 'NURTURE', name: 'A', pubkey: a.pub }, { 'x-setup': 'test-secret-123456' })).json; a.id = g.device;
  b.id = (await call(b, 'POST', '/join', { invite: g.invite, name: 'B', pubkey: b.pub, boxkey: 'box-b' })).json.device;
  return { server, base, call, device, a, b, g };
}
async function upload(call, d, key, bytes) {
  const url = `/media/${key}/orig`;
  await call(d, 'PUT', url, { size: bytes.length, sha: sha(bytes) });
  return { url, res: await call(d, 'PATCH', url + '?offset=0', bytes) };
}

test('S3 store: upload, retry after outage, Range download, deletion retried', async () => {
  const objects = new Map(); let down = true;
  const s3 = http.createServer(async (req, res) => {
    const chunks = []; for await (const c of req) chunks.push(c);
    if (down) return res.writeHead(503).end();
    assert.match(req.headers.authorization, /^AWS4-HMAC-SHA256 /);
    if (req.method === 'PUT') { objects.set(req.url, Buffer.concat(chunks)); return res.end(); }
    if (req.method === 'DELETE') { objects.delete(req.url); return res.writeHead(204).end(); }
    const [, x, y] = /bytes=(\d+)-(\d+)/.exec(req.headers.range);
    res.writeHead(206).end(objects.get(req.url).subarray(+x, +y + 1));
  });
  const store = s3Store({ endpoint: await listen(s3), bucket: 'gallery', keyId: 'k', secret: 's' });
  const { server, call, a } = await setup({ store });
  try {
    const bytes = crypto.randomBytes(1000);
    const first = await upload(call, a, 'ab'.repeat(16), bytes);
    assert.equal(first.res.status, 502);
    assert.equal((await call(a, 'GET', first.url)).status, 404, 'not available until stored');
    down = false;
    assert.equal((await call(a, 'PATCH', first.url + '?offset=1000')).json.done, true);
    assert.equal(objects.size, 1);
    assert.deepEqual((await call(a, 'PUT', first.url, { size: 1000, sha: sha(bytes) })).json, { offset: 1000, done: true });
    const part = await call(a, 'GET', first.url, null, { range: 'bytes=10-19' });
    assert.equal(part.status, 206); assert.deepEqual(part.data, bytes.subarray(10, 20));
    await call(a, 'DELETE', `/media/${'ab'.repeat(16)}`);
    assert.equal(objects.size, 0);
  } finally { stop(server); stop(s3); }
});

test('group name alone, replay, rotation and weak keys are rejected; keys and leaving work', async () => {
  const { server, base, call, device, a, b, g } = await setup();
  try {
    const x = device();
    assert.equal((await call(x, 'POST', '/join', { invite: 'NURTURE', name: 'X', pubkey: x.pub })).status, 404);
    const rsa = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
    const weak = { key: rsa.privateKey, pub: rsa.publicKey.export({ type: 'spki', format: 'der' }).toString('base64') };
    assert.equal((await call(weak, 'POST', '/join', { invite: g.invite, pubkey: weak.pub })).status, 401);
    const me = await call(a, 'GET', '/me');
    assert.equal((await fetch(base + '/me', { headers: me.sent })).status, 401, 'replay');
    await call(a, 'POST', '/invite');
    assert.equal((await call(x, 'POST', '/join', { invite: g.invite, name: 'X', pubkey: x.pub })).status, 404, 'old invite');
    await call(a, 'POST', `/devices/${b.id}`);
    assert.equal((await call(b, 'PUT', `/grants/${a.id}`, { key: 'wrapped-for-a' })).status, 200);
    const seen = (await call(a, 'GET', '/me')).json.devices.find(d => d.id === b.id);
    assert.equal(seen.boxkey, 'box-b'); assert.equal(seen.wrapped, 'wrapped-for-a');
    assert.equal((await call(b, 'DELETE', `/devices/${a.id}`)).status, 403);
    assert.equal((await call(a, 'DELETE', `/devices/${a.id}`)).status, 400, 'owner cannot leave');
    assert.equal((await call(b, 'DELETE', `/devices/${b.id}`)).status, 200, 'member can leave');
    assert.equal((await call(b, 'GET', '/me')).status, 401);
  } finally { stop(server); }
});

test('pagination returns every item once', async () => {
  const { server, call, a } = await setup();
  try {
    for (let i = 0; i < 105; i++) await upload(call, a, i.toString(16).padStart(32, '0'), Buffer.from('x' + i));
    const one = (await call(a, 'GET', '/media')).json, two = (await call(a, 'GET', `/media?after=${one.next}`)).json;
    assert.equal(one.items.length, 100); assert.equal(two.items.length, 5);
    assert.equal(new Set([...one.items, ...two.items].map(m => m.key)).size, 105);
  } finally { stop(server); }
});

test('cursor never repeats after delete and re-upload; a pending device can withdraw', async () => {
  const { server, call, device, a, g } = await setup({ quota: 12345 });
  try {
    const key = 'ab'.repeat(16), bytes = Buffer.from('same-bytes');
    await upload(call, a, key, bytes);
    await call(a, 'DELETE', `/media/${key}`);
    const seen = (await call(a, 'GET', '/media')).json.next;
    await upload(call, a, key, bytes);
    assert.equal((await call(a, 'GET', `/media?after=${seen}`)).json.items.length, 1);
    const me = (await call(a, 'GET', '/me')).json;
    assert.equal(me.owner, a.id); assert.equal(me.quota, 12345);
    const p = device(); p.id = (await call(p, 'POST', '/join', { invite: g.invite, name: 'P', pubkey: p.pub })).json.device;
    assert.equal((await call(p, 'DELETE', `/devices/${a.id}`)).status, 403);
    assert.equal((await call(p, 'DELETE', `/devices/${p.id}`)).status, 200);
  } finally { stop(server); }
});
