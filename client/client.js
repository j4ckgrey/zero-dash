// car_link browser client: split UI — one canvas per pane (each a virtual display on the
// phone), H.264 + Opus over WebSocket, decoded with WebCodecs (hardware).
// Touch and keys go back as scrcpy control messages, prefixed with the pane index.
// WebCodecs needs a secure context: http://localhost works; on the head unit use
// `adb reverse tcp:8080 tcp:8080` so the page is localhost there too.
'use strict';

const panesEl = document.getElementById('panes');
const overlay = document.getElementById('overlay');
const statsEl = document.getElementById('stats');

let ws = null;
let panes = [];                       // per pane: canvas, decoder, timing state
let focused = 0;                      // pane the side-bar buttons act on (last touched)
let audio = null, actx = null, playAt = 0;
let aStat = { rx: 0, dec: 0, peak: 0, err: '' };   // per-second audio accounting (cstats)
let smooth = true;
let lastStat = performance.now();

overlay.onclick = () => {
  overlay.textContent = 'Connecting…';
  actx = actx || new AudioContext({ sampleRate: 48000, latencyHint: 'interactive' });  // needs the tap
  connect();
};

// ONE socket per tab: a tap on the overlay and the reconnect timer both call connect(); an old socket left open kept
// feeding the same decoder (10-26: 3 sockets = every frame 3x → broken reference chain, colour garbage, "drop" 2/3)
let reconnectTimer = 0;
function connect() {
  if (!('VideoDecoder' in window)) { overlay.textContent = 'No WebCodecs here (needs Chrome 94+ on localhost/https)'; return; }
  clearTimeout(reconnectTimer);
  if (ws) { ws.onclose = null; ws.onmessage = null; try { ws.close(); } catch {} }
  const sock = new WebSocket(`ws://${location.host}/ws`);
  ws = sock;
  sock.binaryType = 'arraybuffer';
  sock.onmessage = (e) => {
    if (sock !== ws) return;
    if (typeof e.data === 'string') onJson(JSON.parse(e.data)); else onMedia(new Uint8Array(e.data));
  };
  // stay connected: a dropped socket (bridge restart, Wi-Fi blip) reconnects on its own
  sock.onclose = () => {
    if (sock !== ws) return;
    overlay.style.display = 'flex';
    overlay.textContent = 'Reconnecting…';
    document.body.classList.remove('live');
    reconnectTimer = setTimeout(connect, 1000);
  };
}

// A hidden tab loses its hardware decoders to the browser ("reclaimed"): coming back, make sure
// they exist again and ask the phone for a fresh picture right away.
document.addEventListener('visibilitychange', () => {
  if (document.hidden) return;
  if (actx && actx.state !== 'running') actx.resume();
  for (const p of panes) {
    if (!p.conf) continue;
    if (!p.decoder || p.decoder.state === 'closed') configureVideo(p);
    p.needKey = true;
    p.lastKeyRequest = 0;
    requestKey(p);
  }
  if (audioConf && (!audio || audio.state === 'closed')) configureAudio();
});

function onJson(m) {
  if (m.type === 'hello') {
    overlay.style.display = 'none';
    document.body.classList.toggle('dash', !!m.dash);
    document.title = `car_link — ${m.device}`;
    for (const p of panes) { if (p.decoder) p.decoder.close(); p.el.remove(); }
    panes = m.panes.map(createPane);
    layout();
    setFocus(0);
    sendFit();
  }
  if (m.type === 'net' && panes[m.pane]) panes[m.pane].net = m;   // UDP: frames ok / lost last second
  if (m.type === 'session') {
    const p = panes[m.pane];
    p.size = { width: m.width, height: m.height };
    // resizing a canvas clears it — only do it when the size really changes
    if (p.canvas.width !== m.width || p.canvas.height !== m.height) {
      p.canvas.width = m.width; p.canvas.height = m.height;
      layout();
    }
  }
}

// Ask the phone for panes of exactly the device pixels they cover here (sharp: no stretching).
// Panes share the width by their weight and take the full height.
// Density: one CSS pixel here = one dp on the phone, so the apps draw at this screen's own
// scale; a bigger window shows more of the app, not a bigger app.
const GAP = 6;
function sendFit() {
  const stage = document.getElementById('stage'), dpr = window.devicePixelRatio || 1;
  const total = panes.reduce((a, p) => a + p.weight, 0);
  const avail = stage.clientWidth - GAP * (panes.length - 1);
  const sizes = panes.map((p) => ({
    w: Math.round(avail * p.weight / total * dpr), h: Math.round(stage.clientHeight * dpr),
    dpi: Math.round(160 * dpr),
  }));
  if (ws && ws.readyState === 1) ws.send(JSON.stringify({ type: 'fit', sizes }));
}
let fitTimer = 0;
addEventListener('resize', () => { layout(); clearTimeout(fitTimer); fitTimer = setTimeout(sendFit, 1000); });

