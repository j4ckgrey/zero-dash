// car_link relay — runs on the phone as uid shell (app_process), next to the scrcpy server.
//
// Accepts plain TCP from the client and pipes each connection to the server's abstract
// socket, so video/audio/control skip adb entirely. Accept order = scrcpy's socket order
// (video, audio, control), so the client just connects in that order.
//
// With a UDP port given, video media packets go over UDP instead (no TCP head-of-line
// blocking on Wi-Fi: a lost packet costs one frame, healed by intra refresh, instead of
// stalling every frame behind it). The client opens the path by sending a datagram to that
// port first (works through NAT), and repeats it as a keepalive. The video TCP connection
// still carries everything that must arrive: dummy byte, device name, codec id, session
// packets and codec config packets.
//
// UDP datagram: [frame seq u32][pts+flags u64][frag index u16][frag count u16][payload ≤ 1200]
//
// Resend on request (zero_dash, 2026-10-25): the last 64 frames are kept. A client datagram
// 'N' + seq u32 + frag u16… asks for those fragments again (0xFFFF = the whole frame): one
// round trip on the hotspot (~5 ms) instead of TCP's 200 ms retransmission timeout, which froze
// the head unit's picture on every lost Wi-Fi packet. Any other client datagram is a hello.
//
// Also sends a 1-byte UDP heartbeat to the client every 10 ms: a phone whose radio keeps
// transmitting does not drop into Wi-Fi power save, so touches from the client are not held
// at the access point until the next wake-up.
//
// ⚠ ZERO_NO_HEARTBEAT=1 turns the heartbeat off (the Zero glasses' phone windows, 2026-10-25): 100 packets a second per
// relay, forever, kept the glasses' Wi-Fi radio awake (~35 % of a core in the Wi-Fi HAL and driver). The phone is kept
// awake there by the server itself.
//
//   CLASSPATH=/data/local/tmp/car_link-relay.dex app_process / Relay <port> <abstract-name> [udp-port [sockets-per-session]]
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;

public final class Relay {
    private static final int FRAG = 1200;

    private static Thread heartbeat;
    private static DatagramSocket udp;
    private static volatile SocketAddress udpClient;

    // the last frames sent over UDP, for resends: [slot] = seq, head (8 bytes), payload
    private static final int KEEP = 64;
    private static final int[] keptSeq = new int[KEEP], keptSize = new int[KEEP];
    private static final byte[][] keptHead = new byte[KEEP][8], keptData = new byte[KEEP][];

