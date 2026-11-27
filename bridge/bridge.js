// car_link dev bridge — runs on the PC, stands in for the phone-side network server.
//
//   phone (scrcpy servers, uid shell)  ──adb forward / relay──▶  this bridge  ──WebSocket──▶  browser (client/)
//
// Split UI: every PANE is its own scrcpy server with its own NEW virtual display at the
// pane's size, so each app (Maps, YouTube Music…) gets a real screen of the right shape and
// the phone screen stays free. The client lays the panes out. Audio is the phone's output
// (REMOTE_SUBMIX: phone speaker goes silent), captured once, by the first pane.
// Later the WebSocket part moves into the phone server itself and this file goes away.
//
// usage: node bridge.js [--serial S] [--panes "maps=com.google.android.apps.maps@850x720,music=…@430x720"]
//                       [--dpi 160] [--audio output|playback|off] [--bitrate max|30M] [--port 8080]
//                       [--hz 60]    refresh rate the phone renders the panes at (120 parked 2026-10-26: 60 until stable)
//                       [--fps 60]   frames sent to the client (the car app may ask for less: its panel, e.g. 40 Hz)
//                       [--awake auto] keep the phone awake, panel dark: auto = only without the virtual device, 1 / 0
//                       [--pin 0]    with --awake 1: hold the phone's panel at this rate (120 for 120 fps apps)
//                       [--touchlead 0]  ms Dash stamps touches in the past (tested 10-26: no effect)
//                       [--vdm auto] Dash's panes on the phone's virtual device (phone sleeps); a number = that
//                                    association, 0 = plain displays + keep awake
//                       [--direct <phone-ip>]   data over plain TCP to the phone relay, not through adb
//                       [--udp]                 with --direct: video frames over UDP (no TCP stalls on Wi-Fi)
//                       [--adb <path>]          adb binary, e.g. Windows' adb.exe from WSL (sees USB natively)
//                       [--adbport <port>]      its server port (keep it apart from another adb server on 5037)
//                       [--fwdoffset 1000]      connect to adb forwards at port+offset: Windows adb.exe forwards
//                                               listen on Windows' 127.0.0.1 only; from WSL run wslfwd.js
//                       [--maxpx 1600000]       pixel budget per pane: above it the app can't hold 60 fps
//                                               (POCO F9 Ultra, Maps: 48 fps at 1.4 MP, 60 at 1.0 → use 1000000;
//                                               Pixel 7 Pro: 60 fps at 1.41 MP)
//                       [--codecopts …]         MediaCodec options for every pane
//                       [--dash]                the PHONE composes the whole screen (server/dash/Dash.java):
//                                               panes + bar + drawer in ONE video at the client's size; the
//                                               client only decodes and sends touches. Audio: its own server.
//                                               Panes "x=ui.home@…" (our widgets, default in --dash) and
//                                               "x=ui.media@…" (our music panel) need the zero_dash phone app.
//                       [--media <pkg>]         the music app the panel starts with (it then follows what plays)
//                       [--headunit]            with --dash: the CAR connects to the phone itself (phone_app/../car_app):
//                                               the phone's relay listens on 27184 on every interface (the hotspot);
//                                               this bridge only starts Dash + relay over adb and stays out of the stream
//
// Pane sizes in --panes are only the starting point: the client reports how many device
// pixels each pane really covers ("fit"), and each virtual display is resized live to exactly
// that (scrcpy flex display; the app keeps running). Our server patch rescales the dpi on
// resize so the app keeps its layout but draws it sharper (no stretching).

'use strict';
const { execFileSync, spawn } = require('child_process');
const net = require('net');
const http = require('http');
const fs = require('fs');
const path = require('path');
const { WebSocketServer } = require('ws');
const dgram = require('dgram');

const VERSION = '5.0.1';
// scrcpy server + car_link patch (vd_refresh_rate) — see server/BUILD.md
const SERVER_JAR = path.join(__dirname, '..', 'server', 'car_link-server.jar');
// one copy per pane: the scrcpy server deletes its own jar right after it starts
const deviceJar = (pane) => `/data/local/tmp/car_link-server-${pane.id}.jar`;
const RELAY_DEX = path.join(__dirname, '..', 'server', 'car_link-relay.dex');
const DEVICE_RELAY = '/data/local/tmp/car_link-relay.dex';
const RELAY_PORT = 27184;
const CLIENT_DIR = path.join(__dirname, '..', 'client');
// app list with icons, read on the phone by server/apps/Apps.java on top of the scrcpy classes
const APPS_DEX = path.join(__dirname, '..', 'server', 'car_link-apps.dex');
const DEVICE_APPS_JAR = '/data/local/tmp/car_link-server-apps.jar';
const DEVICE_APPS_DEX = '/data/local/tmp/car_link-apps.dex';
let appsJson = null;