// All panes get the same height H, each its own width H·aspect; H is as large as the stage
// allows in BOTH directions, so a pane is never cropped (until the fit lands, the row may
// leave thin black margins instead).
function layout() {
  const stage = document.getElementById('stage');
  const aspects = panes.map((p) => (p.size.width && p.size.height ? p.size.width / p.size.height : p.weight / 720));
  const sum = aspects.reduce((a, b) => a + b, 0);
  if (!sum) return;
  const H = Math.min(stage.clientHeight, (stage.clientWidth - GAP * (panes.length - 1)) / sum);
  // the phone sends exactly the pixels we asked for (rounded down to the encoder's 8 px): show
  // them 1:1 whenever they fit. Even a 1 % stretch resamples every pixel and blurs all text.
  const dpr = window.devicePixelRatio || 1;
  const exact = panes.every((p) => p.size.width) &&
    Math.max(...panes.map((p) => p.size.height)) / dpr <= stage.clientHeight &&
    panes.reduce((a, p) => a + p.size.width / dpr, 0) + GAP * (panes.length - 1) <= stage.clientWidth;
  panes.forEach((p, i) => {
    const w = exact ? p.size.width / dpr : Math.floor(H * aspects[i]), h = exact ? p.size.height / dpr : Math.floor(H);
    p.el.style.width = `${w}px`; p.el.style.height = `${h}px`;
  });
}

function createPane(info) {
  const el = document.createElement('div');
  el.className = 'pane';
  const canvas = document.createElement('canvas');
  el.appendChild(canvas);
  panesEl.appendChild(el);
  const p = {
    index: info.index, id: info.id, app: info.app, weight: info.weight || 1, el, canvas, ctx: canvas.getContext('2d', { desynchronized: true }),
    size: { width: 0, height: 0 }, decoder: null, conf: null, needKey: true, lastKeyRequest: 0,
    pending: [], offEst: null, lateness: [], delay: 0, frames: 0, dropped: 0, late: 0,
    // per-second counters for finding skipped frames, stage by stage (sent to the bridge log)
    c: { rx: 0, dec: 0, skipQ: 0, skipKey: 0, steps: [] }, lastPts: null,
  };
  for (const [type, action] of [['pointerdown', 0], ['pointermove', 2], ['pointerup', 1], ['pointercancel', 1]]) {
    canvas.addEventListener(type, onPointer(p, action));
  }
  return p;
}

function setFocus(i) {
  focused = i;
  panes.forEach((p) => p.el.classList.toggle('focused', p.index === i));
}

// [kind u8][pane u8][flags u8][pts u64][payload]
function onMedia(b) {
  const kind = b[0], pane = b[1], config = b[2] & 1, key = b[2] & 2;
  const pts = Number(new DataView(b.buffer).getBigUint64(3));
  const data = b.subarray(11);
  if (kind === 1) { if (panes[pane]) onVideo(panes[pane], config, key, pts, data); }
  else onAudio(config, pts, data);
}

// ---- video --------------------------------------------------------------------------------

function onVideo(p, config, key, pts, data) {
  if (config) {
    p.conf = data.slice(); configureVideo(p);
    p.offEst = null; p.lateness = [];               // new encoder session = new pts timeline
    while (p.pending.length) p.pending.shift().close();
    return;
  }
  p.c.rx++;
  if (p.lastPts !== null && pts > p.lastPts) p.c.steps.push((pts - p.lastPts) / 1000);   // phone-side frame spacing
  p.lastPts = pts;
  if (!p.decoder || p.decoder.state !== 'configured') return;
  if (!p.decoder || p.decoder.state === 'closed') configureVideo(p);   // reclaimed while hidden
  if (p.needKey && !key) { p.c.skipKey++; requestKey(p); return; }
  if (key) { data = concat(p.conf, data); p.needKey = false; }    // Annex B: SPS/PPS before each IDR
  if (p.decoder.decodeQueueSize > 3) { p.c.skipQ++; p.needKey = true; requestKey(p); return; }   // falling behind: skip to a fresh key frame
  p.decoder.decode(new EncodedVideoChunk({ type: key ? 'key' : 'delta', timestamp: pts, data }));
}

