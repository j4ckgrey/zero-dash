// Frame timing probe: connects like a browser and reports arrival jitter for N seconds.
//   node measure.js [seconds] [pane index]
'use strict';
const WebSocket = require('ws');

const secs = +(process.argv[2] || 8);
const pane = +(process.argv[3] || 0);
const ws = new WebSocket('ws://localhost:8080/ws?probe');
const lag = [], gaps = [], sizes = [];
let first = null, last = 0, keys = 0;

ws.on('message', (d, bin) => {
  if (!bin) return;
  const b = Buffer.from(d);
  if (b[0] !== 1 || b[1] !== pane || (b[2] & 1)) return;   // video media packets of one pane
  const pts = Number(b.readBigUInt64BE(3)) / 1000;  // µs → ms
  const now = performance.now();
  if (first === null) first = now - pts;
  lag.push(now - pts - first);
  if (last) gaps.push(now - last);
  last = now;
  sizes.push(b.length);
  if (b[2] & 2) keys++;
});

setTimeout(() => {
  const s = (a) => {
    a = [...a].sort((x, y) => x - y);
    return { min: a[0] | 0, p50: a[a.length >> 1] | 0, p95: a[a.length * 0.95 | 0] | 0, max: a[a.length - 1] | 0 };
  };
  const m = Math.min(...lag);
  console.log('frames', sizes.length, 'key frames', keys);
  console.log('arrival gaps ms', s(gaps));
  console.log('delay vs best frame ms', s(lag.map((x) => x - m)));
  console.log('frame bytes', s(sizes));
  process.exit(0);
}, secs * 1000);
