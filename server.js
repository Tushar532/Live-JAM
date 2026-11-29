// LiveJam server — no dependencies. Run:  node server.js
// The host sends audio to this server, and the server forwards it to every listener.
const http = require('http'), fs = require('fs'), path = require('path'), os = require('os'), zlib = require('zlib');
const PORT = process.env.PORT || 3000;
const rooms = new Map();                       // code -> Map(clientId -> { res, role })
const valid = /^[a-z0-9]{4}$/;

const lan = () => {
  const out = [], skip = /vethernet|virtualbox|vmware|vbox|wsl|docker|loopback|bluetooth|tailscale|zerotier/i, wifi = /wi-?fi|wlan|wireless/i;
  for (const [name, list] of Object.entries(os.networkInterfaces())) {
    if (skip.test(name)) continue;
    for (const i of list || []) if (i.family === 'IPv4' && !i.internal) out.push({ name, url: `http://${i.address}:${PORT}` });
  }
  return out.sort((a, b) => wifi.test(b.name) - wifi.test(a.name));
};

const ICON = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512"><rect width="512" height="512" rx="112" fill="#0d1322"/>' +
  '<g fill="none" stroke="#ffb547" stroke-width="28" stroke-linecap="round"><circle cx="256" cy="256" r="46" fill="#ffb547" stroke="none"/>' +
  '<path d="M170 170a122 122 0 0 0 0 172M342 170a122 122 0 0 1 0 172"/><path d="M116 116a198 198 0 0 0 0 280M396 116a198 198 0 0 1 0 280" opacity=".55"/></g></svg>';
const MANIFEST = JSON.stringify({
  id: '/', name: 'LiveJam', short_name: 'LiveJam', start_url: '/', scope: '/', display: 'standalone', orientation: 'portrait',
  background_color: '#0d1322', theme_color: '#0d1322',
  icons: [
    { src: '/icon-192.png', sizes: '192x192', type: 'image/png', purpose: 'any maskable' },
    { src: '/icon-512.png', sizes: '512x512', type: 'image/png', purpose: 'any maskable' },
    { src: '/icon.svg', sizes: 'any', type: 'image/svg+xml', purpose: 'any' }
  ]
});
const SW = "self.addEventListener('install',()=>self.skipWaiting());self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));self.addEventListener('fetch',()=>{});";

// draws the app icon as a PNG, so no image files are needed
const crcTable = (() => { const t = []; for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c >>> 0; } return t; })();
const crc32 = b => { let c = 0xffffffff; for (const x of b) c = crcTable[(c ^ x) & 255] ^ (c >>> 8); return (c ^ 0xffffffff) >>> 0; };
const chunk = (type, data) => {
  const len = Buffer.alloc(4); len.writeUInt32BE(data.length);
  const body = Buffer.concat([Buffer.from(type), data]), crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(body));
  return Buffer.concat([len, body, crc]);
};
function png(size) {
  const bg = [13, 19, 34], am = [255, 181, 71], soft = bg.map((v, i) => v * 0.45 + am[i] * 0.55);
  const pick = (x, y) => {                                  // colour at one point, x and y from -0.5 to 0.5
    const d = Math.hypot(x, y), side = Math.abs(y) <= Math.abs(x) * 1.2;
    if (d < 0.085) return am;
    if (side && d > 0.19 && d < 0.235) return am;
    if (side && d > 0.295 && d < 0.34) return soft;
    return bg;
  };
  const row = size * 4 + 1, raw = Buffer.alloc(row * size);
  for (let y = 0; y < size; y++) for (let x = 0; x < size; x++) {
    let r = 0, g = 0, b = 0;
    for (let sy = 0; sy < 2; sy++) for (let sx = 0; sx < 2; sx++) {
      const c = pick((x + (sx + 0.5) / 2) / size - 0.5, (y + (sy + 0.5) / 2) / size - 0.5);
      r += c[0]; g += c[1]; b += c[2];
    }
    const o = y * row + 1 + x * 4;
    raw[o] = Math.round(r / 4); raw[o + 1] = Math.round(g / 4); raw[o + 2] = Math.round(b / 4); raw[o + 3] = 255;
  }
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(size, 0); ihdr.writeUInt32BE(size, 4); ihdr[8] = 8; ihdr[9] = 6;
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', ihdr), chunk('IDAT', zlib.deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]);
}
const icons = {};
const icon = n => icons[n] || (icons[n] = png(n));