// With intra refresh the phone never sends key frames by itself: ask for one (RESET_VIDEO).
function requestKey(p) {
  const now = performance.now();
  if (now - p.lastKeyRequest < 1000) return;
  p.lastKeyRequest = now;
  send(p, Uint8Array.of(17));
}

function configureVideo(p) {
  if (p.decoder) p.decoder.close();
  p.decoder = new VideoDecoder({
    output: (frame) => { p.c.dec++; document.body.classList.add('live'); onFrame(p, frame); },
    error: (e) => { console.error(p.id, e); p.needKey = true; configureVideo(p); },
  });
  // no `description` → the decoder expects Annex B, which is what MediaCodec emits
  p.decoder.configure({ codec: avcCodec(p.conf), optimizeForLatency: true, hardwareAcceleration: 'prefer-hardware' });
  p.needKey = true;
}

// "avc1.PPCCLL" from the SPS NAL (type 7)
function avcCodec(conf) {
  for (let i = 0; i + 4 < conf.length; i++) {
    if (conf[i] === 0 && conf[i + 1] === 0 && conf[i + 2] === 1 && (conf[i + 3] & 0x1f) === 7) {
      return 'avc1.' + [conf[i + 4], conf[i + 5], conf[i + 6]].map((x) => x.toString(16).padStart(2, '0')).join('');
    }
  }
  return 'avc1.42e01f';
}

// Presenter (≈ mode) — receiving, decoding and showing are decoupled: frames are decoded as
// they arrive, then shown on the display's refresh at their PHONE timing (pts) plus a steady
// playout delay, so Wi-Fi bunching doesn't reach the screen.
//   offEst  arrival-minus-pts of the fastest path (clock offset + best network delay). It only
//           moves gradually, so one lucky or unlucky frame never shifts the whole timeline.
//   delay   how far behind that we show frames: p80 of recent lateness, capped at MAX_DELAY
//           (latency beats smoothness: a few late frames are fine, a laggy map is not). Grows
//           at once when the link gets worse, shrinks ~3 ms/s when it gets better or goes idle.
// "Fast" (⚡) mode draws every frame the moment it is decoded.
let vsync = 16.7, lastRaf = 0;      // display refresh interval, measured from rAF
const MAX_DELAY = 40;

function onFrame(p, frame) {
  if (!smooth) { draw(p, frame); return; }
  const now = performance.now();
  const off = now - frame.timestamp / 1000;
  if (p.offEst === null) p.offEst = off;
  else if (off < p.offEst) p.offEst += (off - p.offEst) * 0.1;   // found a faster path: ease toward it
  else p.offEst += 0.002;                                       // slow creep follows clock drift
  const late = off - p.offEst;
  p.lateness.push({ t: now, late });
  while (p.lateness.length && now - p.lateness[0].t > 2000) p.lateness.shift();
  const sorted = p.lateness.map((x) => x.late).sort((a, b) => a - b);
  const target = Math.min(MAX_DELAY, sorted[Math.floor(sorted.length * 0.8)] + 2);
  if (target > p.delay) p.delay = target;
  p.target = target;
  p.pending.push(frame);
}

function renderLoop(ts) {
  if (lastRaf && ts - lastRaf < 50) vsync += (ts - lastRaf - vsync) * 0.05;
  lastRaf = ts;
  const now = performance.now();
  for (const p of panes) {
    // shrink toward the target on every refresh (also while the pane is idle)
    if (p.delay > (p.target || 0)) p.delay = Math.max(p.target || 0, p.delay - 0.003 * vsync);
    let show = null;
    while (p.pending.length) {
      const due = p.pending[0].timestamp / 1000 + p.offEst + p.delay;
      if (due > now + 500) { p.offEst = null; break; }   // timeline jumped (encoder reset): re-anchor
      if (due > now + vsync / 2) break;                   // not yet: it belongs to a later refresh
      if (show) { show.close(); p.dropped++; }            // two frames for one refresh: older one dropped
      if (now - due > vsync * 1.5) p.late++;              // shown later than its slot
      show = p.pending.shift();
    }
    if (p.offEst === null && p.pending.length) show = show || p.pending.shift();
    while (p.pending.length > 30) { p.pending.shift().close(); p.dropped++; }   // never build a backlog
    if (show) draw(p, show);
  }
  stats();
  requestAnimationFrame(renderLoop);
}
requestAnimationFrame(renderLoop);

function draw(p, frame) { p.ctx.drawImage(frame, 0, 0, p.canvas.width, p.canvas.height); frame.close(); p.frames++; }

// ---- audio --------------------------------------------------------------------------------

let audioConf = null;