    public static void main(String... args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String name = args[1];
        if (args.length > 2) startUdp(Integer.parseInt(args[2]));
        int accepted = 0;
        int perSession = args.length > 3 ? Integer.parseInt(args[3]) : 0;   // 0: only the very first socket is video
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(port));
            System.out.println("[relay] listening on " + port + " → @" + name + (udp != null ? ", video over udp " + args[2] : ""));
            for (;;) {
                Socket tcp = server.accept();
                tcp.setTcpNoDelay(true);
                LocalSocket local = new LocalSocket();
                try {
                    local.connect(new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
                } catch (Exception e) {      // server not up yet: client retries
                    tcp.close();
                    continue;
                }
                System.out.println("[relay] connection from " + tcp.getRemoteSocketAddress());
                if (heartbeat == null && !"1".equals(System.getenv("ZERO_NO_HEARTBEAT"))) startHeartbeat(tcp.getInetAddress());
                pipe(tcp.getInputStream(), local.getOutputStream(), tcp, local);
                // the server's sockets come in sessions of perSession (Dash: video, control); the
                // first of each is video, and goes UDP
                boolean video = perSession > 0 ? accepted % perSession == 0 : accepted == 0;
                accepted++;
                if (video && udp != null) {
                    splitVideo(local.getInputStream(), tcp.getOutputStream(), tcp, local);
                } else {
                    pipe(local.getInputStream(), tcp.getOutputStream(), tcp, local);
                }
            }
        }
    }

    // The client's datagrams (hello/keepalive) tell us where to send video, NAT-mapped address included.
    private static void startUdp(int port) throws Exception {
        udp = new DatagramSocket(port);
        udp.setSendBufferSize(4 * 1024 * 1024);
        Thread t = new Thread(() -> {
            byte[] buf = new byte[2048];
            byte[] dgram = new byte[16 + FRAG];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            for (;;) {
                try {
                    p.setLength(buf.length);
                    udp.receive(p);
                    SocketAddress from = p.getSocketAddress();
                    if (!from.equals(udpClient)) {
                        udpClient = from;
                        System.out.println("[relay] udp video → " + from);
                    }
                    if (p.getLength() >= 7 && buf[0] == 'N') resend(buf, p.getLength(), dgram, from);
                } catch (Exception e) {
                    return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    // Video stream from the server: metadata and config over TCP, media packets over UDP.
    private static void splitVideo(InputStream rawIn, OutputStream out, Socket tcp, LocalSocket local) {
        Thread t = new Thread(() -> {
            try {
                DataInputStream in = new DataInputStream(rawIn);
                // dummy byte first, on its own: the client waits for it before opening the
                // other sockets, and the server sends the name only once all are open
                out.write(in.readUnsignedByte());
                out.flush();
                byte[] head = new byte[64 + 4];                  // device name, codec id
                in.readFully(head);
                out.write(head);
                out.flush();
                byte[] h = new byte[12];
                byte[] payload = new byte[1 << 20];
                byte[] dgram = new byte[16 + FRAG];
                int seq = 0;
                for (;;) {
                    in.readFully(h);
                    boolean session = (h[0] & 0x80) != 0;
                    if (session) {                               // new frame size: reliable
                        out.write(h);
                        out.flush();
                        continue;
                    }
                    int size = ((h[8] & 0xff) << 24) | ((h[9] & 0xff) << 16) | ((h[10] & 0xff) << 8) | (h[11] & 0xff);
                    if (size > payload.length) payload = new byte[size];
                    in.readFully(payload, 0, size);
                    boolean config = (h[0] & 0x40) != 0;
                    SocketAddress client = udpClient;
                    if (config || client == null) {             // config (SPS/PPS) or no udp path yet: TCP
                        out.write(h);
                        out.write(payload, 0, size);
                        out.flush();
                        continue;
                    }
                    int count = Math.max(1, (size + FRAG - 1) / FRAG);
                    seq++;
                    int slot = Math.floorMod(seq, KEEP);
                    synchronized (keptSeq) {                     // kept for resends
                        if (keptData[slot] == null || keptData[slot].length < size) keptData[slot] = new byte[Math.max(size, 64 * 1024)];
                        System.arraycopy(payload, 0, keptData[slot], 0, size);
                        System.arraycopy(h, 0, keptHead[slot], 0, 8);
                        keptSize[slot] = size;
                        keptSeq[slot] = seq;
                    }
                    for (int i = 0; i < count; i++) sendFrag(dgram, seq, h, 0, payload, size, i, count, client);
                }
            } catch (Exception ignored) {
            } finally {
                try { tcp.close(); } catch (Exception ignored) { }
                try { local.close(); } catch (Exception ignored) { }
            }
        });
        t.start();
    }

    // a client's resend request: the frames still kept, the fragments it names
    private static void resend(byte[] req, int len, byte[] dgram, SocketAddress to) throws java.io.IOException {
        int seq = ((req[1] & 0xff) << 24) | ((req[2] & 0xff) << 16) | ((req[3] & 0xff) << 8) | (req[4] & 0xff);
        int slot = Math.floorMod(seq, KEEP);
        synchronized (keptSeq) {
            if (keptSeq[slot] != seq || keptData[slot] == null) return;
            int size = keptSize[slot], count = Math.max(1, (size + FRAG - 1) / FRAG);
            for (int k = 5; k + 1 < len; k += 2) {
                int idx = ((req[k] & 0xff) << 8) | (req[k + 1] & 0xff);
                for (int i = idx == 0xFFFF ? 0 : idx; i < (idx == 0xFFFF ? count : Math.min(idx + 1, count)); i++) {
                    sendFrag(dgram, seq, keptHead[slot], 0, keptData[slot], size, i, count, to);
                }
            }
        }
    }

    private static void sendFrag(byte[] dgram, int seq, byte[] head, int headOff, byte[] payload, int size, int i, int count,
            SocketAddress to) throws java.io.IOException {
        int off = i * FRAG, len = Math.min(FRAG, size - off);
        put32(dgram, 0, seq);
        System.arraycopy(head, headOff, dgram, 4, 8);                // pts + flags, as the server sends them
        dgram[12] = (byte) (i >> 8); dgram[13] = (byte) i;
        dgram[14] = (byte) (count >> 8); dgram[15] = (byte) count;
        System.arraycopy(payload, off, dgram, 16, Math.max(0, len));
        udp.send(new DatagramPacket(dgram, 16 + Math.max(0, len), to));
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) (v >> 24); b[off + 1] = (byte) (v >> 16); b[off + 2] = (byte) (v >> 8); b[off + 3] = (byte) v;
    }

    private static void startHeartbeat(InetAddress client) {
        heartbeat = new Thread(() -> {
            try (DatagramSocket hb = new DatagramSocket()) {
                DatagramPacket p = new DatagramPacket(new byte[1], 1, client, 9);   // discard port
                for (;;) {
                    hb.send(p);
                    Thread.sleep(10);
                }
            } catch (Exception e) {
                System.out.println("[relay] heartbeat stopped: " + e);
            }
        });
        heartbeat.setDaemon(true);
        heartbeat.start();
    }

    private static void pipe(InputStream in, OutputStream out, Socket tcp, LocalSocket local) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[256 * 1024];
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (Exception ignored) {
            } finally {
                try { tcp.close(); } catch (Exception ignored) { }
                try { local.close(); } catch (Exception ignored) { }
            }
        });
        t.start();
    }
}