const argv = process.argv.slice(2);
// --dash: maps + our music panel, unless --panes says otherwise
if (argv.includes('--dash') && !argv.includes('--panes')) argv.push('--panes', 'maps=com.google.android.apps.maps@850x720,home=ui.home@430x720');
const opt = parseArgs(argv, {
  serial: '', fwdoffset: '0', dash: false, headunit: false, media: 'com.aspiro.tidal', udp: false, adb: 'adb', adbport: '', maxpx: '1600000', dpi: '160', audio: 'output', fps: '60', hz: '60', vdm: 'auto', awake: 'auto', touchlead: '0', pin: '0', bitrate: 'max', port: '8080', tcp: '27183', direct: '',
  panes: 'maps=com.google.android.apps.maps@850x720,music=com.google.android.apps.youtube.music@430x720',
  // rolling intra refresh instead of big periodic key frames; encoder in low-latency mode
  codecopts: 'i-frame-interval=10,intra-refresh-period=30,low-latency=1,priority=0',
});
const adbArgs = [...(opt.adbport ? ['-P', opt.adbport] : []), ...(opt.serial ? ['-s', opt.serial] : [])];
const adb = (...a) => execFileSync(opt.adb, [...adbArgs, ...a], { encoding: 'utf8' }).trim();
// a Windows adb.exe needs Windows paths for the files it pushes
const hostPath = (p) => opt.adb.endsWith('.exe') ? execFileSync('wslpath', ['-w', p], { encoding: 'utf8' }).trim() : p;

// "id=package@WxH,…"
const paneSpecs = opt.panes.split(',').map((spec, index) => {
  const m = /^(\w+)=([\w.]*)@(\d+x\d+)$/.exec(spec.trim());
  if (!m) throw new Error(`bad pane spec: ${spec}`);
  const [w, h] = m[3].split('x').map(Number);
  return {
    index, id: m[1], app: m[2], size: m[3], dpi: +opt.dpi, audio: index === 0 && opt.audio !== 'off',
    weight: w, baseHeight: h,           // share of the width, and the height the base dpi is meant for
    session: null, videoConfig: null, control: null,
  };
});
// --dash: one "pane" = the whole screen the phone composes (the specs become its app panes);
// audio comes from a scrcpy server of its own (no video, no control)
const panes = opt.dash
  ? [{ index: 0, id: 'dash', dash: true, app: '', audio: false, weight: 1, session: null, videoConfig: null, control: null }]
  : paneSpecs;
const audioPane = opt.dash && opt.audio !== 'off' ? { index: 1, id: 'audio', audioOnly: true, audio: true } : null;

// ---- clients (browsers) -------------------------------------------------------------------

const clients = new Set();
let audioConfig = null;    // OpusHead
let audioCodec = null;

function broadcast(buf) { for (const ws of clients) if (ws.readyState === 1) ws.send(buf); }
function sendJson(ws, o) { ws.send(JSON.stringify(o)); }

// media message to the browser: [kind u8][pane u8][flags u8][pts u64 BE][payload]
//   kind 1 = video, 2 = audio; flags bit0 = config, bit1 = key frame
function mediaMsg(kind, pane, config, key, pts, payload) {
  const h = Buffer.alloc(11);
  h[0] = kind; h[1] = pane; h[2] = (config ? 1 : 0) | (key ? 2 : 0);
  h.writeBigUInt64BE(pts, 3);
  return Buffer.concat([h, payload]);
}

// ---- phone side ---------------------------------------------------------------------------