function configureAudio() {
  if (audio && audio.state !== 'closed') audio.close();
  // an error (e.g. reclaimed in a hidden tab) gets a fresh decoder from the same OpusHead
  audio = new AudioDecoder({ output: playAudio, error: (e) => { aStat.err = String(e); console.error('audio', e); setTimeout(configureAudio, 500); } });
  audio.configure({ codec: 'opus', sampleRate: 48000, numberOfChannels: 2, description: audioConf });
}

function onAudio(config, pts, data) {
  if (config) {
    audioConf = data.slice();
    configureAudio();
    return;
  }
  if (audioConf && (!audio || audio.state === 'closed')) configureAudio();
  aStat.rx++;
  if (audio && audio.state === 'configured') audio.decode(new EncodedAudioChunk({ type: 'key', timestamp: pts, data }));
}

// Schedule decoded chunks back to back with ~60 ms of slack; if we fall behind or drift
// too far ahead (clock skew between phone and head unit), snap back.
function playAudio(ad) {
  const buf = actx.createBuffer(ad.numberOfChannels, ad.numberOfFrames, ad.sampleRate);
  for (let c = 0; c < ad.numberOfChannels; c++) {
    const plane = new Float32Array(ad.numberOfFrames);
    ad.copyTo(plane, { planeIndex: c, format: 'f32-planar' });
    buf.copyToChannel(plane, c);
    for (let i = 0; i < plane.length; i += 16) aStat.peak = Math.max(aStat.peak, Math.abs(plane[i]));
  }
  ad.close();
  aStat.dec++;
  const now = actx.currentTime;
  if (playAt < now + 0.02 || playAt > now + 0.3) playAt = now + 0.06;
  const src = actx.createBufferSource();
  src.buffer = buf; src.connect(actx.destination); src.start(playAt);
  playAt += buf.duration;
}

// ---- input --------------------------------------------------------------------------------

const ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2;

function touchMsg(p, action, pointerId, x, y, pressure) {
  const b = new ArrayBuffer(32), v = new DataView(b);
  v.setUint8(0, 2);                       // TYPE_INJECT_TOUCH_EVENT
  v.setUint8(1, action);
  v.setBigInt64(2, BigInt(pointerId));
  v.setInt32(10, x); v.setInt32(14, y);
  v.setUint16(18, p.size.width); v.setUint16(20, p.size.height);   // must match the video size
  v.setUint16(22, pressure ? 0xffff : 0);
  v.setInt32(24, 0); v.setInt32(28, 0);   // action button, buttons (touch: none)
  return b;
}

function keyMsg(action, keycode) {
  const b = new ArrayBuffer(14), v = new DataView(b);
  v.setUint8(0, 0);                       // TYPE_INJECT_KEYCODE
  v.setUint8(1, action);
  v.setInt32(2, keycode); v.setInt32(6, 0); v.setInt32(10, 0);   // repeat, meta
  return b;
}

// [pane u8][control message]
function send(p, msg) {
  if (!ws || ws.readyState !== 1) return;
  const m = new Uint8Array(msg instanceof ArrayBuffer ? msg : msg.buffer);
  const out = new Uint8Array(m.length + 1);
  out[0] = p.index; out.set(m, 1);
  ws.send(out);
}

function onPointer(p, action) {
  return (e) => {
    if (!p.size.width) return;
    e.preventDefault();
    if (action === ACTION_DOWN) { p.canvas.setPointerCapture(e.pointerId); setFocus(p.index); }
    if (action === ACTION_MOVE && !e.buttons && e.pointerType === 'mouse') return;
    const r = p.canvas.getBoundingClientRect();
    const x = Math.round((e.clientX - r.left) * p.size.width / r.width);
    const y = Math.round((e.clientY - r.top) * p.size.height / r.height);
    // a mouse acts as one finger (scrcpy's generic finger id = -2)
    const id = e.pointerType === 'mouse' ? -2 : e.pointerId;
    send(p, touchMsg(p, action, id, x, y, action !== ACTION_UP));
  };
}

// ---- launcher -----------------------------------------------------------------------------
// The phone's app list comes from the bridge (/apps.json): only apps that declare Android Auto
// support, each with its kind (server/apps/Apps.java). Tapping one starts it in the focused pane.
// No search: nothing to type while driving.
const drawer = document.getElementById('drawer'), grid = document.getElementById('appgrid');
const GROUPS = [['navigation', 'Navigation'], ['media', 'Music & audio'], ['messaging', 'Messages & calls'], ['other', 'More']];
let apps = null;

async function loadApps() {
  if (apps) return;
  grid.textContent = 'Loading apps…';
  for (;;) {
    const r = await fetch('/apps.json');
    if (r.ok) { apps = await r.json(); break; }
    await new Promise((res) => setTimeout(res, 1000));      // the phone is still reading them
  }
  renderApps();
}

