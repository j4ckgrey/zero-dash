// Drags a pane (default 0, the map) back and forth for N seconds and reports where frames go missing:
//   - udp ok/lost        frames that left the phone but never arrived complete (needs --udp)
//   - phone timestamps   gaps in the phone's own frame timing = frames never produced
//   - arrival at the PC  what the network did to the rhythm
//   node dragstats.js [seconds] [fps the stream is capped at] [pane index] [x|y]
// (y = vertical drag, i.e. scrolling a list — use it on the music pane: dragstats.js 5 120 1 y)
'use strict';
const WebSocket = require('ws');

const secs = +(process.argv[2] || 5);
const fps = +(process.argv[3] || 60);
const PANE = +(process.argv[4] || 0);
const VERTICAL = process.argv[5] === 'y';
const step = 1000 / fps;
const ws = new WebSocket('ws://localhost:8080/ws?probe');
ws.on('error', (e) => { console.log(e.message); process.exit(1); });

let size = null, on = false, last = null, lastArr = 0;
const ptsSteps = [], arrSteps = [], net = [];

ws.on('message', (m, bin) => {
  if (!bin) {
    const j = JSON.parse(m);
    if (j.type === 'session' && j.pane === PANE) size = j;
    if (j.type === 'net' && j.pane === PANE && on) net.push(j);
    return;
  }
  const b = Buffer.from(m);
  if (b[0] !== 1 || b[1] !== PANE || (b[2] & 1) || !on) return;
  const pts = Number(b.readBigUInt64BE(3)) / 1000, now = performance.now();
  if (last !== null) { ptsSteps.push(pts - last); arrSteps.push(now - lastArr); }
  last = pts; lastArr = now;
});

function touch(x, y, action) {
  const b = Buffer.alloc(33);              // [pane][scrcpy touch message]
  b[0] = PANE; b[1] = 2; b[2] = action;
  b.writeBigInt64BE(-2n, 3);
  b.writeInt32BE(x, 11); b.writeInt32BE(y, 15);
  b.writeUInt16BE(size.width, 19); b.writeUInt16BE(size.height, 21);
  b.writeUInt16BE(action === 1 ? 0 : 0xffff, 23);
  ws.send(b);
}

// steps in units of the stream's frame interval: 1 = on time, 2 = one frame missing, …
function histogram(v) {
  const c = {};
  for (const x of v) {
    const n = Math.round(x / step);
    const k = n <= 0 ? 'bunched' : n === 1 ? 'on time' : n <= 3 ? `${n - 1} missing` : '3+ missing';
    c[k] = (c[k] || 0) + 1;
  }
  return c;
}

ws.on('open', async () => {
  while (!size) await new Promise((r) => setTimeout(r, 50));
  const cx = size.width / 2 | 0, cy = size.height / 2 | 0;
  let i = 0;
  touch(cx, cy, 0);
  on = true;
  const t0 = performance.now();
  const iv = setInterval(() => {
    i++;
    const d = Math.round((VERTICAL ? size.height : size.width) * 0.2 * Math.sin(i / 30));
    const x = VERTICAL ? cx : cx + d, y = VERTICAL ? cy + d : cy;
    touch(x, y, 2);
    if (performance.now() - t0 < secs * 1000) return;
    clearInterval(iv);
    touch(x, y, 1);
    on = false;
    const ok = net.reduce((s, n) => s + n.ok, 0), lost = net.reduce((s, n) => s + n.lost, 0);
    console.log(`pane ${size.width}x${size.height}: ${ptsSteps.length + 1} frames in ${secs} s = ` +
      `${Math.round((ptsSteps.length + 1) / secs)} fps (stream cap ${fps})`);
    if (net.length) console.log(`udp: ok ${ok}, lost ${lost} (${(100 * lost / Math.max(1, ok + lost)).toFixed(1)} %)`);
    console.log('phone timestamps:', JSON.stringify(histogram(ptsSteps)));
    console.log('arrival at PC:   ', JSON.stringify(histogram(arrSteps)));
    process.exit(0);
  }, 8);
});
