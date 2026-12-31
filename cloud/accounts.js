// Email/password accounts with revocable sessions. Signing in never grants media access by itself.
const crypto = require('node:crypto'), { promisify } = require('node:util');
const scrypt = promisify(crypto.scrypt);
const sha = v => crypto.createHash('sha256').update(v).digest('hex');
const fail = (code, msg) => { throw Object.assign(new Error(msg), { code }); };

module.exports = db => {
  db.exec(`CREATE TABLE IF NOT EXISTS users(id TEXT PRIMARY KEY, email TEXT UNIQUE, salt BLOB, hash BLOB, grp TEXT);
    CREATE TABLE IF NOT EXISTS sessions(token TEXT PRIMARY KEY, user TEXT, expires INTEGER);
    CREATE TABLE IF NOT EXISTS vaults(user TEXT, version INTEGER, blob TEXT, at INTEGER, PRIMARY KEY(user,version));
    CREATE TABLE IF NOT EXISTS recovery(user TEXT PRIMARY KEY, proof TEXT)`);
  const one = (q, ...a) => db.prepare(q).get(...a), run = (q, ...a) => db.prepare(q).run(...a);
  const tries = new Map();
  const open = user => {
    const token = crypto.randomBytes(32).toString('base64url');
    run('INSERT INTO sessions VALUES(?,?,?)', sha(token), user, Date.now() + 30 * 864e5);
    return { token };
  };
  return {
    async auth(action, body, token) {
      if (action === 'logout') { run('DELETE FROM sessions WHERE token=?', sha(token)); return { ok: true }; }
      const email = String(body.email || '').trim().toLowerCase(), password = String(body.password || '');
      if (!/^\S+@\S+\.\S+$/.test(email) || email.length > 200) fail(400, 'invalid email');
      if (password.length < 10 || password.length > 200) fail(400, 'password must be 10-200 characters');
      // Reset attempts are counted apart, so failed logins cannot block recovery.
      const slot = action === 'reset' ? 'reset:' + email : email;
      const t = tries.get(slot);
      if (t && t.n >= 5 && t.until > Date.now()) fail(429, 'too many attempts, try later');
      const user = one('SELECT * FROM users WHERE email=?', email);
      if (action === 'register') {
        if (user) fail(409, 'account exists');
        const id = crypto.randomBytes(16).toString('hex'), salt = crypto.randomBytes(16);
        const hash = await scrypt(password, salt, 32);
        try { run('INSERT INTO users(id,email,salt,hash) VALUES(?,?,?,?)', id, email, salt, hash); } catch { fail(409, 'account exists'); }
        return open(id);
      }
      const miss = msg => { tries.set(slot, { n: (t && t.until > Date.now() ? t.n : 0) + 1, until: Date.now() + 900000 }); fail(401, msg); };
      if (action === 'reset') {
        const saved = user && one('SELECT proof FROM recovery WHERE user=?', user.id);
        if (!saved || saved.proof !== sha(String(body.proof || ''))) miss('wrong email or recovery code');
        const salt = crypto.randomBytes(16), hash = await scrypt(password, salt, 32);
        run('UPDATE users SET salt=?,hash=? WHERE id=?', salt, hash, user.id);
        run('DELETE FROM sessions WHERE user=?', user.id);
        tries.delete(slot); tries.delete(email);
        return open(user.id);
      }
      if (action !== 'login') fail(404, 'not found');
      // Hash even for unknown emails so timing does not reveal which accounts exist.
      const hash = await scrypt(password, user?.salt || 'none', 32);
      if (!user || !crypto.timingSafeEqual(hash, user.hash)) {
        miss('wrong email or password');
      }
      tries.delete(email);
      return open(user.id);
    },
    session: token => one('SELECT u.* FROM sessions s JOIN users u ON u.id=s.user WHERE s.token=? AND s.expires>?', sha(token), Date.now()) || fail(401, 'sign in again'),
    // Opaque, client-encrypted key vault. Versions are only ever added, never replaced or deleted.
    vault(token, body) {
      const id = this.session(token).id, last = one('SELECT version,blob FROM vaults WHERE user=? ORDER BY version DESC LIMIT 1', id);
      if (!body) return last || { version: 0 };
      if (typeof body.blob !== 'string' || !body.blob || body.blob.length > 8000) fail(400, 'bad vault');
      if (body.version !== (last?.version || 0) + 1) fail(409, 'vault changed, reload it');
      run('INSERT INTO vaults VALUES(?,?,?,?)', id, body.version, body.blob, Date.now());
      return { version: body.version };
    },
    // Set once. Only a hash of the proof is kept; the recovery code never reaches the server.
    setRecovery(token, body) {
      const id = this.session(token).id;
      if (!/^[A-Za-z0-9+/=]{43,64}$/.test(body.proof)) fail(400, 'bad proof');
      if (one('SELECT 1 FROM recovery WHERE user=?', id)) fail(409, 'recovery already set');
      run('INSERT INTO recovery VALUES(?,?)', id, sha(body.proof));
      return { ok: true };
    },
    setGroup: (user, grp) => run('UPDATE users SET grp=? WHERE id=?', grp, user),
  };
};
