// car_link: makes Windows adb.exe forwards reachable from WSL (NAT + Hyper-V firewall block
// WSL → Windows connections). Listens on 127.0.0.1:<port+1000> in WSL (not the same port: WSL's
// localhost forwarding would grab it on Windows before adb can); each connection is piped
// through a Windows PowerShell process (winpipe.ps1) to <port> on Windows' 127.0.0.1.
//   node wslfwd.js 27183 27184     then bridge.js --adb …adb.exe --fwdoffset 1000
'use strict';
const net = require('net');
const { spawn, execFileSync } = require('child_process');
const path = require('path');

const PS = '/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe';
const script = execFileSync('wslpath', ['-w', path.join(__dirname, 'winpipe.ps1')], { encoding: 'utf8' }).trim();
const ports = process.argv.slice(2).map(Number);

for (const port of ports) {
  net.createServer((sock) => {
    sock.setNoDelay(true);
    const p = spawn(PS, ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', script, '-Port', String(port)],
      { stdio: ['pipe', 'pipe', 'ignore'] });
    sock.pipe(p.stdin); p.stdout.pipe(sock);
    p.on('exit', () => sock.destroy());
    sock.on('close', () => p.kill());
    sock.on('error', () => {}); p.stdin.on('error', () => {});
  }).listen(port + 1000, '127.0.0.1', () => console.log(`[wslfwd] 127.0.0.1:${port + 1000} → Windows 127.0.0.1:${port}`));
}
