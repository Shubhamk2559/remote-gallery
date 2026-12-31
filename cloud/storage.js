// Finished media lives either on local disk (development) or in any S3-compatible bucket.
const fs = require('node:fs'), path = require('node:path'), crypto = require('node:crypto');
const { Readable } = require('node:stream');
const hex = b => crypto.createHash('sha256').update(b).digest('hex');
const mac = (k, s) => crypto.createHmac('sha256', k).update(s).digest();

/** AWS Signature V4. Returns the headers to send, including Authorization. */
function sign({ method, url, headers = {}, payload = 'UNSIGNED-PAYLOAD', region, keyId, secret, now = new Date() }) {
  const u = new URL(url), date = now.toISOString().replace(/[-:]|\.\d{3}/g, ''), day = date.slice(0, 8);
  const all = { ...headers, host: u.host, 'x-amz-content-sha256': payload, 'x-amz-date': date };
  const names = Object.keys(all).map(k => k.toLowerCase()).sort();
  const lower = Object.fromEntries(Object.entries(all).map(([k, v]) => [k.toLowerCase(), String(v).trim()]));
  const query = [...u.searchParams].map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v)}`).sort().join('&');
  const canonical = [method, u.pathname, query, ...names.map(n => `${n}:${lower[n]}`), '', names.join(';'), payload].join('\n');
  const scope = `${day}/${region}/s3/aws4_request`;
  const key = [day, region, 's3', 'aws4_request'].reduce(mac, 'AWS4' + secret);
  const signature = mac(key, ['AWS4-HMAC-SHA256', date, scope, hex(canonical)].join('\n')).toString('hex');
  delete all.host;
  return { ...all, authorization: `AWS4-HMAC-SHA256 Credential=${keyId}/${scope},SignedHeaders=${names.join(';')},Signature=${signature}` };
}

function localStore(dir) {
  return {
    put: async () => {},  // the staged file is already in its final place
    get: async (name, start, end) => fs.createReadStream(path.join(dir, name), { start, end }),
    del: async name => fs.rmSync(path.join(dir, name), { force: true }),
  };
}

function s3Store({ endpoint, bucket, region = 'auto', keyId, secret }) {
  if (!endpoint || !bucket || !keyId || !secret) throw new Error('S3_ENDPOINT, S3_BUCKET, S3_ACCESS_KEY_ID and S3_SECRET_ACCESS_KEY are all required');
  async function send(method, name, headers = {}, extra = {}) {
    const url = `${endpoint.replace(/\/$/, '')}/${bucket}/${encodeURIComponent(name)}`;
    const res = await fetch(url, { method, headers: sign({ method, url, headers, region, keyId, secret }), ...extra });
    if (!res.ok && !(method === 'DELETE' && res.status === 404)) { await res.body?.cancel(); throw new Error(`object storage ${method} failed: ${res.status}`); }
    return res;
  }
  return {
    async put(name, file) {
      await send('PUT', name, { 'content-length': fs.statSync(file).size }, { body: Readable.toWeb(fs.createReadStream(file)), duplex: 'half' });
      fs.rmSync(file, { force: true });
    },
    async get(name, start, end) {
      const res = await send('GET', name, { range: `bytes=${start}-${end}` });
      if (res.status !== 206) { await res.body?.cancel(); throw new Error('object storage ignored Range'); }
      return Readable.fromWeb(res.body);
    },
    async del(name) { await (await send('DELETE', name)).body?.cancel(); },
  };
}
module.exports = { sign, localStore, s3Store };
