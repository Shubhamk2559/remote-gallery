const http = require('node:http'), fs = require('node:fs'), path = require('node:path'), crypto = require('node:crypto');
const { DatabaseSync } = require('node:sqlite');
const sha = b => crypto.createHash('sha256').update(b).digest('hex');
const rnd = () => crypto.randomBytes(16).toString('hex');
const fail = (code, msg) => { throw Object.assign(new Error(msg), { code }); };

function create({ dir, secret, quota = 5e9 }) {
  if (!secret || secret.length < 16) throw new Error('SETUP_SECRET must be 16+ characters');
  fs.mkdirSync(dir, { recursive: true });
  const db = new DatabaseSync(path.join(dir, 'db.sqlite'));
  db.exec(fs.readFileSync(path.join(__dirname, 'schema.sql'), 'utf8'));
  const one = (q, ...a) => db.prepare(q).get(...a), all = (q, ...a) => db.prepare(q).all(...a), run = (q, ...a) => db.prepare(q).run(...a);
  const file = (d, k, p) => path.join(dir, `${d}.${k}.${p}`);
  const size = f => fs.existsSync(f) ? fs.statSync(f).size : 0;
  const nextSeq = () => one('SELECT COALESCE(MAX(seq),0)+1 n FROM media').n;
  const nonces = new Map(), hits = new Map();
  const sweep = setInterval(() => { hits.clear(); for (const [n, t] of nonces) if (t < Date.now()) nonces.delete(n); }, 60000).unref();

  function verify(req, body, pubkey) {
    const { 'x-time': time, 'x-nonce': nonce = '', 'x-sig': sig = '' } = req.headers;
    if (!(Math.abs(Date.now() - Number(time)) < 120000) || nonce.length < 16) fail(401, 'stale request');
    const text = [req.method, req.url, time, nonce, sha(body)].join('\n');
    let ok = false;
    try { ok = crypto.verify('sha256', Buffer.from(text), { key: Buffer.from(pubkey, 'base64'), format: 'der', type: 'spki' }, Buffer.from(sig, 'base64')); } catch {}
    if (!ok || nonces.has(nonce)) fail(401, 'bad signature');
    nonces.set(nonce, Date.now() + 240000);
  }

  function removeDevice(id) {
    for (const m of all('SELECT key,part FROM media WHERE device=?', id)) fs.rmSync(file(id, m.key, m.part), { force: true });
    run('DELETE FROM media WHERE device=?', id); run('DELETE FROM grants WHERE source=? OR viewer=?', id, id); run('DELETE FROM devices WHERE id=?', id);
  }
  function erase(device, key) {
    for (const m of all('SELECT part FROM media WHERE device=? AND key=? AND deleted=0', device, key)) {
      fs.rmSync(file(device, key, m.part), { force: true });
      run('UPDATE media SET deleted=1,done=0,size=0,meta=NULL,seq=? WHERE device=? AND key=? AND part=?', nextSeq(), device, key, m.part);
    }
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
    const json = () => { try { return JSON.parse(raw.toString()) || {}; } catch { return fail(400, 'bad json'); } };

    if (req.method === 'POST' && (p[0] === 'groups' || p[0] === 'join')) {
      const b = json(), name = String(b.name || '').slice(0, 40), pub = String(b.pubkey || '');
      verify(req, raw, pub);
      const id = sha(pub).slice(0, 32);
      if (one('SELECT 1 FROM devices WHERE id=?', id)) fail(409, 'already registered');
      let g;
      if (p[0] === 'groups') {
        if (req.headers['x-setup'] !== secret) fail(403, 'setup secret required');
        g = { id: rnd(), name: String(b.group || '').slice(0, 40), invite: rnd() };
        run('INSERT INTO groups VALUES(?,?,?,?)', g.id, g.name, g.invite, id);
      } else g = one('SELECT * FROM groups WHERE invite=?', String(b.invite)) || fail(404, 'invite invalid');
      if (one('SELECT COUNT(*) n FROM devices WHERE grp=?', g.id).n >= 20) fail(429, 'group full');
      run('INSERT INTO devices VALUES(?,?,?,?,?)', id, g.id, name, pub, p[0] === 'groups' ? 'active' : 'pending');
      return { device: id, group: g.name, invite: p[0] === 'groups' ? g.invite : undefined };
    }

    const me = one('SELECT * FROM devices WHERE id=?', String(req.headers['x-device'])) || fail(401, 'unknown device');
    verify(req, raw, me.pubkey);
    const g = one('SELECT * FROM groups WHERE id=?', me.grp), owner = g.owner === me.id;
    if (req.method === 'GET' && p[0] === 'me') {
      const devices = me.status !== 'active' ? [] : all(`SELECT id,name,status,
        EXISTS(SELECT 1 FROM grants WHERE source=d.id AND viewer=?) canView,
        EXISTS(SELECT 1 FROM grants WHERE source=? AND viewer=d.id) canViewMe,
        (SELECT COUNT(*) FROM media WHERE device=d.id AND part='orig' AND done=1) synced,
        (SELECT COALESCE(SUM(size),0) FROM media WHERE device=d.id) bytes,
        (SELECT MAX(at) FROM media WHERE device=d.id AND done=1) lastSync
        FROM devices d WHERE grp=?`, me.id, me.id, g.id);
      return { status: me.status, group: g.name, invite: owner ? g.invite : undefined, devices };
    }
    if (me.status !== 'active') fail(403, 'waiting for approval');

    const member = id => one('SELECT * FROM devices WHERE id=? AND grp=?', String(id), g.id) || fail(404, 'no such device');
    if (p[0] === 'devices' && p[1]) {
      if (!owner) fail(403, 'owner only');
      const d = member(p[1]);
      if (req.method === 'POST') run("UPDATE devices SET status='active' WHERE id=?", d.id);
      else if (req.method === 'DELETE' && d.id !== me.id) removeDevice(d.id);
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
      if (req.method === 'PUT' && v.status === 'active') run('INSERT OR IGNORE INTO grants VALUES(?,?)', me.id, v.id);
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
      for (const k of key ? [key] : all('SELECT DISTINCT key FROM media WHERE device=?', me.id).map(r => r.key)) erase(me.id, k);
      if (!key) run('DELETE FROM grants WHERE source=?', me.id);
      return { ok: true };
    }
    if (!/^[a-f0-9]{16,64}$/.test(key) || !['thumb', 'orig'].includes(part)) fail(400, 'bad key');
    const f = file(source, key, part), find = () => one('SELECT * FROM media WHERE device=? AND key=? AND part=? AND deleted=0', source, key, part);

    if (req.method === 'PUT') {
      const b = json();
      if (!Number.isSafeInteger(b.size) || b.size < 1 || !/^[a-f0-9]{64}$/.test(b.sha) || String(b.meta || '').length > 8000) fail(400, 'bad metadata');
      const old = find();
      if (old && old.sha === b.sha && old.size === b.size) return { offset: size(f), done: !!old.done };
      const used = one('SELECT COALESCE(SUM(m.size),0) n FROM media m JOIN devices d ON d.id=m.device WHERE d.grp=?', g.id).n;
      if (used - (old?.size || 0) + b.size > quota) fail(507, 'storage quota exceeded');
      fs.rmSync(f, { force: true });
      run('INSERT OR REPLACE INTO media(device,key,part,size,sha,meta,at) VALUES(?,?,?,?,?,?,?)', me.id, key, part, b.size, b.sha, b.meta || null, Date.now());
      return { offset: 0, done: false };
    }
    const m = find() || fail(404, 'not found');
    if (req.method === 'PATCH') {
      const at = size(f);
      if (m.done) return { offset: at, done: true };
      if (Number(url.searchParams.get('offset')) !== at || at + raw.length > m.size) fail(409, 'offset mismatch');
      fs.appendFileSync(f, raw);
      if (at + raw.length < m.size) return { offset: at + raw.length, done: false };
      const h = crypto.createHash('sha256');
      for await (const c of fs.createReadStream(f)) h.update(c);
      if (h.digest('hex') !== m.sha) { fs.rmSync(f, { force: true }); fail(422, 'hash mismatch'); }
      run('UPDATE media SET done=1,seq=?,at=? WHERE device=? AND key=? AND part=? AND sha=? AND deleted=0', nextSeq(), Date.now(), me.id, key, part, m.sha);
      return { offset: m.size, done: true };
    }
    if (req.method !== 'GET' || !m.done) fail(404, 'not available');
    let start = 0, end = m.size - 1, status = 200;
    const r = /^bytes=(\d*)-(\d*)$/.exec(req.headers.range || '');
    if (r && (r[1] || r[2])) {
      if (r[1]) { start = +r[1]; if (r[2]) end = Math.min(+r[2], end); } else start = Math.max(0, m.size - +r[2]);
      if (start > end) fail(416, 'bad range');
      status = 206; res.setHeader('content-range', `bytes ${start}-${end}/${m.size}`);
    }
    res.writeHead(status, { 'content-type': 'application/octet-stream', 'content-length': end - start + 1, 'accept-ranges': 'bytes', 'cache-control': 'private, no-store' });
    fs.createReadStream(f, { start, end }).on('error', () => res.destroy()).pipe(res);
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
if (require.main === module) create({ dir: process.env.DATA_DIR || './data', secret: process.env.SETUP_SECRET, quota: Number(process.env.QUOTA_BYTES) || 5e9 }).listen(process.env.PORT || 8090);
