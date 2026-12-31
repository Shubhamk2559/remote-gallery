const { WebSocketServer } = require('ws');
const rooms = new Map(), hits = new Map();
const server = require('http').createServer((q, s) => { s.writeHead(q.url === '/health' ? 200 : 404); s.end(q.url === '/health' ? 'ok' : ''); });
setInterval(() => hits.clear(), 60000);
const wss = new WebSocketServer({ server, maxPayload: 4 * 1024 * 1024 });
wss.on('connection', (ws, req) => {
  const ip = String(req.headers['x-forwarded-for'] || req.socket.remoteAddress).split(',').pop().trim();
  hits.set(ip, (hits.get(ip) || 0) + 1);
  ws.on('error', () => {});
  if (hits.get(ip) > 30 || wss.clients.size > 200) return ws.close(1013);
  ws.alive = true; ws.on('pong', () => { ws.alive = true; });
  const age = setTimeout(() => ws.close(1000), 2 * 3600 * 1000); ws.on('close', () => clearTimeout(age));
  const q = new URL(req.url, 'http://x').searchParams, id = q.get('room'), role = q.get('role');
  if (!id || id.length < 20 || !['host', 'guest'].includes(role)) return ws.close(1008);
  const r = rooms.get(id) || {};
  if (r[role] || (role === 'guest' && !r.host)) return ws.close(1013);
  r[role] = ws; rooms.set(id, r);
  const peer = () => r[role === 'host' ? 'guest' : 'host'];
  ws.on('message', (d, binary) => { if (binary) peer()?.send(d); });
  ws.on('close', () => {
    delete r[role];
    if (role === 'guest') r.host?.send('left');
    else { r.guest?.close(1000); rooms.delete(id); }
  });
});
setInterval(() => wss.clients.forEach(w => { if (!w.alive) return w.terminate(); w.alive = false; w.ping(); }), 30000);
server.listen(process.env.PORT || 8080);