// Over wireless adb, killing the local adb client does not kill the phone-side process:
// clear leftovers from earlier runs, and on exit.
function killPhoneSide() {
  // toybox `pkill -f` kills its own `sh -c` parent here, so list the PIDs with pgrep and kill
  // them one by one, skipping our shell ($$); then wait until they are really gone
  // ([a]: the pattern text itself is in this shell's command line and must not match it)
  const list = 'pgrep -f "[a]pp_process / Relay"; pgrep -f "[a]pp_process / com.genymobile"; pgrep -f "[a]pp_process / Dash"';
  try {
    adb('shell', `for p in $(${list}); do [ "$p" != "$$" ] && kill -9 $p 2>/dev/null; done; ` +
      `for i in 1 2 3 4 5 6 7 8 9 10; do [ -z "$(${list} | grep -v "^$$\$")" ] && break; sleep 0.2; done; true`);
  } catch (e) { console.log('[adb] cleanup failed:', e.status); }
}
process.on('exit', killPhoneSide);
const fatal = (what) => { console.log(what); process.exit(1); };
for (const sig of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.on(sig, () => process.exit(0));

function startServer(pane) {
  const scid = (Math.random() * 0x7fffffff | 0).toString(16).padStart(8, '0');
  pane.scid = scid;                      // --headunit: the relay pipes the car's sockets to scrcpy_<scid>
  pane.port = opt.direct ? RELAY_PORT + pane.index : +opt.tcp + pane.index;
  if (opt.direct) {
    const relay = spawn(opt.adb, [...adbArgs, 'shell', `CLASSPATH=${DEVICE_RELAY}`, 'app_process', '/',
      'Relay', String(pane.port), `scrcpy_${scid}`, ...(opt.udp ? [String(pane.port + 100)] : [])],
      { stdio: ['ignore', 'inherit', 'inherit'] });
    relay.on('exit', (code) => fatal(`[${pane.id}] relay exited (${code})`));
  } else {
    try { adb('forward', '--remove', `tcp:${pane.port}`); } catch {}
    adb('forward', `tcp:${pane.port}`, `localabstract:scrcpy_${scid}`);
  }

  if (pane.dash) {
    // Dash lives in the apps dex, on top of the scrcpy classes (the jar loadApps pushes)
    adb('push', hostPath(SERVER_JAR), DEVICE_APPS_JAR);
    adb('push', hostPath(APPS_DEX), DEVICE_APPS_DEX);
    adb('push', hostPath(path.join(__dirname, '..', 'server', 'fonts', 'Manrope-Variable.ttf')), '/data/local/tmp/zero_dash-Manrope.ttf');
    // the zero_dash app reads the music apps for the media panel; a fresh token per run, so no
    // other app on the phone can talk to its localhost port
    const token = require('crypto').randomBytes(12).toString('hex');
    try {
      // dev shortcut: the real app asks the user for these (widgets: calendar, weather)
      for (const perm of ['READ_CALENDAR', 'ACCESS_COARSE_LOCATION', 'ACCESS_BACKGROUND_LOCATION', 'READ_CONTACTS', 'CALL_PHONE']) {
        try { adb('shell', `pm grant com.j4ckgrey.zerodash android.permission.${perm}`); } catch {}
      }
      adb('shell', `am start-foreground-service -n com.j4ckgrey.zerodash/.MediaService --es token ${token}`);
    } catch (e) { console.log('[dash] zero_dash app not installed? (phone_app/build.sh + adb install)'); }
    const dashArgs = [`scid=${scid}`, `panes=${paneSpecs.map((p) => `${p.app}:${p.weight}`).join(',')}`,
      `token=${token}`, `media=${opt.media}`,
      `hz=${opt.hz}`, `fps=${opt.fps}`, `bitrate=${opt.bitrate === 'max' ? 'max' : parseRate(opt.bitrate)}`, `dpi=${opt.dpi}`, `vdm=${opt.vdm}`, `awake=${opt.awake}`, `touchlead=${opt.touchlead}`, `pin=${opt.pin}`];
    console.log('[dash] starting:', dashArgs.join(' '));
    const proc = spawn(opt.adb, [...adbArgs, 'shell', `CLASSPATH=${DEVICE_APPS_JAR}:${DEVICE_APPS_DEX}`, 'app_process', '/',
      'Dash', ...dashArgs], { stdio: ['ignore', 'inherit', 'inherit'] });
    proc.on('exit', (code) => fatal(`[dash] exited (${code})`));
    return;
  }
  if (pane.audioOnly) {
    const args = [`scid=${scid}`, 'log_level=info', 'tunnel_forward=true', 'video=false', 'control=false',
      'audio=true', 'audio_codec=opus', `audio_source=${opt.audio}`];
    adb('push', hostPath(SERVER_JAR), deviceJar(pane));
    const proc = spawn(opt.adb, [...adbArgs, 'shell', `CLASSPATH=${deviceJar(pane)}`, 'app_process', '/',
      'com.genymobile.scrcpy.Server', VERSION, ...args], { stdio: ['ignore', 'inherit', 'inherit'] });
    proc.on('exit', (code) => fatal(`[audio] server exited (${code})`));
    return;
  }
  const args = [
    `scid=${scid}`, 'log_level=info', 'tunnel_forward=true',
    'video_codec=h264', `max_fps=${opt.fps}`, `video_bit_rate=${opt.bitrate === 'max' ? 50000000 : parseRate(opt.bitrate)}`,
    `new_display=${pane.size}/${pane.dpi}`, 'flex_display=true', `flex_dp_height=${pane.baseHeight}`, `vd_refresh_rate=${opt.hz}`, `video_codec_options=${opt.codecopts}`,
    // a bare app screen: no phone status bar / launcher / nav bar on the pane, and the
    // keyboard opens on the pane itself instead of on the phone
    'vd_system_decorations=false', 'display_ime_policy=local',
    pane.audio ? 'audio=true' : 'audio=false',
    ...(pane.audio ? ['audio_codec=opus', `audio_source=${opt.audio}`] : []),
    'control=true', 'clipboard_autosync=false',
    // --vdm <association>: the glasses' path (p0_phone.sh) — the pane on the virtual device, frames on the server's own
    // clock (pace_fps), the phone left to sleep (stay_awake would keep the panel on while plugged)
    ...(+opt.vdm > 0 ? [`vdm=${opt.vdm}`, `pace_fps=${opt.fps}`] : ['stay_awake=true']),
  ];
  console.log(`[${pane.id}] starting server:`, args.join(' '));
  adb('push', hostPath(SERVER_JAR), deviceJar(pane));
  const proc = spawn(opt.adb, [...adbArgs, 'shell', `CLASSPATH=${deviceJar(pane)}`, 'app_process', '/',
    'com.genymobile.scrcpy.Server', VERSION, ...args], { stdio: ['ignore', 'inherit', 'inherit'] });
  proc.on('exit', (code) => fatal(`[${pane.id}] server exited (${code})`));
}

// adb forward accepts immediately even when nothing listens yet on the phone; the server's
// dummy byte on the first socket tells us the connection is real.
async function connectFirst(pane) {
  for (let i = 0; i < 100; i++) {
    const s = await new Promise((res) => {
      const sock = net.connect(...target(pane));
      sock.setNoDelay(true);
      let done = false;
      const finish = (v) => { if (!done) { done = true; res(v); } };
      sock.once('data', (d) => { sock.pause(); if (d.length > 1) sock.unshift(d.subarray(1)); finish(sock); });
      sock.once('close', () => finish(null));
      sock.once('error', () => finish(null));
    });
    if (s) return s;
    await new Promise((r) => setTimeout(r, 100));
  }
  throw new Error(`[${pane.id}] server did not come up`);
}
const connect = (pane) => new Promise((res, rej) => {
  const s = net.connect(...target(pane), () => res(s)); s.once('error', rej);
  s.setNoDelay(true);   // tiny touch packets must leave immediately (no Nagle)
});

// adb forward on this PC, or the relay on the phone itself
function target(pane) { return opt.direct ? [pane.port, opt.direct] : [pane.port + +opt.fwdoffset, '127.0.0.1']; }

// Pull-style reader over a socket: await read(n) returns exactly n bytes.
function reader(sock) {
  let buf = Buffer.alloc(0), want = 0, waiter = null;
  const pump = () => {
    if (waiter && buf.length >= want) {
      const out = buf.subarray(0, want); buf = buf.subarray(want);
      const w = waiter; waiter = null; w.res(out);
    }
  };
  sock.on('data', (d) => { buf = buf.length ? Buffer.concat([buf, d]) : d; pump(); });
  sock.on('close', () => { if (waiter) waiter.rej(new Error('socket closed')); });
  sock.resume();
  return (n) => new Promise((res, rej) => { want = n; waiter = { res, rej }; pump(); });
}

async function runVideo(pane, read) {
  const codec = (await read(4)).readUInt32BE(0);
  if (codec !== 0x68323634) throw new Error('video codec is not h264: 0x' + codec.toString(16));
  for (;;) {
    const h = await read(12);
    if (h[0] & 0x80) {                          // session packet: new frame size
      pane.session = { width: h.readUInt32BE(4), height: h.readUInt32BE(8) };
      console.log(`[${pane.id}] video ${pane.session.width}x${pane.session.height}`);
      // the first session = the server's display and control loop are up: a timer raced it
      if (pane.app && !pane.appStarted) { pane.appStarted = true; startApp(pane, pane.app); }
      for (const ws of clients) sendJson(ws, { type: 'session', pane: pane.index, ...pane.session });
      continue;
    }
    const config = !!(h[0] & 0x40), key = !!(h[0] & 0x20);
    const pts = h.readBigUInt64BE(0) & 0x1fffffffffffffffn;
    const payload = await read(h.readUInt32BE(8));
    if (config) pane.videoConfig = payload;
    broadcast(mediaMsg(1, pane.index, config, key, pts, payload));
  }
}

async function runAudio(pane, read) {
  const codec = (await read(4)).readUInt32BE(0);
  if (codec === 0 || codec === 1) { console.log('[audio] disabled on the phone (' + codec + ')'); return; }
  if (codec !== 0x6f707573) throw new Error('audio codec is not opus');
  audioCodec = 'opus';
  for (;;) {
    const h = await read(12);
    const config = !!(h[0] & 0x40);
    const pts = h.readBigUInt64BE(0) & 0x1fffffffffffffffn;
    const payload = await read(h.readUInt32BE(8));
    if (config) audioConfig = payload;
    broadcast(mediaMsg(2, pane.index, config, false, pts, payload));
  }
}

// Video over UDP (see server/relay/Relay.java): frames arrive as numbered fragments.
// A frame is passed on once complete; a newer complete frame means older incomplete ones
// were lost — skip them (intra refresh heals the picture) instead of waiting.
function openUdp(pane) {
  const sock = dgram.createSocket({ type: 'udp4', recvBufferSize: 8 * 1024 * 1024 });
  const frames = new Map();     // seq → {count, got, parts, head}
  let lastSeq = 0;
  pane.net = { ok: 0, lost: 0 };
  sock.on('message', (m) => {
    if (m.length < 16) return;
    const seq = m.readUInt32BE(0), idx = m.readUInt16BE(12), count = m.readUInt16BE(14);
    if (seq <= lastSeq) return;                                   // too late: already skipped
    let f = frames.get(seq);
    if (!f) { f = { count, got: 0, parts: new Array(count), head: m.subarray(4, 12) }; frames.set(seq, f); }
    if (f.parts[idx]) return;
    f.parts[idx] = m.subarray(16); f.got++;
    if (f.got < f.count) return;
    for (const s of frames.keys()) if (s <= seq) frames.delete(s);   // older incomplete ones: lost
    pane.net.lost += seq - lastSeq - 1;                           // every frame skipped since the last one
    lastSeq = seq; pane.net.ok++;
    const key = !!(f.head[0] & 0x20);
    const pts = f.head.readBigUInt64BE(0) & 0x1fffffffffffffffn;
    broadcast(mediaMsg(1, pane.index, false, key, pts, Buffer.concat(f.parts)));
  });
  sock.bind(0, () => {
    const hello = () => sock.send(Buffer.from('car_link'), pane.port + 100, opt.direct);
    hello();
    setInterval(hello, 1000);                                     // keepalive (NAT mapping)
  });
  setInterval(() => {                                             // per-second loss stats for the debug panel
    for (const ws of clients) if (ws.readyState === 1) sendJson(ws, { type: 'net', pane: pane.index, ...pane.net });
    pane.net = { ok: 0, lost: 0 };
  }, 1000);
}

async function openPane(pane) {
  startServer(pane);
  const video = await connectFirst(pane);
  const vread = reader(video);
  // the server sends the device name only once all sockets are accepted
  const aread = pane.audio ? reader(await connect(pane)) : null;
  pane.control = await connect(pane);
  const name = (await vread(64)).toString('utf8').replace(/\0.*$/s, '');
  pane.control.on('data', () => {});         // device messages (clipboard…) — ignored for now
  if (opt.udp) openUdp(pane);
  runVideo(pane, vread).catch((e) => fatal(`[${pane.id}] video: ${e.message}`));
  if (aread) runAudio(pane, aread).catch((e) => console.error('[audio]', e.message));
  return name;
}

// audio-only scrcpy server (--dash): its one socket carries the device name, then Opus
async function openAudioOnly(pane) {
  startServer(pane);
  const aread = reader(await connectFirst(pane));
  await aread(64);
  runAudio(pane, aread).catch((e) => console.error('[audio]', e.message));
}

// --headunit: Dash + the relay on the phone; the head unit's app connects to the relay over the
// hotspot (video socket, then control socket) and sends its own size, dpi, fps and bitrate
async function headUnit() {
  const pane = panes[0];
  adb('push', hostPath(RELAY_DEX), DEVICE_RELAY);
  startServer(pane);                     // Dash on localabstract:scrcpy_<scid>
  const relay = spawn(opt.adb, [...adbArgs, 'shell', `CLASSPATH=${DEVICE_RELAY}`, 'app_process', '/', 'Relay', '27184', `scrcpy_${pane.scid}`, '27185', '2'],
    { stdio: ['ignore', 'inherit', 'inherit'] });
  relay.on('exit', (code) => fatal(`[relay] exited (${code})`));
  let ip = '';
  try { ip = adb('shell', 'ip -4 addr show | grep -E "ap_br|swlan|ap0|wlan" | grep -o "inet [0-9.]*" | head -1').replace('inet ', ''); } catch {}
  console.log(`[headunit] waiting for the car app on ${ip || '<phone ip>'}:27184 (Dash + relay running)`);
}

async function main() {
  killPhoneSide();
  if (opt.dash && opt.headunit) return headUnit();
  if (opt.direct) adb('push', hostPath(RELAY_DEX), DEVICE_RELAY);
  if (!opt.dash) loadApps();             // --dash: the phone draws its own drawer
  for (const pane of panes) deviceName = await openPane(pane);   // one at a time: each waits for its server
  if (audioPane) await openAudioOnly(audioPane);
  console.log(`[phone] connected: ${deviceName}, panes: ${panes.map((p) => p.id).join(' + ')}`);
  serveClients();
}
let deviceName = '';

// The client says how many device pixels each pane covers, and its density (dpi = its pixels
// per dp × 160): resize the virtual displays live to exactly that.
function fit(sizes) {
  panes.forEach((p, i) => {
    const want = sizes[i];
    if (!want || !p.session || want.w < 160 || want.h < 160) return;
    if (p.dash) {                        // the whole screen, exactly: Dash splits it itself
      const b = Buffer.alloc(7);
      b[0] = 30; b.writeUInt16BE(want.w, 1); b.writeUInt16BE(want.h, 3); b.writeUInt16BE(want.dpi || 160, 5);
      console.log(`[dash] fit ${want.w}x${want.h} @${want.dpi} dpi`);
      return p.control.write(b);
    }
    // over the pixel budget: same shape, fewer pixels (the client upscales a little); the dpi
    // shrinks with it, so the app keeps the same layout in dp
    const k = Math.min(1, Math.sqrt(+opt.maxpx / (want.w * want.h)));
    const w = Math.round(want.w * k) & ~7, h = Math.round(want.h * k) & ~7;   // encoder-friendly
    const dpi = want.dpi > 0 ? Math.round(want.dpi * h / want.h) : 0;
    if (Math.abs(w - p.session.width) < 8 && Math.abs(h - p.session.height) < 8 && dpi === (p.dpiSent || 0)) return;
    console.log(`[${p.id}] resize ${p.session.width}x${p.session.height} → ${w}x${h}` + (dpi ? ` @${dpi} dpi` : ''));
    p.dpiSent = dpi;
    let b;
    if (dpi) {
      b = Buffer.alloc(7);
      b[0] = 30; b.writeUInt16BE(w, 1); b.writeUInt16BE(h, 3); b.writeUInt16BE(dpi, 5);   // car_link TYPE_RESIZE_DISPLAY_DPI
    } else {
      b = Buffer.alloc(5);
      b[0] = 21; b.writeUInt16BE(w, 1); b.writeUInt16BE(h, 3);   // TYPE_RESIZE_DISPLAY
    }
    p.control.write(b);
  });
}

// once per bridge start, in the background (the phone needs a few seconds for 100+ icons)
function loadApps() {
  adb('push', hostPath(SERVER_JAR), DEVICE_APPS_JAR);
  adb('push', hostPath(APPS_DEX), DEVICE_APPS_DEX);
  const p = spawn(opt.adb, [...adbArgs, 'shell', `CLASSPATH=${DEVICE_APPS_JAR}:${DEVICE_APPS_DEX}`, 'app_process', '/', 'Apps']);
  const chunks = [];
  p.stdout.on('data', (d) => chunks.push(d));
  p.on('exit', () => {
    try {
      appsJson = JSON.stringify(JSON.parse(Buffer.concat(chunks).toString('utf8')));
      console.log(`[apps] ${JSON.parse(appsJson).length} car apps (only apps that declare Android Auto)`);
    } catch (e) { console.log('[apps] could not read the app list:', e.message); }
  });
}

function startApp(pane, name) {
  const b = Buffer.from(name, 'utf8');
  pane.control.write(Buffer.concat([Buffer.from([16, b.length]), b]));   // TYPE_START_APP
}

function hello(ws, probe) {
  sendJson(ws, {
    type: 'hello', device: deviceName, audio: audioCodec, dash: opt.dash,
    panes: panes.map((p) => ({ index: p.index, id: p.id, app: p.app, weight: p.weight })),
  });
  for (const p of panes) {
    if (p.session) sendJson(ws, { type: 'session', pane: p.index, ...p.session });
    if (p.videoConfig) ws.send(mediaMsg(1, p.index, true, false, 0n, p.videoConfig));
    // TYPE_RESET_VIDEO → fresh key frame for this client (restarts that encoder for everyone)
    if (!probe && p.session) p.control.write(Buffer.from([17]));
  }
  if (audioConfig) ws.send(mediaMsg(2, 0, true, false, 0n, audioConfig));
}

function serveClients() {
  const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css' };
  const server = http.createServer((req, res) => {
    if (req.url === '/apps.json') {
      if (!appsJson) { res.writeHead(503); return res.end(); }        // still loading
      res.writeHead(200, { 'content-type': 'application/json' });
      return res.end(appsJson);
    }
    const url = req.url.split('?')[0];           // ?auto etc. are for the client page only
    const p = path.join(CLIENT_DIR, url === '/' ? 'index.html' : path.normalize(url));
    if (!p.startsWith(CLIENT_DIR) || !fs.existsSync(p)) { res.writeHead(404); return res.end(); }
    res.writeHead(200, { 'content-type': types[path.extname(p)] || 'application/octet-stream' });
    fs.createReadStream(p).pipe(res);
  });
  const wss = new WebSocketServer({ server, path: '/ws' });
  wss.on('connection', (ws, req) => {
    const probe = req.url.includes('probe');   // measure.js: watch only, never disturb the stream
    clients.add(ws);
    console.log(`[client] connected (${clients.size})`);
    hello(ws, probe);
    ws.on('message', (data, isBinary) => {
      // binary: [pane u8][ready-made scrcpy control message]
      // (dropped until that pane's video runs: a RESET_VIDEO before that crashes the server)
      if (isBinary) { const pane = panes[data[0]]; if (pane && pane.session) pane.control.write(data.subarray(1)); return; }
      const m = JSON.parse(data);
      if (m.type === 'startApp' && panes[m.pane]) startApp(panes[m.pane], m.name);
      if (m.type === 'fit' && Array.isArray(m.sizes)) fit(m.sizes);
      // the browser's per-second frame accounting (client.js reportStats), for debugging skips
      if (m.type === 'cstats') fs.appendFileSync(path.join(__dirname, 'client-stats.log'), JSON.stringify({ t: Date.now(), ...m }) + '\n');
    });
    ws.on('close', () => { clients.delete(ws); console.log(`[client] gone (${clients.size})`); });
  });
  server.listen(+opt.port, () => console.log(`[http] open http://localhost:${opt.port}`));
}

// ---- helpers ------------------------------------------------------------------------------

function parseArgs(argv, defaults) {
  const o = { ...defaults };
  for (let i = 0; i < argv.length; i++) {
    if (!argv[i].startsWith('--')) continue;
    const k = argv[i].slice(2);
    o[k] = typeof defaults[k] === 'boolean' ? true : argv[++i];   // boolean options are bare flags
  }
  return o;
}
function parseRate(s) { const m = /^(\d+)([KM]?)$/i.exec(s); return +m[1] * ({ k: 1e3, m: 1e6 }[m[2].toLowerCase()] || 1); }

main().catch((e) => { console.error(e); process.exit(1); });
