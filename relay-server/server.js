'use strict';

/*
 * Screen Share relay
 *
 *   Phone  --(WebSocket /ws/publish?room=ABC123&pin=123456, binary JPEG frames)-->  server
 *   Browser --(WebSocket /ws/view?room=ABC123&pin=123456)--> server --> frames
 *
 *   GET /             -> join page (enter room code + PIN)
 *   GET /view/ABC123  -> viewer page (PIN can be passed as #pin=123456)
 *   GET /health       -> "ok"
 *
 * Close codes: 4001 bad params, 4003 wrong PIN, 4004 not live, 4009 room taken,
 *              4010 replaced by newer publisher, 4013 room full, 4029 too many PIN attempts.
 */

const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');

const PORT = Number(process.env.PORT) || 3000;
const MAX_FRAME_BYTES = 2 * 1024 * 1024;
const VIEWER_BUFFER_LIMIT = 1024 * 1024;   // skip frames for slow viewers instead of queueing
const ROOM_GRACE_MS = 60_000;              // keep room alive while the phone reconnects
const MAX_PIN_FAILURES = 5;
const PIN_BLOCK_MS = 60_000;
const MAX_VIEWERS_PER_ROOM = 20;
const ROOM_RE = /^[A-Z0-9]{3,12}$/;
const PIN_RE = /^\d{6}$/;
const DEFAULT_ROOM = 'MAIN'; // single-room / PIN-only mode (viewer opens /v, phone leaves room empty)
const resolveRoom = (raw) => (raw && raw.trim() ? raw.trim().toUpperCase() : DEFAULT_ROOM);
const validRoom = (code) => code === DEFAULT_ROOM || ROOM_RE.test(code);

const readPage = (f) => fs.readFileSync(path.join(__dirname, 'public', f));
const INDEX_HTML = readPage('index.html');
const VIEW_HTML = readPage('view.html');

/** code -> { code, pin, publisher, viewers:Set, lastFrame, expiry } */
const rooms = new Map();
/** ip -> { count, until } */
const failures = new Map();

function clientIp(req) {
  // Behind Render/Railway/Fly the platform proxy appends the real client IP as the LAST entry.
  const xf = req.headers['x-forwarded-for'];
  if (typeof xf === 'string' && xf.length) {
    const parts = xf.split(',').map((s) => s.trim()).filter(Boolean);
    if (parts.length) return parts[parts.length - 1];
  }
  return req.socket.remoteAddress || 'unknown';
}

function pinMatches(a, b) {
  const x = Buffer.from(String(a));
  const y = Buffer.from(String(b));
  return x.length === y.length && crypto.timingSafeEqual(x, y);
}

function isBlocked(ip) {
  const f = failures.get(ip);
  return !!f && f.count >= MAX_PIN_FAILURES && f.until > Date.now();
}

function recordFailure(ip) {
  const now = Date.now();
  let f = failures.get(ip);
  if (!f || f.until <= now) f = { count: 0, until: 0 };
  f.count += 1;
  f.until = now + PIN_BLOCK_MS;
  failures.set(ip, f);
}

function sendJson(ws, obj) {
  if (ws && ws.readyState === ws.OPEN) ws.send(JSON.stringify(obj));
}

function notifyViewerCount(room) {
  sendJson(room.publisher, { type: 'viewers', count: room.viewers.size });
}

function statusOf(room) {
  return {
    type: 'status',
    share: !!room.share,         // screen sharing on (last known state; stays on if internet drops)
    internet: !!room.publisher,  // phone currently reachable
    control: !!room.publisher && room.control,
    live: !!room.publisher,      // kept for older viewers
  };
}

function broadcastStatus(room) {
  const s = statusOf(room);
  for (const v of room.viewers) sendJson(v, s);
}

const INPUT_ACTIONS = new Set(['tap', 'longpress', 'swipe', 'back', 'home', 'recents', 'notifications']);
const MAX_INPUTS_PER_SEC = 20;
const unit = (v) => Math.min(1, Math.max(0, Number(v) || 0));
const ms = (v, lo, hi) => Math.min(hi, Math.max(lo, Math.round(Number(v) || lo)));

/** Only well-formed, clamped input commands are forwarded to the phone. */
function sanitizeInput(raw) {
  if (raw.length > 512) return null;
  let m;
  try { m = JSON.parse(raw); } catch (_) { return null; }
  if (!m || m.type !== 'input' || !INPUT_ACTIONS.has(m.action)) return null;
  const out = { type: 'input', action: m.action };
  if (m.action === 'tap') Object.assign(out, { x: unit(m.x), y: unit(m.y) });
  if (m.action === 'longpress') Object.assign(out, { x: unit(m.x), y: unit(m.y), duration: ms(m.duration, 500, 3000) });
  if (m.action === 'swipe') {
    Object.assign(out, { x1: unit(m.x1), y1: unit(m.y1), x2: unit(m.x2), y2: unit(m.y2), duration: ms(m.duration, 50, 3000) });
  }
  return out;
}