// send an event to everyone in a room (optionally only one role)
function bcast(room, ev, data, onlyRole) {
  const m = rooms.get(room); if (!m) return;
  const s = 'event: ' + ev + '\ndata: ' + data + '\n\n';
  m.forEach(c => { if ((!onlyRole || c.role === onlyRole) && c.res.writableLength < 500000) c.res.write(s); });
}
function announce(room) {                       // tell the room how many listeners there are
  const m = rooms.get(room); let n = 0;
  if (m) m.forEach(c => { if (c.role === 'l') n++; });
  bcast(room, 'n', n);
}

http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x'), q = u.searchParams;
  const room = (q.get('room') || '').toLowerCase(), id = (q.get('id') || '').slice(0, 16);

  if (u.pathname === '/events' && valid.test(room) && id) {        // live stream for one device
    req.socket.setNoDelay(true);
    res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache, no-transform', Connection: 'keep-alive', 'X-Accel-Buffering': 'no' });
    res.write('retry: 1500\n\n');
    let m = rooms.get(room); if (!m) rooms.set(room, m = new Map());
    const me = { res, role: q.get('role') === 'l' ? 'l' : 'h' };
    m.set(id, me);
    announce(room);
    const hb = setInterval(() => res.write(': hb\n\n'), 20000);
    req.on('close', () => {
      clearInterval(hb);
      if (m.get(id) === me) m.delete(id);
      if (!m.size) rooms.delete(room); else announce(room);
    });
    return;
  }
  if (u.pathname === '/audio' && req.method === 'POST' && valid.test(room) && id) {  // host sends a slice of sound
    const parts = []; let size = 0;
    req.on('data', c => { size += c.length; if (size > 65536) { req.destroy(); return; } parts.push(c); });
    req.on('end', () => {
      const sr = parseInt(q.get('sr'), 10) || 48000;
      bcast(room, 'a', sr + '|' + (parseFloat(q.get('ts')) || Date.now()) + '|' + Buffer.concat(parts).toString('base64'), 'l');
      res.writeHead(204).end();
    });
    return;
  }
  if (u.pathname === '/ping') { res.writeHead(200, { 'Content-Type': 'text/plain', 'Cache-Control': 'no-store' }); res.end(String(Date.now())); return; }   // shared clock
  if (u.pathname === '/info') { res.writeHead(200, { 'Content-Type': 'application/json' }); res.end(JSON.stringify({ urls: lan() })); return; }
  if (u.pathname === '/icon-192.png' || u.pathname === '/icon-512.png') {
    res.writeHead(200, { 'Content-Type': 'image/png', 'Cache-Control': 'public, max-age=86400' });
    res.end(icon(u.pathname === '/icon-192.png' ? 192 : 512)); return;
  }
  if (u.pathname === '/sw.js') { res.writeHead(200, { 'Content-Type': 'text/javascript', 'Cache-Control': 'no-store' }); res.end(SW); return; }
  if (u.pathname === '/manifest.json') { res.writeHead(200, { 'Content-Type': 'application/manifest+json' }); res.end(MANIFEST); return; }
  if (u.pathname === '/icon.svg') { res.writeHead(200, { 'Content-Type': 'image/svg+xml' }); res.end(ICON); return; }
  if (u.pathname === '/') {
    fs.readFile(path.join(__dirname, 'index.html'), (e, d) => {
      if (e) { res.writeHead(500).end('index.html missing'); return; }
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' }); res.end(d);
    });
    return;
  }
  res.writeHead(404).end();
}).listen(PORT, '0.0.0.0', () => {
  console.log('\nLiveJam is running.\n  On this computer:  http://localhost:' + PORT);
  lan().forEach(a => console.log('  On other devices:  ' + a.url + '   (' + a.name + ')'));
  console.log('\nOpen the link, tap "Play music" on one device, then "Listen" on the others.\n');
});