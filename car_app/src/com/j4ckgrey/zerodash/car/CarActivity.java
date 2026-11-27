package com.j4ckgrey.zerodash.car;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * Zero Dash Car: the head unit's side of zero_dash.
 *
 * 1. finds the phone: the gateway of the Wi-Fi it is on (the phone's hotspot), port 27184
 *    (the phone's relay, bridge.js --dash --headunit)
 * 2. measures itself: this screen's size, density and refresh; the best hardware H.264 decoder
 *    and its limits. The stream is this screen's FULL size when the decoder takes it; else the
 *    screen in N horizontal bands, one decoder each, when the decoder takes the band size, N at
 *    once and the combined rate; only else a smaller stream (the screen's shape scaled into the
 *    decoder's largest size).
 * 3. connects (video socket, then control socket; the framing Dash speaks) and tells the phone:
 *    msg 31 fps + bitrate + bands, msg 30 size + dpi, msg 17 a key frame please
 * 4. decodes every band straight onto its own surface (stacked: one screen), sends touches + Back
 * Reconnects on its own. A line at the top right shows what was agreed, what arrives, and how
 * long the decoder holds a frame.
 */
public class CarActivity extends Activity {
    private static final int PORT = 27184, UDP_PORT = 27185;

    /** One horizontal band of the screen: its surface, its decoder, its stream. */
    private final class Band implements SurfaceHolder.Callback {
        final SurfaceView view = new SurfaceView(CarActivity.this);
        volatile Surface surface;
        MediaCodec codec;
        byte[] config;
        int w, h;
        volatile int frames;
        // decode latency: when each frame went in (by its pts), to compare when it comes out
        final long[] inPts = new long[64], inAt = new long[64];
        int inNext;
        Band() { view.getHolder().addCallback(this); }
        @Override public void surfaceCreated(SurfaceHolder hld) { }
        @Override public void surfaceChanged(SurfaceHolder hld, int f, int ww, int hh) { surface = hld.getSurface(); surfacesReady(); }
        @Override public void surfaceDestroyed(SurfaceHolder hld) { surface = null; stopSession(); }
    }

    private Band[] band = new Band[0];
    private LinearLayout stack;
    private TextView stats;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean running;
    private Thread session;

    // what this head unit takes (measure())
    private int screenW, screenH, streamW, streamH, streamDpi, fps, kbps, bands = 1;
    private float refresh;
    private String decoderName, how = "";
    // HEVC: tried first, as ONE full-size stream, on any hardware HEVC decoder: their declared limits
    // understate them (RK3326: "1280x720@30" declared, 1080p@130 measured). If it shows nothing,
    // or lags, the app restarts on H.264 (bands) and remembers that for this unit.
    private boolean hevc;
    private String mime = MediaFormat.MIMETYPE_VIDEO_AVC;
    private volatile long configAtNs, framesOut, framesIn;
    private volatile String decoderNote = "";            // the decoder's last event / error (stats line)
    private boolean forcedCodec;
    private int step;
    private int laggySeconds;

    private volatile DataOutputStream control;
    private volatile Socket videoSocket, controlSocket;
    private volatile java.net.DatagramSocket udpSocket;
    private volatile int nacks, recovered, skipped;      // UDP: resend requests, frames they saved, frames given up
    private volatile int bytes;
    private volatile String status = "Starting…";
    private volatile boolean lowLatencyOn;
    private volatile long decodeNsSum, decodeCount, decodeNsMax;
    private volatile int drops;
    private volatile long lastPacketNs, gapNsMax;        // the longest pause in arriving data (Wi-Fi stalls)
    private WifiManager.WifiLock wifiLock;
    private int moves;                                   // touch moves sent, a second's worth (stats line)

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        measure();
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        // the bands, stacked into one screen; touches on the whole of it
        stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        band = new Band[bands];
        for (int i = 0; i < bands; i++) {
            band[i] = new Band();
            stack.addView(band[i].view, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        }
        stack.setOnTouchListener((v, e) -> { touch(e); return true; });
        root.addView(stack, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        stats = new TextView(this);
        stats.setTextColor(0xFF7FD48A);
        stats.setTextSize(11);
        stats.setTypeface(android.graphics.Typeface.MONOSPACE);
        stats.setPadding(12, 6, 12, 6);
        stats.setBackgroundColor(0x88000000);
        root.addView(stats, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));
        // the numbers on screen only when asked (adb … am start … --ez stats true); logcat always has them
        if (getIntent() == null || !getIntent().getBooleanExtra("stats", false)) stats.setVisibility(View.GONE);
        setContentView(root);
        immersive();
        tickStats();
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onWindowFocusChanged(boolean focus) { if (focus) immersive(); }

    // ---- 1 + 2: who am I, what can I take ----------------------------------------------------

    @SuppressWarnings("deprecation")
    private void measure() {
        DisplayMetrics real = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(real);
        screenW = Math.max(real.widthPixels, real.heightPixels);         // the car screen is landscape
        screenH = Math.min(real.widthPixels, real.heightPixels);
        refresh = getWindowManager().getDefaultDisplay().getRefreshRate();
        int densityDpi = getResources().getDisplayMetrics().densityDpi;

        // the best H.264 decoder: hardware first (software ones are tiny and slow on these chips)
        MediaCodecInfo.CodecCapabilities caps = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder()) continue;
            boolean avc = false;
            for (String t : info.getSupportedTypes()) avc |= t.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_AVC);
            if (!avc) continue;
            if (caps == null || !isSoftware(info.getName()) && isSoftware(decoderName)) {
                caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
                decoderName = info.getName();
            }
        }
        MediaCodecInfo.VideoCapabilities vc = caps == null ? null : caps.getVideoCapabilities();
        int screenFps = Math.max(15, Math.round(refresh));

        String hevcName = null;
        MediaCodecInfo.VideoCapabilities hv = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || isSoftware(info.getName())) continue;
            for (String t : info.getSupportedTypes()) {
                if (!t.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_HEVC) || hevcName != null) continue;
                hevcName = info.getName();
                hv = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).getVideoCapabilities();
            }
        }
        // the step this unit got to: 0 HEVC whole screen, 1 HEVC in bands, 2 H.264 (see fallBack)
        step = getSharedPreferences("car", MODE_PRIVATE).getInt("codec_step", 0);
        String forced = getIntent() == null ? null : getIntent().getStringExtra("codec");   // adb: --es codec avc|hevc|hevcbands
        forcedCodec = forced != null;
        if (forced != null) step = forced.equals("hevc") ? 0 : forced.equals("hevcbands") ? 1 : 2;
        if (hevcName != null && step < 2) {
            hevc = true;
            mime = MediaFormat.MIMETYPE_VIDEO_HEVC;
            decoderName = hevcName;
            // bands: the fewest whose height stays within 1080 rows (the class these decoders are measured at)
            bands = step == 0 ? 1 : Math.max(2, (screenH + 1087) / 1088);
            streamW = screenW & ~7;
            streamH = ((screenH / bands) & ~7) * bands;
            fps = screenFps;
            streamDpi = densityDpi;
            how = bands == 1 ? "full size, HEVC" : "full size in " + bands + " bands, HEVC";
            kbps = Math.min(20_000, Math.max(2_000, (hv == null ? 8_000_000 : hv.getBitrateRange().getUpper()) / 1000));
            return;
        }
        int instances = caps == null ? 1 : caps.getMaxSupportedInstances();

        // the full screen in 1–3 horizontal bands: the fewest that the decoder takes (band size,
        // that many at once, all of them together at the screen's rate)
        bands = 0;
        for (int n = 1; n <= 3 && vc != null; n++) {
            int bh = (screenH / n) & ~7;
            if (n > instances || !vc.isSizeSupported(screenW, bh)) continue;
            double rate = vc.getSupportedFrameRatesFor(screenW, bh).getUpper();   // one decoder alone
            if (rate >= screenFps * n * 0.95) { bands = n; break; }              // the hardware is shared by all bands
        }
        if (bands > 0) {
            streamW = screenW;
            streamH = ((screenH / bands) & ~7) * bands;
            fps = screenFps;
            streamDpi = densityDpi;
            how = bands == 1 ? "full size" : "full size in " + bands + " bands";
        } else {
            // the decoder cannot show this screen at its size: the screen's shape, scaled into it
            bands = 1;
            int maxW = vc == null ? 1920 : vc.getSupportedWidths().getUpper(), maxH = vc == null ? 1080 : vc.getSupportedHeights().getUpper();
            float scale = Math.min(1f, Math.min((float) maxW / screenW, (float) maxH / screenH));
            for (int tries = 0; tries < 40; tries++) {
                streamW = Math.round(screenW * scale) & ~15;
                streamH = Math.round(screenH * scale) & ~7;
                if (vc == null || vc.isSizeSupported(streamW, streamH)) break;
                scale *= 0.97f;
            }
            double decFps = vc == null ? 60 : vc.getSupportedFrameRatesFor(streamW, streamH).getUpper();
            fps = (int) Math.max(15, Math.min(screenFps, Math.floor(decFps)));
            streamDpi = Math.round(densityDpi * (float) streamW / screenW);
            how = "scaled";
        }
        // the bitrate: what the decoder says it takes — in TOTAL, the bands share one decoder
        // (measured: 2 bands at 2 × 10 Mbit/s → the decoder fell 110–190 ms behind on a fast pan)
        int bitrate = vc == null ? 8_000_000 : vc.getBitrateRange().getUpper();
        // 1.4 × the declared figure (RK3326: 14 of "10" Mbit/s, to be confirmed by decode time on a fast pan)
        kbps = Math.min(20_000, Math.max(2_000, bitrate / 1000 * 14 / 10));

        // test switch (adb: am start … --es size WxH): a stream size beyond what the decoder declares
        String force = getIntent() == null ? null : getIntent().getStringExtra("size");
        if (force != null && force.matches("[0-9]+x[0-9]+")) {
            streamW = Integer.parseInt(force.split("x")[0]);
            streamH = Integer.parseInt(force.split("x")[1]);
            bands = 1;
            streamDpi = Math.round(densityDpi * (float) streamW / screenW);
            how = "forced";
        }
    }

    private static boolean isSoftware(String name) {
        if (name == null) return true;
        String n = name.toLowerCase();
        return n.startsWith("omx.google") || n.startsWith("c2.android") || n.contains("ffmpeg");
    }

    // ---- 3: the connection ----------------------------------------------------------------

    private void surfacesReady() {
        for (Band b : band) if (b.surface == null) return;
        if (session == null) restartSession();
    }

    private void restartSession() {
        stopSession();
        running = true;
        session = new Thread(this::sessionLoop, "zd-session");
        session.start();
    }

    private void stopSession() {
        running = false;
        closeSockets();
        if (session != null) session.interrupt();
        session = null;
        for (Band b : band) releaseCodec(b);
    }

    private void sessionLoop() {
        while (running) {
            String host = phoneAddress();
            try {
                status = "Connecting to " + host + ":" + PORT + " …";
                runSession(host);
            } catch (Exception e) {
                status = "No phone at " + host + ":" + PORT + " (" + e.getMessage() + ") — retrying";
            }
            closeSockets();
            for (Band b : band) releaseCodec(b);
            try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
        }
    }

    // the phone is the hotspot: our Wi-Fi's gateway
    @SuppressWarnings("deprecation")
    private String phoneAddress() {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        int g = wm == null || wm.getDhcpInfo() == null ? 0 : wm.getDhcpInfo().gateway;
        if (g == 0) return "192.168.43.1";
        return (g & 0xff) + "." + (g >> 8 & 0xff) + "." + (g >> 16 & 0xff) + "." + (g >> 24 & 0xff);
    }

    private void runSession(String host) throws IOException {
        configAtNs = 0;
        framesOut = framesIn = 0;
        laggySeconds = 0;
        Socket v = new Socket();
        v.setTcpNoDelay(true);
        v.setReceiveBufferSize(1 << 20);
        v.connect(new InetSocketAddress(host, PORT), 3000);
        videoSocket = v;
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(v.getInputStream(), 1 << 16));
        in.readUnsignedByte();                               // the dummy byte: the phone's server is there
        Socket c = new Socket();
        c.setTcpNoDelay(true);
        c.connect(new InetSocketAddress(host, PORT), 3000);
        controlSocket = c;
        control = new DataOutputStream(c.getOutputStream());
        byte[] name = new byte[64];
        in.readFully(name);
        in.readInt();                                        // codec id (h264)
        startUdp(host);
        // what we take: fps + bitrate + bands (31), size + dpi (30), then a picture to start from (17)
        synchronized (this) {
            control.writeByte(31); control.writeShort(fps); control.writeInt(kbps); control.writeByte(bands | (hevc ? 0x10 : 0));
            control.writeByte(30); control.writeShort(streamW); control.writeShort(streamH); control.writeShort(streamDpi);
            control.writeByte(17);
            control.flush();
        }
        status = "Connected to " + new String(name, 0, indexOf0(name), "UTF-8");
        for (;;) {
            long head = in.readLong();
            int size = in.readInt();
            if ((head >>> 63) == 1) {                       // session: a band's stream size (no payload)
                int flags = (int) (head >>> 32), i = flags >> 8 & 0xf;
                if (i < band.length) { band[i].w = (int) (head & 0xffffffffL); band[i].h = size; }
                continue;
            }
            int i = (int) (head >>> 58 & 7);                 // which band
            boolean isConfig = (head & (1L << 62)) != 0;
            long pts = head & 0x03ffffffffffffffL & ~(1L << 61);
            byte[] data = new byte[size];
            in.readFully(data);
            bytes += size;
            if (i >= band.length) continue;
            if (isConfig) {                                  // SPS/PPS: a (new) stream starts here
                synchronized (band[i]) {
                    band[i].config = data;
                    if (configAtNs == 0) configAtNs = System.nanoTime();
                    try {
                        startCodec(band[i]);
                    } catch (RuntimeException e) {
                        if (hevc) { fallBackToAvc("decoder refused: " + e.getMessage()); return; }
                        throw e;
                    }
                }
                continue;
            }
            frameIn(i, data, pts);                           // before the UDP path is open
        }
    }

    // a whole frame, in order: to its band's decoder; the gap between frames is the stall we see
    private void frameIn(int i, byte[] data, long pts) {
        long nowNs = System.nanoTime();
        if (lastPacketNs != 0) gapNsMax = Math.max(gapNsMax, nowNs - lastPacketNs);
        lastPacketNs = nowNs;
        synchronized (band[i]) { queue(band[i], withAud(data), pts, 0); }
    }

    // ---- video over UDP, with resends -----------------------------------------------------------
    // The phone's relay sends each frame as numbered fragments (server/relay/Relay.java). Frames go
    // to the decoder in order. A missing fragment (a later frame already here, or nothing new for
    // 8 ms) is asked for again ('N' + seq + fragment numbers) every 20 ms: one round trip on the
    // hotspot, where TCP waited its 200 ms retransmission timeout and froze the picture. After 120 ms
    // the frame is given up and the phone asked for a key frame.
    private static final int FRAG = 1200;
    private static final long NACK_AFTER_NS = 8_000_000, NACK_EVERY_NS = 20_000_000, GIVE_UP_NS = 120_000_000;

    private static final class Frame {
        long head;
        int count = -1, have;
        byte[][] frags;
        long firstNs, lastNs, nackNs;
        boolean nacked;
    }

    private void startUdp(String host) throws IOException {
        java.net.DatagramSocket u = new java.net.DatagramSocket();
        u.setReceiveBufferSize(4 << 20);
        u.setSoTimeout(5);
        u.connect(new InetSocketAddress(host, UDP_PORT));
        udpSocket = u;
        Thread t = new Thread(() -> udpLoop(u), "zd-udp");
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    private void udpLoop(java.net.DatagramSocket u) {
        byte[] buf = new byte[2048];
        java.net.DatagramPacket p = new java.net.DatagramPacket(buf, buf.length);
        java.util.TreeMap<Integer, Frame> pending = new java.util.TreeMap<>();
        int next = -1, newest = -1;
        long helloNs = 0, keyAskNs = 0;
        while (udpSocket == u) {
            long now = System.nanoTime();
            if (now - helloNs > 500_000_000L) {              // hello / keepalive: where to send video
                helloNs = now;
                try { u.send(new java.net.DatagramPacket(new byte[] {'H'}, 1)); } catch (IOException e) { return; }
            }
            try {
                p.setLength(buf.length);
                u.receive(p);
                int len = p.getLength();
                if (len >= 16) {
                    java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, len);
                    int seq = bb.getInt();
                    long head = bb.getLong();
                    int idx = bb.getShort() & 0xffff, count = bb.getShort() & 0xffff;
                    bytes += len - 16;
                    if (next == -1) next = seq;
                    if (seq - next >= 0 && idx < count) {
                        Frame f = pending.get(seq);
                        if (f == null) { f = new Frame(); f.firstNs = now; pending.put(seq, f); }
                        if (f.count < 0) { f.count = count; f.frags = new byte[count][]; f.head = head; }
                        if (f.frags[idx] == null) {
                            f.frags[idx] = java.util.Arrays.copyOfRange(buf, 16, len);
                            f.have++;
                            f.lastNs = now;
                        }
                        if (seq - newest > 0 || newest == -1) newest = seq;
                    }
                }
            } catch (java.net.SocketTimeoutException e) {
                // nothing for 5 ms: look for holes below
            } catch (IOException e) {
                return;
            }
            now = System.nanoTime();
            // deliver every complete frame in order
            for (;;) {
                Frame f = pending.get(next);
                if (f == null || f.count < 0 || f.have < f.count) break;
                pending.remove(next);
                next++;
                if (f.nacked) recovered++;
                deliver(f);
            }
            if (next == -1 || newest == -1 || newest - next < 0) continue;
            // holes: ask again, or give up on the oldest one
            for (int seq = next; seq - newest <= 0; seq++) {
                Frame f = pending.get(seq);
                boolean later = seq != newest;               // a later frame is here: this one's sending is over
                long since = f == null ? 0 : now - f.lastNs;
                if (f != null && f.count >= 0 && f.have == f.count) continue;
                if (f == null) { f = new Frame(); f.firstNs = f.lastNs = now; pending.put(seq, f); }
                if (seq == next && now - f.firstNs > GIVE_UP_NS) {
                    pending.remove(seq);
                    next++;
                    skipped++;
                    if (now - keyAskNs > 300_000_000L) { keyAskNs = now; sendControl(new byte[] {17}); }
                    continue;
                }
                if (!later && since < NACK_AFTER_NS) continue;
                if (f.nacked && now - f.nackNs < NACK_EVERY_NS) continue;
                java.nio.ByteBuffer req = java.nio.ByteBuffer.allocate(5 + 2 * Math.max(1, f.count < 0 ? 1 : f.count - f.have));
                req.put((byte) 'N').putInt(seq);
                if (f.count < 0) req.putShort((short) 0xFFFF);
                else for (int k = 0; k < f.count && req.remaining() >= 2; k++) if (f.frags[k] == null) req.putShort((short) k);
                try { u.send(new java.net.DatagramPacket(req.array(), req.position())); } catch (IOException e) { return; }
                f.nacked = true;
                f.nackNs = now;
                nacks++;
            }
        }
    }

    private void deliver(Frame f) {
        int size = 0;
        for (byte[] b : f.frags) size += b.length;
        byte[] data = new byte[size];
        int off = 0;
        for (byte[] b : f.frags) { System.arraycopy(b, 0, data, off, b.length); off += b.length; }
        int i = (int) (f.head >>> 58 & 7);
        if (i >= band.length || (f.head & (1L << 62)) != 0) return;
        frameIn(i, data, f.head & 0x03ffffffffffffffL & ~(1L << 61));
    }

    // An access unit delimiter right after the frame: "this frame is complete". A decoder that cuts
    // the stream into frames by itself (Rockchip MPP) otherwise waits for the NEXT frame to start
    // before it decodes this one: one frame interval of latency (measured 90 ms at 14 fps).
    private static final byte[] AUD = {0, 0, 0, 1, 0x09, (byte) 0xF0};
    private static final byte[] AUD_HEVC = {0, 0, 0, 1, 0x46, 0x01, 0x50};    // NAL type 35, pic_type 2

    private byte[] withAud(byte[] frame) {
        byte[] aud = hevc ? AUD_HEVC : AUD;
        byte[] out = new byte[frame.length + aud.length];
        System.arraycopy(frame, 0, out, 0, frame.length);
        System.arraycopy(aud, 0, out, frame.length, aud.length);
        return out;
    }

    // this step did not work on this unit: the next one from now on (remembered), the app started again
    private volatile boolean fallingBack;

    private void fallBackToAvc(String why) {
        if (fallingBack || forcedCodec) return;
        fallingBack = true;
        android.util.Log.w("zerodash", "codec step " + step + " failed: " + why);
        getSharedPreferences("car", MODE_PRIVATE).edit().putInt("codec_step", step + 1).remove("hevc_failed").commit();
        main.post(() -> {
            stopSession();
            startActivity(new android.content.Intent(this, CarActivity.class)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
            finish();
        });
    }

    private static int indexOf0(byte[] b) { for (int i = 0; i < b.length; i++) if (b[i] == 0) return i; return b.length; }

    private void closeSockets() {
        try { if (videoSocket != null) videoSocket.close(); } catch (IOException ignored) { }
        try { if (controlSocket != null) controlSocket.close(); } catch (IOException ignored) { }
        if (udpSocket != null) udpSocket.close();
        videoSocket = controlSocket = null;
        udpSocket = null;
        control = null;
    }

    // ---- 4: decode straight onto the screen ----------------------------------------------------

    private void startCodec(Band b) throws IOException {
        releaseCodec(b);
        Surface s = b.surface;
        if (s == null || b.w == 0) return;
        MediaCodec m = null;
        // low latency where the decoder knows it; some (Rockchip OMX) refuse the key outright: then without
        for (boolean lowLatency : new boolean[] {true, false}) {
            MediaFormat f = MediaFormat.createVideoFormat(mime, b.w, b.h);
            if (lowLatency && Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            if (lowLatency) f.setInteger(MediaFormat.KEY_PRIORITY, 0);   // realtime
            m = decoderName != null ? MediaCodec.createByCodecName(decoderName) : MediaCodec.createDecoderByType(mime);
            try {
                m.configure(f, s, null, 0);
                lowLatencyOn = lowLatency;
                break;
            } catch (RuntimeException e) {
                m.release();
                m = null;
                if (!lowLatency) throw e;
            }
        }
        m.start();
        final MediaCodec started = m;
        b.codec = m;
        queue(b, b.config, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
        // the output: show every frame the moment it is decoded; note how long it was inside
        Thread out = new Thread(() -> {
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            while (b.codec == started) {
                try {
                    int i = started.dequeueOutputBuffer(bi, 20_000);
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) decoderNote = "out " + started.getOutputFormat().getInteger(MediaFormat.KEY_WIDTH) + "x" + started.getOutputFormat().getInteger(MediaFormat.KEY_HEIGHT);
                    if (i < 0) continue;
                    // show it at the next vsync: the frame's own time is the phone's clock, which
                    // SurfaceFlinger here calls implausible (and logs, twice a frame)
                    started.releaseOutputBuffer(i, System.nanoTime());
                    b.frames++;
                    framesOut++;
                    long now = System.nanoTime();
                    synchronized (b) {
                        for (int k = 0; k < b.inPts.length; k++) {
                            if (b.inPts[k] == bi.presentationTimeUs && b.inAt[k] != 0) {
                                long ns = now - b.inAt[k];
                                decodeNsSum += ns;
                                decodeCount++;
                                decodeNsMax = Math.max(decodeNsMax, ns);
                                b.inAt[k] = 0;
                                break;
                            }
                        }
                    }
                } catch (IllegalStateException e) {
                    if (b.codec == started) { decoderNote = "decoder error: " + e; if (hevc) fallBackToAvc(decoderNote); }
                    return;
                }
            }
        }, "zd-output");
        out.start();
        // intra refresh sends no key frames by itself: ask for one to start from
        sendControl(new byte[] {17});
    }

    private void queue(Band b, byte[] data, long pts, int flags) {
        MediaCodec m = b.codec;
        if (m == null || data == null) return;
        try {
            // wait for the decoder rather than drop: a dropped frame breaks every later one until the
            // rolling refresh repairs the picture (up to 0.75 s: a freeze). If it must go, ask the
            // phone for a full frame at once.
            int i = m.dequeueInputBuffer(250_000);
            if (i < 0) {
                if (flags == 0) { drops++; sendControl(new byte[] {17}); }
                return;
            }
            ByteBuffer buf = m.getInputBuffer(i);
            buf.clear();
            buf.put(data);
            if (flags == 0) {
                synchronized (b) {
                    b.inPts[b.inNext] = pts;
                    b.inAt[b.inNext] = System.nanoTime();
                    b.inNext = (b.inNext + 1) % b.inPts.length;
                }
            }
            m.queueInputBuffer(i, 0, data.length, pts, flags);
            if (flags == 0) framesIn++;
        } catch (IllegalStateException e) {
            decoderNote = "decoder error (in): " + e;
            if (hevc) fallBackToAvc(decoderNote);
        }
    }

    private void releaseCodec(Band b) {
        MediaCodec m = b.codec;
        b.codec = null;
        if (m == null) return;
        try { m.stop(); } catch (Exception ignored) { }
        try { m.release(); } catch (Exception ignored) { }
    }

    // ---- touches and keys back to the phone ----------------------------------------------------

    private void touch(MotionEvent e) {
        if (band.length == 0 || band[0].w == 0) return;
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE) {
            moves++;
            for (int i = 0; i < e.getPointerCount(); i++) sendTouch(2, e, i, true);
            return;
        }
        int scrcpy = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN ? 0
                : action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL ? 1 : -1;
        if (scrcpy >= 0) sendTouch(scrcpy, e, e.getActionIndex(), scrcpy == 0);
    }

    // scrcpy INJECT_TOUCH_EVENT: coordinates in the whole stream's pixels (all bands; Dash scales from there)
    private void sendTouch(int action, MotionEvent e, int index, boolean pressed) {
        int fullW = band[0].w, fullH = 0;
        for (Band b : band) fullH += b.h;
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(32);
        DataOutputStream o = new DataOutputStream(bo);
        try {
            o.writeByte(2);
            o.writeByte(action);
            o.writeLong(e.getPointerId(index));
            o.writeInt(Math.round(e.getX(index) * fullW / stack.getWidth()));
            o.writeInt(Math.round(e.getY(index) * fullH / stack.getHeight()));
            o.writeShort(fullW);
            o.writeShort(fullH);
            o.writeShort(pressed ? 0xffff : 0);
            o.writeInt(0);
            o.writeInt(0);
        } catch (IOException ignored) { }
        sendControl(bo.toByteArray());
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) { sendKey(0, KeyEvent.KEYCODE_BACK); return true; }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) { sendKey(1, KeyEvent.KEYCODE_BACK); return true; }
        return super.onKeyUp(keyCode, event);
    }

    private void sendKey(int action, int keycode) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(14);
        DataOutputStream o = new DataOutputStream(b);
        try { o.writeByte(0); o.writeByte(action); o.writeInt(keycode); o.writeInt(0); o.writeInt(0); } catch (IOException ignored) { }
        sendControl(b.toByteArray());
    }

    // control messages leave on one worker thread (never on the UI thread: it is network), in
    // order: a thread per message (as before) let a fast pan's moves overtake each other
    private final java.util.concurrent.ExecutorService sender =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "zd-control"));

    private void sendControl(byte[] msg) {
        DataOutputStream c = control;
        if (c == null) return;
        sender.execute(() -> {
            synchronized (this) {
                try { c.write(msg); c.flush(); } catch (IOException ignored) { }
            }
        });
    }

    // ---- the stats line ------------------------------------------------------------------------

    private void tickStats() {
        main.postDelayed(() -> {
            int f = Integer.MAX_VALUE, by = bytes;
            for (Band b : band) { f = Math.min(f, b.frames); b.frames = 0; }   // the slowest band is the frame rate
            if (band.length == 0) f = 0;
            bytes = 0;
            long n = decodeCount, avg = n == 0 ? 0 : decodeNsSum / n / 1_000_000, max = decodeNsMax / 1_000_000;
            // HEVC check: pictures within 4 s of the stream's start, and not lagging for 3 s in a row
            if (hevc && configAtNs != 0 && !forcedCodec) {
                if (framesOut == 0 && System.nanoTime() - configAtNs > 4_000_000_000L) fallBackToAvc("no picture in 4 s");
                laggySeconds = n > 0 && avg > 150 ? laggySeconds + 1 : 0;
                if (laggySeconds >= 3) fallBackToAvc("decoding " + avg + " ms a frame");
            }
            decodeNsSum = decodeCount = decodeNsMax = 0;
            int dropped = drops;
            long gap = gapNsMax / 1_000_000;
            drops = 0;
            gapNsMax = 0;
            String agreed = String.format(java.util.Locale.ROOT, "screen %dx%d @%.0f Hz · stream %dx%d @%d dpi (%s) · %d fps %d kbit/s · %s",
                    screenW, screenH, refresh, streamW, streamH, streamDpi, how, fps, kbps, decoderName);
            String live = band.length > 0 && band[0].w > 0 ? String.format(java.util.Locale.ROOT, "\nvideo %dx%d ×%d · %d fps · %.1f Mbit/s · decode %d ms (max %d) · dropped %d · longest gap between frames %d ms",
                    band[0].w, band[0].h, band.length, f, by * 8 / 1e6, avg, max, dropped, gap) + " · touch moves " + moves + (udpSocket != null ? String.format(java.util.Locale.ROOT, " · udp resend asks %d, saved %d, skipped %d", nacks, recovered, skipped) : "") : "";
            moves = 0;
            nacks = recovered = skipped = 0;
            if (!live.isEmpty()) android.util.Log.i("zerodash", live.substring(1));
            stats.setText(agreed + live + "\ndecoder: " + framesIn + " in, " + framesOut + " out" + (decoderNote.isEmpty() ? "" : " · " + decoderNote) + "\n" + status);
            tickStats();
        }, 1000);
    }

    // Wi-Fi power save off while we are on screen: a dozing radio gets its packets only at the next
    // beacon (measured: a ~100 ms stall every second on the RK3326's Unisoc chip). The low-latency
    // lock (Android 10+) turns power save off, and low-latency mode on where the chip has it;
    // high-perf is the older way to the same power-save switch.
    @SuppressWarnings("deprecation")
    @Override
    protected void onResume() {
        super.onResume();
        if (wifiLock == null) {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wm.createWifiLock(mode, "zerodash:video");
            wifiLock.setReferenceCounted(false);
        }
        wifiLock.acquire();
    }

    @Override
    protected void onPause() {
        if (wifiLock != null) wifiLock.release();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopSession();
        super.onDestroy();
    }
}