// null pin = open room (no password). Both null -> equal.
function pinEq(a, b) {
  if (a === null && b === null) return true;
  if (a === null || b === null) return false;
  return pinMatches(a, b);
}

function newRoom(code, pin) {
  return { code, pin, publisher: null, viewers: new Set(), lastFrame: null, expiry: null, control: false, share: false };
}

// Decide if a viewer is allowed to see frames, using the pin it supplied. Never closes the
// socket (Render's proxy swallows WS close codes); failures are reported with a data message.
function reauthViewer(room, ws) {
  const claimed = ws.claimedPin === '' ? null : ws.claimedPin;
  if (room.pin === null) { ws.authed = true; return; } // open room, or no publisher pin yet
  if (isBlocked(ws.ip)) { ws.authed = false; sendJson(ws, { type: 'autherror', reason: 'blocked' }); return; }
  if (pinEq(claimed, room.pin)) { ws.authed = true; failures.delete(ws.ip); }
  else { ws.authed = false; recordFailure(ws.ip); sendJson(ws, { type: 'autherror', reason: 'wrongpin' }); }
}

function deleteRoomIfEmpty(room) {
  if (!room.publisher && room.viewers.size === 0 && !room.expiry) {
    rooms.delete(room.code);
    console.log(`[${room.code}] room removed (empty)`);
  }
}

function onPublisher(ws, url) {
  const code = resolveRoom(url.searchParams.get('room'));
  const rawPin = url.searchParams.get('pin') || '';
  const pin = rawPin === '' ? null : rawPin; // empty => open room
  if (!validRoom(code) || (pin !== null && !PIN_RE.test(pin))) return ws.close(4001, 'bad params');

  let room = rooms.get(code);
  if (room && room.publisher) {
    // Another phone is live here: the newcomer must know the pin to take over.
    if (!pinEq(pin, room.pin)) return ws.close(4009, 'room taken');
    room.publisher.close(4010, 'replaced');
  }
  if (!room) {
    room = newRoom(code, pin);
    rooms.set(code, room);
  }
  clearTimeout(room.expiry);
  room.expiry = null;
  room.pin = pin;       // the phone defines the room's pin (may be null for an open room)
  room.publisher = ws;
  room.control = false; // phone re-announces it after connecting
  room.share = true;    // screen sharing is on while the phone is connected
  // Re-check viewers that were waiting before this phone (and its pin) arrived.
  for (const v of room.viewers) reauthViewer(room, v);
  console.log(`[${code}] publisher connected (${rooms.size} rooms, ${room.viewers.size} viewers)`);
  notifyViewerCount(room);
  broadcastStatus(room);

  ws.on('message', (data, isBinary) => {
    if (room.publisher !== ws) return;
    if (!isBinary) {
      try {
        const m = JSON.parse(data.toString());
        if (m && m.type === 'control') {
          room.control = !!m.enabled;
          console.log(`[${code}] touch control ${room.control ? 'ON' : 'OFF'}`);
          broadcastStatus(room);
        } else if (m && m.type === 'share') {
          // Explicit stop from the phone (survives proxies that swallow the close code).
          room.share = !!m.on;
          console.log(`[${code}] screen share ${room.share ? 'ON' : 'OFF'} (from phone)`);
          broadcastStatus(room);
        }
      } catch (_) {}
      return;
    }
    // First byte tags the payload: 1 = video JPEG, 2 = audio PCM. Only video is cached for late joiners.
    if (data.length && data[0] === 1) room.lastFrame = data;
    for (const v of room.viewers) {
      // Only authenticated viewers who pressed "Show screen" receive frames/audio.
      if (v.authed && v.watching && v.readyState === v.OPEN && v.bufferedAmount < VIEWER_BUFFER_LIMIT) {
        v.send(data, { binary: true });
      }
    }
  });

  ws.on('close', (code) => {
    if (room.publisher !== ws) return;
    room.publisher = null;      // internet/reachability is now off
    room.control = false;
    room.lastFrame = null;      // don't serve a stale frame as if it were live
    // A clean 1000 close = the user pressed Stop (share off). Any other close = internet lost,
    // so screen share stays "on" (last-known) until the phone reconnects or the grace expires.
    if (code === 1000) room.share = false;
    console.log(`[${code}] publisher gone (code ${code}, share=${room.share})`);
    broadcastStatus(room);
    room.expiry = setTimeout(() => {
      room.expiry = null;
      if (room.publisher) return;
      room.share = false;
      broadcastStatus(room);           // viewers stay connected and just show Offline
      deleteRoomIfEmpty(room);         // only drop the room once nobody is watching
    }, ROOM_GRACE_MS);
  });
}