function renderApps() {
  grid.textContent = '';
  for (const [kind, title] of GROUPS) {
    const list = apps.filter((a) => a.kind === kind);
    if (!list.length) continue;
    const group = document.createElement('div');
    group.className = 'group';
    const h = document.createElement('h3'); h.textContent = title; group.appendChild(h);
    const row = document.createElement('div'); row.className = 'apps';
    for (const a of list) {
      const el = document.createElement('div');
      el.className = 'app';
      el.title = a.package;
      if (a.icon) { const img = document.createElement('img'); img.src = `data:image/png;base64,${a.icon}`; el.appendChild(img); }
      const label = document.createElement('span'); label.textContent = a.label; el.appendChild(label);
      el.onclick = () => openApp(a.package);
      row.appendChild(el);
    }
    group.appendChild(row);
    grid.appendChild(group);
  }
}

function openApp(pkg) {
  const p = panes[focused];
  if (p && ws) ws.send(JSON.stringify({ type: 'startApp', pane: p.index, name: pkg }));
  toggleDrawer(false);
}

function toggleDrawer(open = !drawer.classList.contains('open')) {
  drawer.classList.toggle('open', open);
  if (open) { loadApps(); if (apps) renderApps(); }
}

document.getElementById('launch').onclick = () => toggleDrawer();
addEventListener('keydown', (e) => { if (e.key === 'Escape') toggleDrawer(false); });
document.getElementById('panes').addEventListener('pointerdown', () => toggleDrawer(false));

// ---- misc ---------------------------------------------------------------------------------

function concat(a, b) { const o = new Uint8Array(a.length + b.length); o.set(a); o.set(b, a.length); return o; }

// Where did frames go? Per pane, last second:
//   srcMissing  frames the phone never produced (gaps in its timestamps, measured against the
//               shortest spacing seen; pauses over 200 ms are idle screen, not skips)
//   rx/dec      received / decoded here      skipQ/skipKey  thrown away before decoding
//   shown/drop/late  presenter: drawn / replaced by a newer frame in the same refresh / drawn late
function reportStats() {
  const report = panes.map((p) => {
    const st = p.c.steps.filter((x) => x > 2 && x < 200), base = st.length ? Math.min(...st) : 0;
    const srcMissing = base ? st.reduce((n, x) => n + Math.max(0, Math.round(x / base) - 1), 0) : 0;
    const r = { pane: p.id, rx: p.c.rx, srcMissing, interval: Math.round(base * 10) / 10, dec: p.c.dec,
      skipQ: p.c.skipQ, skipKey: p.c.skipKey, shown: p.frames, drop: p.dropped, late: p.late,
      delay: Math.round(p.delay), udpLost: p.net ? p.net.lost : null };
    p.c = { rx: 0, dec: 0, skipQ: 0, skipKey: 0, steps: [] };
    return r;
  });
  if (ws && ws.readyState === 1) ws.send(JSON.stringify({ type: 'cstats', vsync: Math.round(1000 / vsync), smooth, panes: report,
    audio: { ctx: actx ? actx.state : 'none', decoder: audio ? audio.state : 'none', ...aStat, peak: +aStat.peak.toFixed(3) } }));
  aStat = { rx: 0, dec: 0, peak: 0, err: aStat.err };
}

function stats() {
  const now = performance.now();
  if (now - lastStat < 1000) return;
  const dt = (now - lastStat) / 1000;
  reportStats();
  statsEl.textContent = panes.map((p) => {
    const s = `${p.id} ${p.size.width}x${p.size.height} ${Math.round(p.frames / dt)} fps` +
      (smooth ? ` +${Math.round(p.delay)} ms, ${p.dropped} drop, ${p.late} late` : '') +
      (p.net ? `, udp lost ${p.net.lost}` : '');
    p.frames = 0; p.dropped = 0; p.late = 0;
    return s;
  }).join(' · ') + ` · display ${Math.round(1000 / vsync)} Hz` + (smooth ? '' : ' · fast') +
    (actx ? ` · audio ${Math.round((playAt - actx.currentTime) * 1000)} ms` : '');
  lastStat = now;
}

// debug: ?auto connects without the tap (no sound: browsers need a tap for audio), &drawer
// opens the launcher — for headless screenshots
const q = new URLSearchParams(location.search);
if (q.has('auto')) { overlay.onclick(); if (q.has('drawer')) setTimeout(() => toggleDrawer(true), +q.get('drawer') || 1500); }
