// Touch → new frame round trip, measured at the PC (excludes browser decode/display).
// Small animations (a pulsing location dot) keep sending tiny frames, so "the answer" is the
// first frame after the drag that repaints a lot (> BIG bytes) once the screen has calmed down.
//   node latency.js [rounds]     (drags the current app a little — use it on a map)
'use strict';
const WebSocket = require('ws');

const rounds = +(process.argv[2] || 15);
const ws = new WebSocket('ws://localhost:8080/ws?probe');
const BIG = 1500;
let size = null, lastFrame = 0, waiting = null;

ws.on('message', (d, bin) => {
  if (!bin) { const m = JSON.parse(d); if (m.type === 'session' && m.pane === 0) size = m; return; }
  const b = Buffer.from(d);
  if (b[0] !== 1 || b[1] !== 0 || (b[2] & 1)) return;   // pane 0 (the map) video only
  if (b.length < BIG) return;
  lastFrame = performance.now();
  if (waiting) { const w = waiting; waiting = null; w(lastFrame); }
});

function touch(action, x, y) {
  const b = Buffer.alloc(33);              // [pane 0][scrcpy touch message]
  b[1] = 2; b[2] = action;
  b.writeBigInt64BE(-2n, 3);
  b.writeInt32BE(x, 11); b.writeInt32BE(y, 15);
  b.writeUInt16BE(size.width, 19); b.writeUInt16BE(size.height, 21);
  b.writeUInt16BE(action === 1 ? 0 : 0xffff, 23);
  ws.send(b);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function idle() {   // wait until no big frame for 400 ms
  for (;;) { await sleep(50); if (performance.now() - lastFrame > 400) return; }
}

ws.on('open', async () => {
  while (!size) await sleep(50);
  const cx = size.width / 2 | 0, cy = size.height / 2 | 0, res = [];
  for (let i = 0; i < rounds; i++) {
    await idle();
    const dx = i % 2 ? -40 : 40;
    touch(0, cx, cy);
    const t0 = performance.now();
    const got = new Promise((r) => { waiting = r; });
    touch(2, cx + dx / 2, cy); touch(2, cx + dx, cy);
    const t1 = await Promise.race([got, sleep(1500).then(() => null)]);
    touch(1, cx + dx, cy);
    if (t1) res.push(t1 - t0);
    process.stdout.write(t1 ? `${Math.round(t1 - t0)} ` : 'timeout ');
  }
  res.sort((a, b) => a - b);
  console.log(`\ntouch→frame ms: min ${res[0] | 0}  p50 ${res[res.length >> 1] | 0}  max ${res[res.length - 1] | 0}  (n=${res.length})`);
  process.exit(0);
});
