const http = require('node:http'), fs = require('node:fs'), path = require('node:path'), crypto = require('node:crypto');
const { DatabaseSync } = require('node:sqlite');
const accounts = require('./accounts');
const { localStore, s3Store } = require('./storage');
const sha = b => crypto.createHash('sha256').update(b).digest('hex');
const rnd = () => crypto.randomBytes(16).toString('hex');
const fail = (code, msg) => { throw Object.assign(new Error(msg), { code }); };

function create({ dir, secret, quota = 5e9, store }) {
  if (!secret || secret.length < 16) throw new Error('SETUP_SECRET must be 16+ characters');
  fs.mkdirSync(dir, { recursive: true });
  store ||= localStore(dir);
  const db = new DatabaseSync(path.join(dir, 'db.sqlite'));
  db.exec(fs.readFileSync(path.join(__dirname, 'schema.sql'), 'utf8'));
  const one = (q, ...a) => db.prepare(q).get(...a), all = (q, ...a) => db.prepare(q).all(...a), run = (q, ...a) => db.prepare(q).run(...a);
  const users = accounts(db);
  // Columns added after the first release; ALTER fails harmlessly once they exist.
  for (const c of ['devices ADD COLUMN boxkey TEXT', 'grants ADD COLUMN wrapped TEXT']) try { db.exec(`ALTER TABLE ${c}`); } catch {}
  const name = (d, k, p) => `${d}.${k}.${p}`, busy = new Set();
  // Deletions are recorded first and retried until the store confirms them.
  async function drop(n) {
    run('INSERT OR IGNORE INTO trash VALUES(?)', n);
    try { await store.del(n); run('DELETE FROM trash WHERE name=?', n); } catch (e) { console.error(e.message); }
  }
  const file = (d, k, p) => path.join(dir, `${d}.${k}.${p}`);
  const size = f => fs.existsSync(f) ? fs.statSync(f).size : 0;
  // A counter, not MAX(seq): replaced rows must never hand out a cursor value twice.
  run('INSERT OR IGNORE INTO cursor SELECT 1, COALESCE(MAX(seq),0) FROM media');
  const nextSeq = () => one('UPDATE cursor SET n=n+1 RETURNING n').n;
  const nonces = new Map(), hits = new Map();
  const sweep = setInterval(() => { hits.clear(); for (const [n, t] of nonces) if (t < Date.now()) nonces.delete(n);
    for (const t of all('SELECT name FROM trash LIMIT 50')) if (!busy.has(t.name)) drop(t.name); }, 60000).unref();

  function verify(req, body, pubkey) {
    const { 'x-time': time, 'x-nonce': nonce = '', 'x-sig': sig = '' } = req.headers;
    if (!(Math.abs(Date.now() - Number(time)) < 120000) || nonce.length < 16) fail(401, 'stale request');
    const text = [req.method, req.url, time, nonce, sha(body)].join('\n');
    let ok = false;
    try {
      const key = crypto.createPublicKey({ key: Buffer.from(pubkey, 'base64'), format: 'der', type: 'spki' });
      ok = key.asymmetricKeyDetails?.namedCurve === 'prime256v1' && crypto.verify('sha256', Buffer.from(text), key, Buffer.from(sig, 'base64'));
    } catch {}
    if (!ok || nonces.has(nonce)) fail(401, 'bad signature');
    nonces.set(nonce, Date.now() + 240000);
  }

  async function removeDevice(id) {
    const names = all('SELECT key,part FROM media WHERE device=?', id).map(m => name(id, m.key, m.part));
    // Access is cut synchronously, before any storage call.
    run('DELETE FROM media WHERE device=?', id); run('DELETE FROM grants WHERE source=? OR viewer=?', id, id); run('DELETE FROM devices WHERE id=?', id);
    for (const n of names) { fs.rmSync(path.join(dir, n), { force: true }); await drop(n); }
  }
  async function erase(device, key) {
    const parts = all('SELECT part FROM media WHERE device=? AND key=? AND deleted=0', device, key);
    for (const m of parts) run('UPDATE media SET deleted=1,done=0,size=0,meta=NULL,seq=? WHERE device=? AND key=? AND part=?', nextSeq(), device, key, m.part);
    for (const m of parts) { fs.rmSync(file(device, key, m.part), { force: true }); await drop(name(device, key, m.part)); }
  }

  async function route(req, res) {
    const url = new URL(req.url, 'http://x'), p = url.pathname.split('/').filter(Boolean);
    if (url.pathname === '/health') return { ok: true };
    const ip = req.socket.remoteAddress;
    hits.set(ip, (hits.get(ip) || 0) + 1);
    if (hits.get(ip) > 3000) fail(429, 'slow down');
    const chunks = []; let n = 0;
    for await (const c of req) { if ((n += c.length) > (req.method === 'PATCH' ? 4 << 20 : 16384)) fail(413, 'too large'); chunks.push(c); }
    const raw = Buffer.concat(chunks);
    const json = () => { try { return JSON.parse(raw.toString() || '{}') || {}; } catch { return fail(400, 'bad json'); } };

    const token = String(req.headers.authorization || '').replace(/^Bearer /, '');
    if (req.method === 'POST' && p[0] === 'auth') return users.auth(p[1], json(), token);
    if (url.pathname === '/vault' && (req.method === 'GET' || req.method === 'PUT')) return users.vault(token, req.method === 'PUT' && json());
    if (req.method === 'PUT' && url.pathname === '/recovery') return users.setRecovery(token, json());
    // Account enrolment: the first device owns the account's group; later ones wait for its approval.
    if (req.method === 'POST' && url.pathname === '/enroll') {
      const b = json(), pub = String(b.pubkey || ''), boxkey = String(b.boxkey || '');
      verify(req, raw, pub);
      if (boxkey.length > 200) fail(400, 'bad key');
      const user = users.session(token), id = sha(pub).slice(0, 32);
      const old = one('SELECT * FROM devices WHERE id=?', id);
      if (old) return old.grp === user.grp ? { device: id, status: old.status } : fail(409, 'already registered');
      // No await below, so two first devices cannot both create a group.
      const first = !user.grp, grp = user.grp || rnd(), status = first ? 'active' : 'pending';
      if (one('SELECT COUNT(*) n FROM devices WHERE grp=?', grp).n >= 20) fail(429, 'group full');
      if (first) { run('INSERT INTO groups VALUES(?,?,?,?)', grp, 'My devices', rnd(), id); users.setGroup(user.id, grp); }
      run('INSERT INTO devices(id,grp,name,pubkey,status,boxkey) VALUES(?,?,?,?,?,?)', id, grp, String(b.name || '').slice(0, 40), pub, status, boxkey || null);
      return { device: id, status };
    }

    if (req.method === 'POST' && (p[0] === 'groups' || p[0] === 'join')) {
      const b = json(), name = String(b.name || '').slice(0, 40), pub = String(b.pubkey || '');
      verify(req, raw, pub);
      const id = sha(pub).slice(0, 32), boxkey = String(b.boxkey || '');
      if (boxkey.length > 200) fail(400, 'bad key');
      if (one('SELECT 1 FROM devices WHERE id=?', id)) fail(409, 'already registered');
      let g;
      if (p[0] === 'groups') {
        if (req.headers['x-setup'] !== secret) fail(403, 'setup secret required');
        g = { id: rnd(), name: String(b.group || '').slice(0, 40), invite: rnd() };
        run('INSERT INTO groups VALUES(?,?,?,?)', g.id, g.name, g.invite, id);
      } else g = one('SELECT * FROM groups WHERE invite=?', String(b.invite)) || fail(404, 'invite invalid');
      if (one('SELECT COUNT(*) n FROM devices WHERE grp=?', g.id).n >= 20) fail(429, 'group full');
      run('INSERT INTO devices(id,grp,name,pubkey,status,boxkey) VALUES(?,?,?,?,?,?)', id, g.id, name, pub, p[0] === 'groups' ? 'active' : 'pending', boxkey || null);
      return { device: id, group: g.name, invite: p[0] === 'groups' ? g.invite : undefined };
    }

    const me = one('SELECT * FROM devices WHERE id=?', String(req.headers['x-device'])) || fail(401, 'unknown device');
    verify(req, raw, me.pubkey);
    const g = one('SELECT * FROM groups WHERE id=?', me.grp), owner = g.owner === me.id;
    if (req.method === 'GET' && p[0] === 'me') {
      const devices = me.status !== 'active' ? [] : all(`SELECT id,name,status,pubkey,boxkey,
        (SELECT wrapped FROM grants WHERE source=d.id AND viewer=?) wrapped,
        EXISTS(SELECT 1 FROM grants WHERE source=d.id AND viewer=?) canView,
        EXISTS(SELECT 1 FROM grants WHERE source=? AND viewer=d.id) canViewMe,
        (SELECT COUNT(*) FROM media WHERE device=d.id AND part='orig' AND done=1) synced,
        (SELECT COALESCE(SUM(size),0) FROM media WHERE device=d.id) bytes,
        (SELECT MAX(at) FROM media WHERE device=d.id AND done=1) lastSync
        FROM devices d WHERE grp=?`, me.id, me.id, me.id, g.id);
      return { status: me.status, group: g.name, owner: g.owner, quota, invite: owner ? g.invite : undefined, devices };
    }
    // A pending device may withdraw its own request.
    if (me.status !== 'active' && !(req.method === 'DELETE' && url.pathname === `/devices/${me.id}`)) fail(403, 'waiting for approval');

    const member = id => one('SELECT * FROM devices WHERE id=? AND grp=?', String(id), g.id) || fail(404, 'no such device');
    if (p[0] === 'devices' && p[1]) {
      const leaving = req.method === 'DELETE' && p[1] === me.id && !owner;
      if (!owner && !leaving) fail(403, 'owner only');
      const d = member(p[1]);
      if (req.method === 'POST') run("UPDATE devices SET status='active' WHERE id=?", d.id);
      else if (req.method === 'DELETE' && d.id !== g.owner) await removeDevice(d.id);
      else fail(400, 'not allowed');
      return { ok: true };
    }
    if (p[0] === 'invite' && req.method === 'POST') {
      if (!owner) fail(403, 'owner only');
      const invite = rnd(); run('UPDATE groups SET invite=? WHERE id=?', invite, g.id); return { invite };
    }
    // Only the gallery's own device can grant or revoke viewing.
    if (p[0] === 'grants' && p[1]) {
      const v = member(p[1]);
      const wrapped = req.method === 'PUT' ? String(json().key || '') : '';
      if (wrapped.length > 500) fail(400, 'bad key');
      if (req.method === 'PUT' && v.status === 'active') run(`INSERT INTO grants(source,viewer,wrapped) VALUES(?,?,?)
        ON CONFLICT(source,viewer) DO UPDATE SET wrapped=COALESCE(excluded.wrapped,wrapped)`, me.id, v.id, wrapped || null);
      else if (req.method === 'DELETE') run('DELETE FROM grants WHERE source=? AND viewer=?', me.id, v.id);
      else fail(400, 'not allowed');
      return { ok: true };
    }
    if (p[0] !== 'media') fail(404, 'not found');

    const source = url.searchParams.get('device') || me.id;
    if (source !== me.id && (req.method !== 'GET' || !one('SELECT 1 FROM grants WHERE source=? AND viewer=?', source, me.id))) fail(403, 'no access');
    const [, key, part] = p;
    if (req.method === 'GET' && !key) {
      const items = all('SELECT key,part,size,sha,meta,deleted,seq FROM media WHERE device=? AND seq>? ORDER BY seq LIMIT 100', source, Number(url.searchParams.get('after')) || 0);
      return { items, next: items.at(-1)?.seq ?? null };
    }
    if (req.method === 'DELETE') {
      if (!key) run('DELETE FROM grants WHERE source=?', me.id);
      for (const k of key ? [key] : all('SELECT DISTINCT key FROM media WHERE device=?', me.id).map(r => r.key)) await erase(me.id, k);
      return { ok: true };
    }
    if (!/^[a-f0-9]{16,64}$/.test(key) || !['thumb', 'orig'].includes(part)) fail(400, 'bad key');
    const f = file(source, key, part), find = () => one('SELECT * FROM media WHERE device=? AND key=? AND part=? AND deleted=0', source, key, part);

    if (req.method === 'PUT') {
      const b = json();
      if (!Number.isSafeInteger(b.size) || b.size < 1 || !/^[a-f0-9]{64}$/.test(b.sha) || String(b.meta || '').length > 8000) fail(400, 'bad metadata');
      const old = find();
      if (old && old.sha === b.sha && old.size === b.size) return { offset: old.done ? old.size : size(f), done: !!old.done };
      if (busy.has(name(source, key, part))) fail(409, 'upload busy');
      const used = one('SELECT COALESCE(SUM(m.size),0) n FROM media m JOIN devices d ON d.id=m.device WHERE d.grp=?', g.id).n;
      if (used - (old?.size || 0) + b.size > quota) fail(507, 'storage quota exceeded');
      fs.rmSync(f, { force: true });
      if (old?.done) await drop(name(me.id, key, part));
      run('INSERT OR REPLACE INTO media(device,key,part,size,sha,meta,at) VALUES(?,?,?,?,?,?,?)', me.id, key, part, b.size, b.sha, b.meta || null, Date.now());
      return { offset: 0, done: false };
    }
    const m = find() || fail(404, 'not found');
    const obj = name(source, key, part);
    if (req.method === 'PATCH') {
      if (m.done) return { offset: m.size, done: true };
      if (busy.has(obj)) fail(409, 'upload busy');
      const at = size(f);
      if (Number(url.searchParams.get('offset')) !== at || at + raw.length > m.size) fail(409, 'offset mismatch');
      fs.appendFileSync(f, raw);
      if (at + raw.length < m.size) return { offset: at + raw.length, done: false };
      busy.add(obj);
      try {
        const h = crypto.createHash('sha256');
        for await (const c of fs.createReadStream(f)) h.update(c);
        if (h.digest('hex') !== m.sha) { fs.rmSync(f, { force: true }); fail(422, 'hash mismatch'); }
        // On failure the staged file stays, so an empty PATCH at the same offset retries.
        try { await store.put(obj, f); } catch (e) { console.error(e.message); fail(502, 'storage unavailable, retry'); }
        run('DELETE FROM trash WHERE name=?', obj);
        const saved = run('UPDATE media SET done=1,seq=?,at=? WHERE device=? AND key=? AND part=? AND sha=? AND deleted=0', nextSeq(), Date.now(), me.id, key, part, m.sha);
        if (!saved.changes) { await drop(obj); fail(409, 'deleted during upload'); }
        return { offset: m.size, done: true };
      } finally { busy.delete(obj); }
    }
    if (req.method !== 'GET' || !m.done) fail(404, 'not available');
    let start = 0, end = m.size - 1, status = 200;
    const r = /^bytes=(\d*)-(\d*)$/.exec(req.headers.range || '');
    if (r && (r[1] || r[2])) {
      if (r[1]) { start = +r[1]; if (r[2]) end = Math.min(+r[2], end); } else start = Math.max(0, m.size - +r[2]);
      if (start > end) fail(416, 'bad range');
      status = 206;
    }
    let body;
    try { body = await store.get(obj, start, end); } catch (e) { console.error(e.message); fail(502, 'storage unavailable, retry'); }
    // Access may have been revoked while storage was answering.
    if (source !== me.id && !one('SELECT 1 FROM grants WHERE source=? AND viewer=?', source, me.id)) { body.destroy(); fail(403, 'no access'); }
    if (status === 206) res.setHeader('content-range', `bytes ${start}-${end}/${m.size}`);
    res.writeHead(status, { 'content-type': 'application/octet-stream', 'content-length': end - start + 1, 'accept-ranges': 'bytes', 'cache-control': 'private, no-store' });
    body.on('error', () => res.destroy()).pipe(res);
    res.on('close', () => body.destroy());
  }

  const server = http.createServer((req, res) => route(req, res).then(out => {
    if (out) { res.writeHead(200, { 'content-type': 'application/json' }); res.end(JSON.stringify(out)); }
  }).catch(e => {
    const code = e.code >= 400 && e.code < 600 ? e.code : 500;
    if (code === 500) console.error(e);
    if (!res.headersSent) res.writeHead(code, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ error: code === 500 ? 'server error' : e.message }));
  }));
  server.on('close', () => { clearInterval(sweep); db.close(); });
  return server;
}
module.exports = { create };
if (require.main === module) {
  const e = process.env;
  const store = e.S3_BUCKET ? s3Store({ endpoint: e.S3_ENDPOINT, bucket: e.S3_BUCKET, region: e.S3_REGION, keyId: e.S3_ACCESS_KEY_ID, secret: e.S3_SECRET_ACCESS_KEY }) : undefined;
  create({ dir: e.DATA_DIR || './data', secret: e.SETUP_SECRET, quota: Number(e.QUOTA_BYTES) || 5e9, store }).listen(e.PORT || 8090);
}