function onViewer(ws, url, req) {
  ws.ip = clientIp(req);
  ws.claimedPin = url.searchParams.get('pin') || '';
  ws.watching = false; // becomes true when the viewer presses "Show screen"
  ws.authed = false;
  const code = resolveRoom(url.searchParams.get('room'));
  if (!validRoom(code)) { sendJson(ws, { type: 'autherror', reason: 'badlink' }); return; }

  // The viewer may arrive before the phone. Create a "waiting" room so the connection stays
  // open (Render swallows close frames, so we must never rely on closing a viewer) and it
  // flips to live via a status message once the phone connects.
  let room = rooms.get(code);
  if (!room) { room = newRoom(code, null); rooms.set(code, room); }
  if (room.viewers.size >= MAX_VIEWERS_PER_ROOM) { sendJson(ws, { type: 'autherror', reason: 'full' }); return; }

  room.viewers.add(ws);
  reauthViewer(room, ws);       // sets ws.authed; sends autherror if the pin is wrong/blocked
  notifyViewerCount(room);
  sendJson(ws, statusOf(room)); // lets the page show Screen share / Internet before any frame

  // Messages from the viewer: { type:'watch', on } to start/stop the stream, { type:'input', ... } for touch.
  let windowStart = 0;
  let inWindow = 0;
  ws.on('message', (data, isBinary) => {
    if (isBinary) return;
    let m;
    try { m = JSON.parse(data.toString()); } catch (_) { return; }
    if (!m) return;
    if (m.type === 'watch') {
      ws.watching = !!m.on;
      if (ws.watching && ws.authed && room.publisher && room.lastFrame) ws.send(room.lastFrame, { binary: true });
      return;
    }
    if (m.type === 'input') {
      if (!ws.authed || !room.control || !room.publisher) return;
      const now = Date.now();
      if (now - windowStart > 1000) { windowStart = now; inWindow = 0; }
      if (++inWindow > MAX_INPUTS_PER_SEC) return;
      const cmd = sanitizeInput(data.toString());
      if (cmd) sendJson(room.publisher, cmd);
    }
  });

  ws.on('close', () => {
    room.viewers.delete(ws);
    notifyViewerCount(room);
    deleteRoomIfEmpty(room);
  });
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');
  const send = (status, type, body) => {
    res.writeHead(status, { 'Content-Type': type, 'Cache-Control': 'no-cache', 'X-Frame-Options': 'DENY' });
    res.end(body);
  };
  if (url.pathname === '/') return send(200, 'text/html; charset=utf-8', INDEX_HTML);
  // Viewer pages:
  //   /123456            -> default room, PIN taken straight from the path (shortest link)
  //   /v or /view        -> default room, PIN from #pin= (or prompt)
  //   /view/CODE         -> named room
  if (url.pathname === '/v' || url.pathname === '/view' ||
      /^\/\d{6}\/?$/.test(url.pathname) ||
      /^\/view\/[A-Za-z0-9]{3,12}\/?$/.test(url.pathname)) {
    return send(200, 'text/html; charset=utf-8', VIEW_HTML);
  }
  if (url.pathname === '/health') return send(200, 'text/plain', 'ok');
  send(404, 'text/plain', 'Not found');
});

const wss = new WebSocketServer({ noServer: true, maxPayload: MAX_FRAME_BYTES });

server.on('upgrade', (req, socket, head) => {
  const url = new URL(req.url, 'http://localhost');
  const role = url.pathname === '/ws/publish' ? 'publish' : url.pathname === '/ws/view' ? 'view' : null;
  if (!role) return socket.destroy();
  wss.handleUpgrade(req, socket, head, (ws) => {
    ws.isAlive = true;
    ws.on('pong', () => { ws.isAlive = true; });
    ws.on('error', () => {});
    if (role === 'publish') onPublisher(ws, url);
    else onViewer(ws, url, req);
  });
});

// Heartbeat: ping often so a phone that loses internet is detected in a few seconds
// (otherwise viewers keep seeing "Online" until TCP times out ~40-50s later).
setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; } // missed the previous ping -> dead
    ws.isAlive = false;
    try { ws.ping(); } catch (_) { ws.terminate(); }
  }
  const now = Date.now();
  for (const [ip, f] of failures) if (f.until <= now) failures.delete(ip);
}, 4_000).unref();

console.log('Shark relay build: robust-viewer-v2');
server.listen(PORT, () => console.log(`Screen Share relay listening on :${PORT}`));
