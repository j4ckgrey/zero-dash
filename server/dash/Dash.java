// zero_dash: the phone draws the WHOLE car screen and sends it as one video.
//
// Runs on the phone as uid shell (app_process) on top of the scrcpy server's classes, like Apps.java:
//   - every pane is an app on its own hidden screen (virtual display), drawn into a GL texture
//   - our own UI (bottom bar, app drawer, rounded pane corners) is drawn with Canvas into a bitmap
//   - a pane named "ui.media" is our own media panel instead of an app (MediaPanel.java)
//   - a GL loop composes panes + UI into ONE H.264 encoder at the client's exact size
//   - touches arrive in full-screen coordinates; we decide what was hit (pane, bar, drawer)
// The client only decodes one video and sends touches back. Wire format = scrcpy's (one video
// socket + one control socket on localabstract:scrcpy_<scid>), so the bridge reads it as one pane.
//
//   CLASSPATH=/data/local/tmp/car_link-server-dash.jar:/data/local/tmp/car_link-dash.dex app_process / Dash \
//       scid=1234abcd panes=com.google.android.apps.maps:850,com.google.android.apps.youtube.music:430 \
//       size=1280x720 dpi=160 hz=60 fps=60 bitrate=max [token=… media=com.aspiro.tidal medialabel=TIDAL] [vdm=auto|<id>|0]
//
// The car's own space on the phone (2026-10-26, as the glasses' phone windows): the app panes live on an Android VIRTUAL
// DEVICE (vdm=, the scrcpy wrapper's option) — its displays have their own power group and are always unlocked, so the
// phone locks and sleeps as usual (panel OFF) while Maps / Waze / music keep drawing for the car. Apps then tick at
// SurfaceFlinger's ~62 Hz software clock. ⚠ Measured 10-26: touch-driven pans reach only ~45 fps with the panel off (60 on).
// vdm=0 = plain displays (+ KeepAwake).
// 10-27: Dash starts without a car; the apps start with the first screen it shows: the car's stream, or THIS phone's own
// screen (the app's "Use this phone as the car screen": Dash draws straight into the app's surface, listenPhone).
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.Surface;

import com.genymobile.scrcpy.FakeContext;
import com.genymobile.scrcpy.Workarounds;
import com.genymobile.scrcpy.control.ControlMessage;
import com.genymobile.scrcpy.control.ControlMessageReader;
import com.genymobile.scrcpy.device.Device;
import com.genymobile.scrcpy.device.Streamer;
import com.genymobile.scrcpy.model.Point;
import com.genymobile.scrcpy.video.VideoCodec;
import com.genymobile.scrcpy.wrappers.DisplayManager;
import com.genymobile.scrcpy.wrappers.InputManager;
import com.genymobile.scrcpy.wrappers.ServiceManager;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

public final class Dash {

    // design tokens (the sketches: zero_dash canvas) — dp sizes, scaled by the client's density
    private static final int BG = 0xFF0A0C0F, SURFACE = 0xFF14171C, SURFACE2 = 0xFF1C2027;
    private static final int TEXT = 0xFFF2F4F7, MUTED = 0xFFB4BCC6, LABEL = 0xFF9AA3AE, ACCENT = 0xFFFFB020;
    private static final float BAR_DP = 56, GAP_DP = 10, PANE_RADIUS_DP = 18;
    private static final String[][] GROUPS = {
        {"navigation", "NAVIGATION"}, {"media", "MUSIC & AUDIO"}, {"messaging", "MESSAGES & CALLS"}, {"other", "MORE"}};

    // virtual display flags (as scrcpy's NewDisplayCapture): a bare app screen, own focus, touch
    private static final int VD_FLAGS = android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            | android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            | 1 << 6 /* SUPPORTS_TOUCH */ | 1 << 7 /* ROTATES_WITH_CONTENT */ | 1 << 8 /* DESTROY_CONTENT_ON_REMOVAL */
            | 1 << 10 /* TRUSTED */ | 1 << 11 /* OWN_DISPLAY_GROUP */ | 1 << 12 /* ALWAYS_UNLOCKED */
            | 1 << 13 /* TOUCH_FEEDBACK_DISABLED */ | 1 << 14 /* OWN_FOCUS */ | 1 << 15 /* DEVICE_DISPLAY_GROUP */;

    private static final class Pane {
        final String pkg;
        final float weight;
        String app;                        // the app it shows now (null: its pkg; a pane is re-used)
        final Rect rect = new Rect();
        int tex;
        SurfaceTexture st;
        Surface surface;
        VirtualDisplay vd;
        int displayId;
        int pending;                       // frames queued in the SurfaceTexture, not yet latched
        final float[] mtx = new float[16];
        CanvasPane panel;                  // "ui.media" / "ui.home": drawn by us, no virtual display
        boolean hidden;                    // the user's layout mode leaves it out (rect empty, it keeps running)

        Pane(String pkg, float weight) { this.pkg = pkg; this.weight = weight; }
    }

    private final List<Pane> panes = new ArrayList<>();
    private int fps, bitrate;              // the client may lower them to what it can show and decode (msg 31); bitrate 0 = the encoder's max
    private final String token, mediaPkg, mediaLabel;
    private int width, height, dpi;
    private float d;                       // px per dp

    private Handler gl;                    // everything below runs on this thread
    private EGLDisplay eglDisplay;
    private EGLContext eglContext;
    private EGLConfig eglConfig;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int progOes, progTex;
    private FloatBuffer quad;

    private final Object streamLock = new Object();
    private Streamer streamer;             // the car's stream (null until one connects)
    private MediaCodec codec;
    private Thread drain;
    private volatile boolean encoding;

    private Bitmap ui;
    private int uiTex;
    private boolean uiDirty;
    private boolean renderPosted;
    private long lastRenderNs;

    // floating now playing (no music widget or panel on screen): card over the first pane, or a bubble
    private MediaPanel nowSource;
    private MediaPanel floatSrc;           // what the floating card shows this frame (null: no card)
    // motion (Motion.java): floating card 1 ↔ bubble 0, drawer 0 … 1, startup/resize cover 1 → 0
    private final Motion floatMo = new Motion(1, 55), drawerMo = new Motion(0, 50), cover = new Motion(1, 90);
    private long coverHoldUntilMs = SystemClock.uptimeMillis() + 2500;   // until the apps have settled
    private long lastTickNs;
    private RectF pressed;                                                // press feedback
    // where the floating card/bubble sits: side 0 left … 1 right, y = down from the pane's top (px);
    // dragging adds the finger's offset, letting go eases it to the nearest side
    private final Motion floatSide = new Motion(1, 60), floatY = new Motion(0, 60);
    private boolean floatDragging;
    private float dragDx, dragDy;
    private final RectF floatRect = new RectF();
    private final List<Object[]> floatHits = new ArrayList<>();   // {RectF, Runnable}

    private int focused;
    // the design's cells on screen: {Rect, group, cell, Pane or null}; the drawer's "Open in" target
    // is the cell last touched (or picked in the drawer)
    private final List<Object[]> cells = new ArrayList<>();
    private int selGroup = -1, selCell = -1;
    private final List<Object[]> chipHits = new ArrayList<>();     // {RectF, int[] {group, cell}} or {RectF, "widgets"|"media"}
    private ZdLink link;                                           // the phone app (layout changes from the car)
    // typing: the keyboard shows on an app pane's own screen, so it is only as wide as the pane;
    // while it is up that pane takes the whole screen above the bar (watchIme)
    private Pane typing;
    private volatile long imeWatchUntil;
    private long imeHiddenSince;
    private boolean coverLogo = true;                              // false: a plain dim (typing in / out)
    private boolean drawerOpen;
    private List<Apps.CarApp> apps = new ArrayList<>();
    private final List<Object[]> drawerHits = new ArrayList<>();   // {RectF, CarApp}
    private final RectF drawerButton = new RectF(), drawerPanel = new RectF();

    // touch: one gesture goes to whatever its first finger hit
    private static final int T_NONE = 0, T_PANE = 1, T_BAR = 2, T_DRAWER = 3, T_PANEL = 4, T_FLOAT = 5, T_PLAYER = 6;

    // the full Now playing screen (any music tile / strip / the card's art): over the car screen,
    // the bar stays. Its seekbar's thumb follows the finger; letting go seeks.
    private MediaPanel player;                                     // whose music (null: closed)
    private final Motion playerMo = new Motion(0, 50);
    private final List<Object[]> playerHits = new ArrayList<>();   // {RectF, Runnable}
    private final RectF seekTrack = new RectF();
    private float seekFrac = -1;                                   // while the thumb is held: where (0…1)
    private boolean seeking;
    private int target = T_NONE;
    private Pane targetPane;
    private long downTime;
    // ⚗ 10-26: touches stamped this many ms in the past. Scripted A/B (identical 20 s pans, panel off, ×3): 0 → 45.6 fps,
    // 50 → 45.5 — NO effect (one hand-panned 60 was a fluke). Kept as an option at 0 for later tests.
    private static long touchLeadMs;
    // keep the phone awake (panel dark): auto = only without the virtual device (plain displays blank when the phone sleeps)
    private static boolean awake;
    private final Map<Long, float[]> pointers = new LinkedHashMap<>();   // client pointer id → screen x, y
    private float downX, downY;

    private Dash(List<Pane> panes, int width, int height, int dpi, int fps, int bitrate,
                 String token, String mediaPkg, String mediaLabel) {
        this.token = token;
        this.link = new ZdLink(token);
        this.mediaPkg = mediaPkg;
        this.mediaLabel = mediaLabel;
        this.panes.addAll(panes);
        this.width = width & ~7;
        this.height = height & ~7;
        this.dpi = dpi;
        this.d = dpi / 160f;
        this.fps = fps;
        this.bitrate = bitrate;
    }

    // the GC would finalize (= close) sockets nothing refers to any more; Streamer keeps only the fd
    private static final LocalSocket[] sockets = new LocalSocket[2];
    private static java.io.FileDescriptor videoFd;

    public static void main(String... args) throws Exception {
        Looper.prepareMainLooper();
        Workarounds.apply();
        loadSystemFonts();
        bold = font(700);
        medium = font(500);

        Map<String, String> o = new LinkedHashMap<>();
        // 120 parked (2026-10-26): 60 until it runs stable; the car may ask for less (msg 31, e.g. 40)
        o.put("scid", "0"); o.put("size", "1280x720"); o.put("dpi", "160"); o.put("hz", "60"); o.put("fps", "60");
        // bitrate: max = the encoder's own top rate; only the client's limit (msg 31) lowers it
        o.put("bitrate", "max"); o.put("vdm", "auto"); o.put("awake", "auto"); o.put("touchlead", "0"); o.put("pin", "0");
        o.put("token", ""); o.put("media", "com.aspiro.tidal"); o.put("medialabel", "TIDAL");
        o.put("panes", "com.google.android.apps.maps:850,com.google.android.apps.youtube.music:430");
        for (String a : args) { int eq = a.indexOf('='); if (eq > 0) o.put(a.substring(0, eq), a.substring(eq + 1)); }

        List<Pane> panes = new ArrayList<>();
        for (String spec : o.get("panes").split(",")) {
            String[] p = spec.split(":");
            panes.add(new Pane(p[0], p.length > 1 ? Float.parseFloat(p[1]) : 1));
        }
        String[] size = o.get("size").split("x");
        int vdm = o.get("vdm").equals("auto") ? findAssociation() : Integer.parseInt(o.get("vdm"));
        awake = o.get("awake").equals("1") || o.get("awake").equals("auto") && vdm <= 0;
        touchLeadMs = Long.parseLong(o.get("touchlead"));
        // pin=<Hz> with awake: the phone's panel held at that rate while Dash runs (Settings.System peak/min, the wearer's values
        // put back at the end) — the apps' clock follows the panel, so 120 fps apps need the panel on AND at 120
        if (awake && Float.parseFloat(o.get("pin")) > 0) {
            restoreRefreshWhenGone();
            com.genymobile.scrcpy.KeepAwake.setPinnedRefreshRate(Float.parseFloat(o.get("pin")));
        }
        if (vdm > 0) DisplayManager.setVdmAssociation(vdm);
        // ⭐ 10-26 (perfetto; the app throttle: Device.startApp): on the virtual device the hidden screens get NO requested rate — SurfaceFlinger
        // composites a virtual display with a requested rate only on ticks "in phase" with it (SurfaceFlinger.cpp, outputs for
        // virtual displays), and with the panel off the ~62.5 Hz software ticks drift against the 120 Hz grid: ~35 of Maps'
        // 61 fps reached Dash. Plain displays keep the request (they follow the panel).
        if (vdm <= 0) DisplayManager.setRequestedRefreshRate(Float.parseFloat(o.get("hz")));
        System.out.println("[dash] " + (vdm > 0 ? "panes on the virtual device (association " + vdm + ")" : "panes on plain displays (keep awake)"));

        // Dash runs before any car: the apps start with the first screen it shows (the car's stream, or this phone's own
        // screen: the app's "Use this phone as the car screen", listenPhone)
        Dash dash = new Dash(panes, Integer.parseInt(size[0]), Integer.parseInt(size[1]), Integer.parseInt(o.get("dpi")),
                Integer.parseInt(o.get("fps")), o.get("bitrate").equals("max") ? 0 : Integer.parseInt(o.get("bitrate")),
                o.get("token"), o.get("media"), o.get("medialabel"));
        dash.start();
        dash.listenPhone();
        String scid = o.get("scid");
        new Thread(() -> {
            try {
                dash.serveCar(scid);
            } catch (IOException e) {
                System.out.println("[dash] control closed: " + e.getMessage());
                System.exit(0);
            }
        }, "dash-car").start();
        Looper.loop();
    }

    // the car (or the bridge's browser): scrcpy's handshake — video socket (dummy byte), control socket, the device name —
    // then the stream; it gets the screen, and its control messages are read here until it leaves (Dash exits)
    private void serveCar(String scid) throws IOException {
        LocalServerSocket server = new LocalServerSocket("scrcpy_" + scid);
        LocalSocket video = server.accept();
        sockets[0] = video;
        videoFd = video.getFileDescriptor();
        OutputStream vout = video.getOutputStream();
        vout.write(0);
        LocalSocket control = server.accept();
        sockets[1] = control;
        server.close();
        byte[] name = new byte[64];
        byte[] model = (Build.MANUFACTURER + " " + Build.MODEL).getBytes(StandardCharsets.UTF_8);
        System.arraycopy(model, 0, name, 0, Math.min(model.length, 63));
        vout.write(name);

        streamer = new Streamer(video.getFileDescriptor(), VideoCodec.H264, true, true);
        streamer.writeVideoHeader();
        gl.post(this::carArrived);

        ControlMessageReader r = new ControlMessageReader(control.getInputStream());
        for (;;) {
            ControlMessage msg = r.read();
            if (msg.getType() == ControlMessage.TYPE_INJECT_TOUCH_EVENT && msg.getAction() == MotionEvent.ACTION_MOVE) {
                long slot = System.nanoTime() / 16_666_667L;
                if (slot != lastMoveSlot) { lastMoveSlot = slot; stat.incrementAndGet(S_MOVE_SLOTS); }
            }
            gl.post(() -> onControl(msg));
        }
    }

    // one screen at a time: a car arriving takes it from the phone (the app goes back to its controls page)
    private void carArrived() {
        car = true;
        if (phoneOut != EGL14.EGL_NO_SURFACE) {
            System.out.println("[dash] car connected: off the phone's screen");
            tellPhone("car");
            leavePhone();
        }
        try {
            startEncoder();
        } catch (IOException e) {
            e.printStackTrace();
            System.exit(1);
        }
        go();
        render();
    }

    private void start() {
        HandlerThread t = new HandlerThread("dash-gl");
        t.start();
        gl = new Handler(t.getLooper());
        gl.post(() -> {
            initEgl();
            startStats();
            watchIme();
        });
        // the app list (labels, icons, kinds) takes a few seconds: in the background
        new Thread(() -> {
            List<Apps.CarApp> list = Apps.carApps(FakeContext.get().getPackageManager(), 96);
            gl.post(() -> {
                apps = list;
                if (drawerOpen) redrawUi();
                // the media panel's source picker: the car apps of kind media
                List<MediaPanel.Source> sources = new ArrayList<>();
                for (Apps.CarApp a : list) if (a.kind.equals("media")) sources.add(new MediaPanel.Source(a.pkg, a.label, a.icon));
                for (Pane p : panes) {
                    if (p.panel instanceof MediaPanel) ((MediaPanel) p.panel).setSources(sources);
                    if (p.panel instanceof WidgetPanel) ((WidgetPanel) p.panel).media.setSources(sources);
                }
            });
            System.out.println("[dash] " + list.size() + " car apps");
        }, "dash-apps").start();
    }

    // the first screen (the car's stream or the phone's own), its EGL surface current: the GL objects, the apps, the layout
    private boolean going;

    private void go() {
        if (going) return;
        going = true;
        try {
            // the phone in a pocket: the panes' virtual device stays awake on its own, the phone sleeps;
            // only the CPU is held (a partial wake lock, as Android Auto) so the stream never suspends.
            // And KeepAwake (createPane → keepAwake): see there.
            cpuLock = ((android.os.PowerManager) FakeContext.get().getSystemService(android.content.Context.POWER_SERVICE))
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "zero_dash:stream");
            cpuLock.acquire();
            initGl();
            for (int i = 0; i < panes.size(); i++) createPane(panes.get(i), i);
            boolean musicOnScreen = false;
            for (Pane p : panes) musicOnScreen |= p.panel != null;
            if (!musicOnScreen) {
                // nobody shows the music: the floating card does (its data from an off-screen media panel)
                nowSource = new MediaPanel(new MediaPanel.Host() {
                    @Override public void post(Runnable r) { gl.post(r); }
                    @Override public void changed() { redrawUi(); }
                    @Override public void openPlayer(MediaPanel m) { Dash.this.openPlayer(m); }
                }, mediaPkg, mediaLabel, token, bold, medium);
            }
            layout();
            scheduleClock();
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    // ---- the phone itself as the car screen -----------------------------------------------------
    // The zero_dash app's "Use this phone as the car screen" opens a full-screen page (CarScreenActivity) and connects
    // here (TCP 127.0.0.1:27191: SELinux forbids app → shell unix sockets), one JSON object per line each way:
    //   → {"op":"hello","token":…}            the token MediaService was started with
    //   → {"op":"screen","w","h","dpi","hz"}  its surface is ready: Dash takes it from the app's provider (a Surface only
    //                                          travels in a Binder parcel) and draws there, no video in between
    //   → {"op":"touch","a":0|1|2,"id","x","y"}  one pointer down / up / move, in the screen's pixels
    //   → {"op":"gone"}  ← {"op":"ok"}         its surface goes away: Dash lets go of it before the app returns
    //   ← {"op":"home"}                        the bar's app button: back to the controls page
    //   ← {"op":"car"}                         a car connected and took the screen
    private static final int PHONE_PORT = 27191;
    private static final String SCREEN_AUTHORITY = "com.j4ckgrey.zerodash.screen";
    private EGLSurface phoneOut = EGL14.EGL_NO_SURFACE;
    private Surface phoneSurface;
    private OutputStream phoneLink;
    private boolean car;
    private final RectF homeButton = new RectF();
    private Bitmap homeIcon;

    private boolean showing() { return encoding || phoneOut != EGL14.EGL_NO_SURFACE; }

    private void listenPhone() {
        Thread t = new Thread(() -> {
            try (java.net.ServerSocket ss = new java.net.ServerSocket()) {
                ss.setReuseAddress(true);
                ss.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), PHONE_PORT), 1);
                for (;;) {
                    try (java.net.Socket s = ss.accept()) {
                        s.setTcpNoDelay(true);
                        servePhone(s);
                    } catch (Exception e) {
                        System.out.println("[dash] phone screen: " + e);
                    }
                    synchronized (this) { phoneLink = null; }
                    gl.post(this::leavePhone);
                }
            } catch (IOException e) {
                System.out.println("[dash] phone screen: no port " + PHONE_PORT + ": " + e.getMessage());
            }
        }, "dash-phone");
        t.setDaemon(true);
        t.start();
    }

    private void servePhone(java.net.Socket s) throws Exception {
        java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        String line = in.readLine();
        if (line == null || !token.equals(new JSONObject(line).optString("token"))) return;
        synchronized (this) { phoneLink = s.getOutputStream(); }
        tellPhone("hello");
        while ((line = in.readLine()) != null) {
            JSONObject m = new JSONObject(line);
            switch (m.optString("op")) {
                case "touch": {
                    int a = m.getInt("a");
                    long id = m.getLong("id");
                    float x = (float) m.getDouble("x"), y = (float) m.getDouble("y");
                    gl.post(() -> { if (phoneOut != EGL14.EGL_NO_SURFACE) onTouch(a, id, x, y); });
                    break;
                }
                case "screen": {
                    Surface surface = screenSurface();
                    if (surface == null) { System.out.println("[dash] phone screen: the app gave no surface"); break; }
                    int w = m.getInt("w"), h = m.getInt("h"), sdpi = m.getInt("dpi"), hz = m.optInt("hz", 60);
                    gl.post(() -> enterPhone(surface, w, h, sdpi, hz));
                    break;
                }
                case "gone": {
                    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                    gl.post(() -> { leavePhone(); done.countDown(); });
                    done.await(1, java.util.concurrent.TimeUnit.SECONDS);
                    tellPhone("ok");
                    break;
                }
                default:
                    break;
            }
        }
    }

    private synchronized void tellPhone(String op) {
        if (phoneLink == null) return;
        try { phoneLink.write(("{\"op\":\"" + op + "\"}\n").getBytes(StandardCharsets.UTF_8)); }
        catch (IOException e) { phoneLink = null; }
    }

    // the app's Surface, from its content provider (only uid shell may ask): IContentProvider.call by reflection, as the
    // scrcpy wrapper does for "settings" (its call is tied to that authority)
    private Surface screenSurface() {
        android.os.IBinder tok = new android.os.Binder();
        com.genymobile.scrcpy.wrappers.ActivityManager am = ServiceManager.getActivityManager();
        Object provider = am.getContentProviderExternal(SCREEN_AUTHORITY, tok);
        if (provider == null) return null;
        try {
            Bundle extras = new Bundle();
            extras.putString("token", token);
            Bundle r;
            if (Build.VERSION.SDK_INT >= 31) {
                r = (Bundle) provider.getClass().getMethod("call", android.content.AttributionSource.class, String.class, String.class,
                        String.class, Bundle.class).invoke(provider, FakeContext.get().getAttributionSource(), SCREEN_AUTHORITY, "surface", null, extras);
            } else {
                r = (Bundle) provider.getClass().getMethod("call", String.class, String.class, String.class, String.class, String.class,
                        Bundle.class).invoke(provider, FakeContext.PACKAGE_NAME, null, SCREEN_AUTHORITY, "surface", null, extras);
            }
            return r == null ? null : (Surface) r.getParcelable("surface");
        } catch (Exception e) {
            System.out.println("[dash] phone screen: provider call: " + e);
            return null;
        } finally {
            try {
                java.lang.reflect.Method rm = am.getClass().getDeclaredMethod("removeContentProviderExternal", String.class, android.os.IBinder.class);
                rm.setAccessible(true);
                rm.invoke(am, SCREEN_AUTHORITY, tok);
            } catch (Exception ignored) { }
        }
    }

    // the phone's screen: the same car screen, drawn straight into the app's surface at its size, density and refresh
    private void enterPhone(Surface s, int w, int h, int newDpi, int hz) {
        if (car) { tellPhone("car"); s.release(); return; }           // the car has the screen
        leavePhone();
        EGLSurface out = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, s, new int[] {EGL14.EGL_NONE}, 0);
        if (out == EGL14.EGL_NO_SURFACE) {
            System.out.println("[dash] phone screen: no EGL surface (0x" + Integer.toHexString(EGL14.eglGetError()) + ")");
            s.release();
            return;
        }
        phoneSurface = s;
        phoneOut = out;
        EGL14.eglMakeCurrent(eglDisplay, phoneOut, phoneOut, eglContext);
        clientSized = true;
        clientCaps(hz, 0);
        cover.snap(1);                                      // hide the apps resizing (dpi, layout)
        coverHoldUntilMs = SystemClock.uptimeMillis() + 700;
        width = w & ~7;
        height = h & ~7;
        dpi = newDpi;
        d = dpi / 160f;
        if (going) layout(); else go();
        System.out.println("[dash] on the phone's screen " + width + "x" + height + " @" + dpi + " dpi, " + fps + " fps");
        render();
    }

    private void leavePhone() {
        if (phoneOut == EGL14.EGL_NO_SURFACE) return;
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, eglContext);
        EGL14.eglDestroySurface(eglDisplay, phoneOut);
        phoneOut = EGL14.EGL_NO_SURFACE;
        phoneSurface.release();
        phoneSurface = null;
        pointers.clear();
        target = T_NONE;
        if (encoding) EGL14.eglMakeCurrent(eglDisplay, surfaces[0], surfaces[0], eglContext);
        System.out.println("[dash] off the phone's screen (the apps keep running)");
    }

    // ---- EGL / GL ------------------------------------------------------------------------------

    private void initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        EGL14.eglInitialize(eglDisplay, v, 0, v, 1);
        int[] attrs = {
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142 /* EGL_RECORDABLE_ANDROID: the surface feeds a video encoder */, 1,
            EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] n = new int[1];
        EGL14.eglChooseConfig(eglDisplay, attrs, 0, configs, 0, 1, n, 0);
        if (n[0] <= 0) throw new IllegalStateException("no EGL config");
        eglConfig = configs[0];
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
    }

    private static final String VS = "attribute vec2 aPos; attribute vec2 aTex; uniform mat4 uTexM; varying vec2 vTex;"
            + "void main() { gl_Position = vec4(aPos, 0.0, 1.0); vTex = (uTexM * vec4(aTex, 0.0, 1.0)).xy; }";
    private static final String FS_OES = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float; uniform samplerExternalOES s; varying vec2 vTex;"
            + "void main() { gl_FragColor = texture2D(s, vTex); }";
    private static final String FS_TEX = "precision mediump float; uniform sampler2D s; varying vec2 vTex;"
            + "void main() { gl_FragColor = texture2D(s, vTex); }";

    private void initGl() {
        progOes = com.genymobile.scrcpy.opengl.GLUtils.createProgram(VS, FS_OES);
        progTex = com.genymobile.scrcpy.opengl.GLUtils.createProgram(VS, FS_TEX);
        quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        uiTex = t[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uiTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};

    // a screen rect (px, top-left origin) → NDC; uv flipped for bitmaps (row 0 = top)
    private void drawQuad(int prog, int target, int tex, Rect r, float[] texM, boolean bitmap) {
        float x0 = 2f * r.left / width - 1, x1 = 2f * r.right / width - 1;
        float yb = 1 - 2f * r.bottom / height, yt = 1 - 2f * r.top / height;
        float vb = bitmap ? 1 : 0, vt = bitmap ? 0 : 1;
        quad.clear();
        quad.put(new float[] {x0, yb, 0, vb, x1, yb, 1, vb, x0, yt, 0, vt, x1, yt, 1, vt}).position(0);
        GLES20.glUseProgram(prog);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos"), aTex = GLES20.glGetAttribLocation(prog, "aTex");
        quad.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(aPos);
        quad.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexM"), 1, false, texM, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(target, tex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "s"), 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    // ---- encoder ----------------------------------------------------------------------------

    // One encoder per band: a client whose decoder is smaller than its screen asks for N horizontal
    // stripes (msg 31), each its own stream of width × height/N; every frame is drawn once per band
    // with that band's offset, so the picture is the same, only cut. Packets carry their band in
    // bits 58–60 of the header, session packets the band and count in their flags (0 / 1 = as before).
    private int bands = 1;
    // HEVC: the client asks with bit 0x10 of msg 31's bands byte (same detail at a lower bitrate; a
    // head unit's HEVC decoder is often a stronger block than its H.264 one: RK3326 measured 130 vs 90 fps at 1080p)
    private boolean hevc, encodedHevc;
    private MediaCodec[] codecs = new MediaCodec[0];
    private EGLSurface[] surfaces = new EGLSurface[0];
    private Thread[] drains = new Thread[0];

    private int bandHeight() { return (height / bands) & ~7; }

    // live numbers, one line a second while anything happens: touch moves in, app frames in,
    // frames composed (and the slowest compose), frames encoded per band (and the slowest drain)
    private final java.util.concurrent.atomic.AtomicIntegerArray stat = new java.util.concurrent.atomic.AtomicIntegerArray(8);
    private static final int S_MOVES = 0, S_APP = 1, S_RENDER = 2, S_RENDER_MAX = 3, S_ENC0 = 4, S_ENC1 = 5, S_ENC_MAX = 6, S_MOVE_SLOTS = 7;
    private long lastMoveSlot = -1;   // ⚗ 10-26: 16.67 ms slots that got at least one touch move, as it ARRIVES (reader thread)

    private void statMax(int i, int v) { int o; while (v > (o = stat.get(i)) && !stat.compareAndSet(i, o, v)) { } }

    // The keyboard's state from the input method service (mCurDisplayId, mInputShown): read only
    // for 10 s after a tap on an app and while it is up (a dump costs system_server ~0.1 s).
    private void watchIme() {
        Thread t = new Thread(() -> {
            while (true) {
                SystemClock.sleep(300);
                if (typing == null && SystemClock.uptimeMillis() > imeWatchUntil) continue;
                int displayId = -1;
                boolean shown = false, gotShown = false;
                try {
                    Process pr = Runtime.getRuntime().exec(new String[] {"dumpsys", "input_method"});
                    java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(pr.getInputStream()));
                    for (String line; (line = r.readLine()) != null; ) {
                        line = line.trim();
                        if (line.startsWith("mCurDisplayId=")) displayId = Integer.parseInt(line.substring(14));
                        else if (line.startsWith("mInputShown=")) { shown = line.endsWith("true"); gotShown = true; break; }
                    }
                    pr.destroy();
                } catch (Exception e) {
                    continue;
                }
                if (!gotShown) continue;
                int id = displayId;
                boolean up = shown;
                gl.post(() -> onIme(id, up));
            }
        }, "dash-ime");
        t.setDaemon(true);
        t.start();
    }

    private void onIme(int displayId, boolean shown) {
        long now = SystemClock.uptimeMillis();
        Pane on = null;
        for (Pane p : panes) if (p.panel == null && !p.hidden && p.displayId == displayId) on = p;
        if (shown && typing == null && on != null) {
            boolean full = on.rect.width() >= width - Math.round(2 * GAP_DP * d) && on.rect.bottom >= height - Math.round(BAR_DP * d) - 1;
            if (full) return;                                 // already the whole screen
            typing = on;
            System.out.println("[dash] typing: " + (on.app == null ? on.pkg : on.app) + " full width");
            relayoutQuietly();
        } else if (typing != null) {
            if (shown && typing.displayId == displayId) { imeHiddenSince = 0; return; }
            if (imeHiddenSince == 0) { imeHiddenSince = now; return; }
            if (now - imeHiddenSince < 600) return;           // closed for a moment: back into its cell
            typing = null;
            imeHiddenSince = 0;
            System.out.println("[dash] typing done");
            relayoutQuietly();
        }
    }

    // a short plain dim over a re-layout (no logo)
    private void relayoutQuietly() {
        coverLogo = false;
        cover.snap(Math.max(cover.value, 0.7f));
        coverHoldUntilMs = SystemClock.uptimeMillis() + 250;
        layout();
        requestRender();
    }

    private void startStats() {
        Thread t = new Thread(() -> {
            while (true) {
                SystemClock.sleep(1000);
                int moves = stat.getAndSet(S_MOVES, 0), app = stat.getAndSet(S_APP, 0), r = stat.getAndSet(S_RENDER, 0);
                int rmax = stat.getAndSet(S_RENDER_MAX, 0), e0 = stat.getAndSet(S_ENC0, 0), e1 = stat.getAndSet(S_ENC1, 0);
                int emax = stat.getAndSet(S_ENC_MAX, 0);
                if (moves + app + r == 0) continue;
                System.out.println("[stats] touch moves " + moves + " in " + stat.getAndSet(S_MOVE_SLOTS, 0) + "/60 slots · app frames " + app + " · composed " + r
                        + " (max " + rmax + " ms) · encoded " + e0 + (bands > 1 ? "/" + e1 : "") + " (encode max " + emax + " ms)");
            }
        }, "dash-stats");
        t.setDaemon(true);
        t.start();
    }

    // what this encoder can take at most (its capabilities); used when nobody asked for less
    private static int maxBitrate(MediaCodec c, String mime) {
        int max = 50_000_000;
        try {
            max = c.getCodecInfo().getCapabilitiesForType(mime).getVideoCapabilities().getBitrateRange().getUpper();
        } catch (RuntimeException e) {
            System.out.println("[dash] encoder bitrate range: " + e);
        }
        System.out.println("[dash] bitrate: the encoder's max, " + max / 1000 + " kbit/s");
        return max;
    }

    private void startEncoder() throws IOException {
        int bh = bandHeight();
        codecs = new MediaCodec[bands];
        surfaces = new EGLSurface[bands];
        drains = new Thread[bands];
        encodedHevc = hevc;
        String mime = hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        for (int band = 0; band < bands; band++) {
            MediaCodec c = MediaCodec.createEncoderByType(mime);
            int bandRate = bitrate > 0 ? bitrate / bands : maxBitrate(c, mime);
            // all keys first; an encoder that refuses one of the extras is configured without them
            for (boolean extras : new boolean[] {true, false}) {
                MediaFormat f = MediaFormat.createVideoFormat(mime, width, bh);
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                f.setInteger(MediaFormat.KEY_BIT_RATE, bandRate);
                f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);
                if (extras) {
                    f.setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, 30);  // rolling refresh, no big key frames
                    f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    // more picture per bit: High profile (CABAC, 8x8) and VBR (motion frames may take more)
                    f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                    if (!hevc) {
                        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                        f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
                    }
                }
                f.setInteger(MediaFormat.KEY_PRIORITY, 0);
                f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);  // a still screen keeps refining
                try {
                    c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    if (!extras) System.out.println("[dash] encoder: without intra refresh / low latency");
                    break;
                } catch (RuntimeException e) {
                    if (!extras) throw e;
                    c.reset();
                }
            }
            Surface input = c.createInputSurface();
            surfaces[band] = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, input, new int[] {EGL14.EGL_NONE}, 0);
            c.start();
            codecs[band] = c;
            writeSession(band, bh);
        }
        EGL14.eglMakeCurrent(eglDisplay, surfaces[0], surfaces[0], eglContext);
        codec = codecs[0];
        eglSurface = surfaces[0];
        encoding = true;
        for (int band = 0; band < bands; band++) {
            MediaCodec c = codecs[band];
            int tag = band;
            drains[band] = new Thread(() -> {
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                try {
                    while (encoding) {
                        int i = c.dequeueOutputBuffer(bi, 100_000);
                        if (i < 0) continue;
                        if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            stat.incrementAndGet(tag == 0 ? S_ENC0 : S_ENC1);
                            statMax(S_ENC_MAX, (int) ((System.nanoTime() / 1000 - bi.presentationTimeUs) / 1000));
                        }
                        ByteBuffer b = c.getOutputBuffer(i);
                        synchronized (streamLock) {
                            if (encoding) writePacket(tag, b, bi);
                        }
                        c.releaseOutputBuffer(i, false);
                    }
                } catch (IOException e) {
                    System.out.println("[dash] client gone: " + e.getMessage());
                    System.exit(0);
                } catch (IllegalStateException e) {
                    // codec stopped for a resize
                }
            }, "dash-drain-" + band);
            drains[band].start();
        }
        System.out.println("[dash] encoder " + (hevc ? "HEVC " : "H.264 ") + width + "x" + height + " @" + dpi + " dpi" + (bands > 1 ? " in " + bands + " bands of " + width + "x" + bh : ""));
    }

    private final ByteBuffer header = ByteBuffer.allocate(12);

    private void writeSession(int band, int bh) throws IOException {
        synchronized (streamLock) {
            header.clear();
            header.putInt(0x80000000 | bands << 12 | band << 8 | 1).putInt(width).putInt(bh).flip();
            com.genymobile.scrcpy.util.IO.writeFully(videoFd, header);
        }
    }

    private void writePacket(int band, ByteBuffer data, MediaCodec.BufferInfo bi) throws IOException {
        boolean config = (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0, key = (bi.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        long head = config ? 1L << 62 : bi.presentationTimeUs | (key ? 1L << 61 : 0);
        if (config && !encodedHevc) {
            // SPS + PPS: say "no reordering" so decoders show every frame at once (SpsFix)
            byte[] raw = new byte[data.remaining()];
            data.get(raw);
            byte[] fixed = SpsFix.fix(raw);
            if (fixed.length != raw.length) System.out.println("[dash] SPS: no reordering (" + raw.length + " → " + fixed.length + " bytes)"
                    + (raw.length > 6 ? ", profile_idc " + (raw[5] & 0xff) + " level " + (raw[7] & 0xff) : ""));
            data = ByteBuffer.wrap(fixed);
        }
        header.clear();
        header.putLong(head | (long) band << 58).putInt(data.remaining()).flip();
        com.genymobile.scrcpy.util.IO.writeFully(videoFd, header);
        com.genymobile.scrcpy.util.IO.writeFully(videoFd, data);
    }

    private void stopEncoder() {
        encoding = false;
        for (Thread t : drains) { try { t.join(500); } catch (InterruptedException ignored) { } }
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, eglContext);
        for (EGLSurface es : surfaces) EGL14.eglDestroySurface(eglDisplay, es);
        eglSurface = EGL14.EGL_NO_SURFACE;
        for (MediaCodec c : codecs) {
            try { c.stop(); } catch (IllegalStateException ignored) { }
            c.release();
        }
    }

    // the client's real pixel size and density: rebuild the encoder, resize the hidden screens
    private void configure(int w, int h, int newDpi) {
        w &= ~7;
        h &= ~7;
        if (w < 320 || h < 200 || (w == width && h == height && newDpi == dpi) || !encoding) return;
        stopEncoder();
        cover.snap(1);                                      // hide the apps resizing (dpi, layout)
        coverHoldUntilMs = SystemClock.uptimeMillis() + 700;
        width = w;
        height = h;
        dpi = newDpi;
        d = dpi / 160f;
        try {
            startEncoder();
        } catch (IOException e) {
            e.printStackTrace();
            System.exit(1);
        }
        layout();
        render();
    }

    // the client's display refresh (fps) and its decoder's bitrate limit: frames are paced at that
    // rate (no frames it could never show), the encoder restarted at that bitrate
    private void clientCaps(int newFps, int kbps) {
        if (newFps > 0) { clientFps = newFps; fps = Math.min(designFps > 0 ? designFps : fps, newFps); }
        int b = kbps <= 0 ? bitrate : bitrate == 0 ? kbps * 1000 : Math.min(bitrate, kbps * 1000);
        System.out.println("[dash] client caps: " + fps + " fps, " + b / 1000 + " kbit/s, " + bands + " band(s)");
        if (b == bitrate && bands == codecs.length && hevc == encodedHevc || !encoding) { bitrate = b; return; }
        bitrate = b;
        stopEncoder();
        cover.snap(1);
        coverHoldUntilMs = SystemClock.uptimeMillis() + 500;
        try { startEncoder(); } catch (IOException e) { e.printStackTrace(); System.exit(1); }
        render();
    }

    // ---- panes ------------------------------------------------------------------------------

    private void createPane(Pane p, int index) throws Exception {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        p.tex = t[0];
        if (p.pkg.equals("ui.media") || p.pkg.equals("ui.home")) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, p.tex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            p.displayId = -1;
            MediaPanel.Host host = new MediaPanel.Host() {
                @Override public void post(Runnable r) { gl.post(r); }
                @Override public void changed() { if (floatSrc != null || player != null) redrawUi(); else requestRender(); }
                @Override public void openPlayer(MediaPanel m) { Dash.this.openPlayer(m); }
            };
            if (p.pkg.equals("ui.home")) {
                WidgetPanel wp = new WidgetPanel(host, mediaPkg, mediaLabel, token, bold, medium);
                boolean first = true;
                for (Pane o : panes) first &= !(o.panel instanceof WidgetPanel);
                if (first) wp.setLayoutListener(this::applyLayout);   // the first grid watches the design for Dash
                p.panel = wp;
            } else {
                p.panel = new MediaPanel(host, mediaPkg, mediaLabel, token, bold, medium);
            }
            System.out.println("[dash] pane " + index + ": our " + p.pkg.substring(3) + " panel");
            return;
        }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p.tex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        p.st = new SurfaceTexture(p.tex);
        p.st.setDefaultBufferSize(640, 480);
        // latched at once (gl thread, context current): the hidden screen gets its buffer back right away. Latched only at
        // render (paced 60), the queue sat full and SurfaceFlinger skipped compositions: phone panel off, Maps drew ~62
        // fps, Dash got ~42 (10-26, Pixel 7 Pro, virtual device)
        p.st.setOnFrameAvailableListener(st -> { p.st.updateTexImage(); stat.incrementAndGet(S_APP); requestRender(); }, gl);
        p.surface = new Surface(p.st);
        p.vd = ServiceManager.getDisplayManager().createNewVirtualDisplay("zero_dash-" + index, 640, 480, dpi, p.surface, VD_FLAGS);
        p.displayId = p.vd.getDisplay().getDisplayId();
        ServiceManager.getWindowManager().setDisplayImePolicy(p.displayId, 0);   // keyboard on the pane itself
        startApp(p.pkg, p.displayId, false);
        System.out.println("[dash] pane " + index + ": " + p.pkg + " on display " + p.displayId);
        keepAwake();
    }

    private android.os.PowerManager.WakeLock cpuLock;
    private boolean keepingAwake;

    // ⭐ 10-26 the SMOOTHNESS switch (phone app, design "fps": 60 | 120; default 60). 60: the phone sleeps, panel off — apps
    // tick from SurfaceFlinger's ~62.5 Hz screen-off timer, so 60 is the ceiling there. 120: KeepAwake (panel on but black,
    // locked) + the panel pinned at 120 (the wearer's peak/min come back when it ends, a killed Dash too) — measured on the
    // Pixel: Discord scrolled 78–114 fps reaching Dash. Never above what the client can show (msg 31: the 40 Hz unit = 40).
    private int designFps, clientFps;
    private boolean smooth120, awakeHook;

    private void applySmoothness(JSONObject l) {
        boolean want = l.optInt("fps", 60) >= 120;
        if (designFps != 0 && want == smooth120) return;
        smooth120 = want;
        designFps = want ? 120 : 60;
        fps = clientFps > 0 ? Math.min(designFps, clientFps) : designFps;
        System.out.println("[dash] smoothness " + designFps + " (" + fps + " fps sent)" + (want ? ": phone screen on, black, panel at 120" : ""));
        new Thread(() -> {
            com.genymobile.scrcpy.KeepAwake.stop();
            if (want) {
                restoreRefreshWhenGone();
                com.genymobile.scrcpy.KeepAwake.setPinnedRefreshRate(120);
            } else {
                com.genymobile.scrcpy.KeepAwake.setPinnedRefreshRate(0);
            }
            if (want || keepingAwake) {
                com.genymobile.scrcpy.KeepAwake.start();
                synchronized (Dash.this) {
                    if (!awakeHook) Runtime.getRuntime().addShutdownHook(new Thread(com.genymobile.scrcpy.KeepAwake::stop));
                    awakeHook = true;
                }
            }
        }, "dash-smoothness").start();
    }

    private void keepAwake() {
        if (keepingAwake || !awake) return;
        keepingAwake = true;
        System.out.println("[dash] keeping the phone awake, its panel dark");
        com.genymobile.scrcpy.KeepAwake.start();
        synchronized (this) {
            if (!awakeHook) Runtime.getRuntime().addShutdownHook(new Thread(com.genymobile.scrcpy.KeepAwake::stop));
            awakeHook = true;
        }
    }

    // the shell's app-streaming association (the glasses' too: one per phone is enough); made once if missing
    private static final java.util.regex.Pattern SHELL_ASSOC = java.util.regex.Pattern.compile(
            "mId=(\\d+), mUserId=0, mPackageName='com\\.android\\.shell'[^}]*mDeviceProfile='android\\.app\\.role\\.COMPANION_DEVICE_APP_STREAMING'");

    // the app's frame-rate throttle is lifted by Device.startApp itself on the virtual device (scrcpy patch, 10-26 — the
    // ~100 ms stalls with the phone asleep; zero_dash HANDOFF_2026-10-26 §10)
    private static void startApp(String pkg, int displayId, boolean forceStop) {
        Device.startApp(pkg, displayId, forceStop);
    }

    // KeepAwake puts the wearer's peak/min refresh back only on a normal exit; a killed bridge (signal) skipped it and left
    // the phone pinned at 120/120 (10-26). A detached watcher restores the values read here once Dash's process is gone.
    private static void restoreRefreshWhenGone() {
        StringBuilder restore = new StringBuilder();
        for (String key : new String[] {"peak_refresh_rate", "min_refresh_rate"}) {
            String v = "null";
            try {
                Process p = Runtime.getRuntime().exec(new String[] {"settings", "get", "system", key});
                String line = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream())).readLine();
                p.waitFor();
                if (line != null) v = line.trim();
            } catch (Exception e) {
                System.out.println("[dash] refresh setting " + key + ": " + e);
                return;
            }
            restore.append(v.equals("null") ? "settings delete system " + key + "; " : "settings put system " + key + " " + v + "; ");
        }
        int me = android.os.Process.myPid();
        try {
            Runtime.getRuntime().exec(new String[] {"sh", "-c", "nohup sh -c 'while [ -d /proc/" + me + " ]; do sleep 2; done; "
                    + restore + "' >/dev/null 2>&1 &"});
            System.out.println("[dash] refresh settings restored when Dash ends: " + restore);
        } catch (Exception e) {
            System.out.println("[dash] refresh watcher: " + e);
        }
    }

    private static int findAssociation() {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Process p = Runtime.getRuntime().exec(new String[] {"cmd", "companiondevice", "list", "0"});
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor();
                java.util.regex.Matcher m = SHELL_ASSOC.matcher(out);
                if (m.find()) return Integer.parseInt(m.group(1));
                if (attempt > 0) break;
                System.out.println("[dash] no app-streaming association yet: making one");
                Runtime.getRuntime().exec(new String[] {"cmd", "companiondevice", "associate", "0", "com.android.shell",
                        "02:5a:65:72:6f:01", "android.app.role.COMPANION_DEVICE_APP_STREAMING"}).waitFor();
            } catch (Exception e) {
                System.out.println("[dash] association: " + e);
                break;
            }
        }
        return 0;
    }

    // panes side by side above the bar, shared by weight, with the design's gaps
    // The phone app's design (Layout.java in phone_app): columns side by side by weight, each
    // split into 1 or 2 cells; each cell = a pane (an app's hidden screen, our widgets, our music
    // player) or empty. Before the app answers: the panes of --panes side by side.
    private JSONArray columns;
    private String orientation = "columns";
    private final List<Object[]> plan = new ArrayList<>();       // {Pane or null, column, cell}
    private final List<Rect> emptyCells = new ArrayList<>();

    private void layout() {
        int gap = Math.round(GAP_DP * d), bar = Math.round(BAR_DP * d), top = gap, bottom = height - bar;
        emptyCells.clear();
        cells.clear();
        if (cardPlan != null) {
            layoutCards(gap, top, bottom);
        } else if (columns == null) {
            float total = 0;
            for (Pane p : panes) total += p.weight;
            int avail = width - gap * (panes.size() + 1), x = gap;
            for (int i = 0; i < panes.size(); i++) {
                Pane p = panes.get(i);
                int w = i == panes.size() - 1 ? width - gap - x : Math.round(avail * p.weight / total);
                place(p, new Rect(x, top, x + w, bottom));
                x += w + gap;
            }
        } else {
            // groups along the main axis (columns: x, rows: y) by weight, their cells across it by weight
            for (Pane p : panes) { p.hidden = true; p.rect.setEmpty(); }
            boolean rows = orientation.equals("rows");
            int main0 = rows ? top : gap, main1 = rows ? bottom : width - gap, cross0 = rows ? gap : top, cross1 = rows ? width - gap : bottom;
            // ONE tile grid for the whole screen (the widgets' ~116 dp tiles, stretched to fill): every
            // group and every cell gets a whole number of tiles, so apps line up with the widgets
            float unit = WidgetPanel.UNIT_DP * d;
            int nMain = Math.max(columns.length(), (int) ((main1 - main0 + gap) / (unit + gap)));
            int nCross = Math.max(2, (int) ((cross1 - cross0 + gap) / (unit + gap)));
            float pitchMain = (main1 - main0 + gap) / (float) nMain, pitchCross = (cross1 - cross0 + gap) / (float) nCross;
            reportScreenGrid(rows ? nCross : nMain, rows ? nMain : nCross);
            double[] gw = new double[columns.length()];
            for (int i = 0; i < gw.length; i++) gw[i] = columns.optJSONObject(i).optDouble("weight", 1);
            int[] gn = tiles(gw, nMain);
            int gStart = 0;
            for (int i = 0; i < columns.length(); i++) {
                JSONObject g = columns.optJSONObject(i);
                int at = main0 + Math.round(gStart * pitchMain), len = main0 + Math.round((gStart + gn[i]) * pitchMain) - gap - at;
                gStart += gn[i];
                JSONArray cells = g.optJSONArray("cells");
                double[] cw = new double[cells.length()];
                for (int j = 0; j < cw.length; j++) cw[j] = cells.optJSONObject(j).optDouble("weight", 1);
                int[] cn = tiles(cw, nCross);
                int cStart = 0;
                for (int j = 0; j < cells.length(); j++) {
                    int cat = cross0 + Math.round(cStart * pitchCross), clen = cross0 + Math.round((cStart + cn[j]) * pitchCross) - gap - cat;
                    cStart += cn[j];
                    Rect r = rows ? new Rect(cat, at, cat + clen, at + len) : new Rect(at, cat, at + len, cat + clen);
                    for (Object[] e : plan) {
                        if ((int) e[1] != i || (int) e[2] != j) continue;
                        if (e[0] == null) emptyCells.add(r); else place((Pane) e[0], r);
                        this.cells.add(new Object[] {r, i, j, e[0]});
                    }
                }
            }
        }
        if (typing != null && !typing.hidden) {
            for (Pane p : panes) if (p != typing) { p.hidden = true; p.rect.setEmpty(); }
            emptyCells.clear();
            place(typing, new Rect(gap, top, width - gap, bottom));
        } else {
            typing = null;
        }
        for (Pane p : panes) if (p.panel instanceof WidgetPanel) ((WidgetPanel) p.panel).setScreen(width, height);
        if (player != null) placePlayer(player);              // the open player follows its space
        ui = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        redrawUi();
    }

    private void place(Pane p, Rect r) {
        p.hidden = false;
        p.rect.set(r);
        if (p.panel != null) { p.panel.resize(r.width(), r.height(), d); return; }
        p.st.setDefaultBufferSize(r.width(), r.height());
        p.vd.resize(r.width(), r.height(), dpi);
    }

    // ---- our UI (Canvas → texture) -----------------------------------------------------------

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // Apps get the system fonts from zygote; a bare app_process has none, not even a default
    // typeface (drawing text aborts natively). Typeface.loadPreinstalledSystemFontMap() reads
    // /system/etc/font_fallback.xml, which SELinux hides from uid shell, so it builds an empty
    // map. Same steps from the legacy /system/etc/fonts.xml, which shell can read.
    private static void loadSystemFonts() {
        try {
            Class<?> sf = Class.forName("android.graphics.fonts.SystemFonts");
            Object config = method(sf, "getSystemPreinstalledFontConfigFromLegacyXml", 0).invoke(null);
            Object fallback = method(sf, "buildSystemFallback", 1).invoke(null, config);
            Object typefaces = method(sf, "buildSystemTypefaces", 2).invoke(null, config, fallback);
            java.lang.reflect.Method set = Typeface.class.getDeclaredMethod("setSystemFontMap", Map.class);
            set.setAccessible(true);
            set.invoke(null, typefaces);
        } catch (Throwable t) {
            System.out.println("[dash] system fonts not loaded: " + (t.getCause() != null ? t.getCause() : t));
        }
    }

    private static java.lang.reflect.Method method(Class<?> c, String name, int params) throws NoSuchMethodException {
        for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == params) { m.setAccessible(true); return m; }
        }
        throw new NoSuchMethodException(c.getName() + "." + name);
    }

    // The design's typeface, Manrope (variable, OFL; server/fonts/, pushed by the bridge), at the
    // weights the design uses; the system's variable Roboto when it is not there.
    private static final String MANROPE = "/data/local/tmp/zero_dash-Manrope.ttf";
    private static Typeface bold, medium;

    private static Typeface font(int weight) {
        try {
            java.io.File file = new java.io.File(MANROPE);
            if (!file.canRead()) file = new java.io.File("/system/fonts/Roboto-Regular.ttf");
            // CustomFallbackBuilder: only this family, no system fallback needed for Latin text
            android.graphics.fonts.Font f = new android.graphics.fonts.Font.Builder(file)
                    .setWeight(weight).setFontVariationSettings("'wght' " + weight).build();
            return new Typeface.CustomFallbackBuilder(new android.graphics.fonts.FontFamily.Builder(f).build()).build();
        } catch (Throwable t) {
            System.out.println("[dash] font " + weight + " failed: " + t);
            return null;                   // Paint's built-in default
        }
    }

    private void redrawUi() {
        if (ui == null) return;                             // before the first layout
        Canvas c = new Canvas(ui);
        c.drawColor(0, PorterDuff.Mode.CLEAR);
        // the background everywhere, with rounded holes where the panes show through
        c.drawColor(BG);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
        float r = PANE_RADIUS_DP * d;
        for (Pane p : panes) if (!p.hidden) c.drawRoundRect(new RectF(p.rect), r, r, paint);
        paint.setXfermode(null);
        for (Rect e : emptyCells) {
            Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
            dash.setStyle(Paint.Style.STROKE);
            dash.setStrokeWidth(2 * d);
            dash.setColor(0xFF3A414B);
            dash.setPathEffect(new android.graphics.DashPathEffect(new float[] {10 * d, 8 * d}, 0));
            c.drawRoundRect(new RectF(e), r, r, dash);
            paint.setTextAlign(Paint.Align.CENTER);
            drawText(c, "Choose what goes here in the Zero Dash app", e.exactCenterX(), e.exactCenterY(), 15, medium, LABEL, e.width() - 24 * d);
            paint.setTextAlign(Paint.Align.LEFT);
        }

        float bar = BAR_DP * d, barTop = height - bar;
        floatHits.clear();
        floatRect.setEmpty();
        floatSrc = floatingSource();
        Pane map = null;
        for (Pane p : panes) if (!p.hidden && p.panel == null && map == null) map = p;
        if (floatSrc != null && map != null && typing == null && floatSrc.now().has("title")) drawFloating(c, map.rect, floatMo.value);
        else floatSrc = null;
        drawerHits.clear();
        float t = drawerMo.value;
        if (t > 0) drawDrawer(c, barTop, t);                // under the bar: its button stays visible
        if (player != null && playerMo.value > 0) drawPlayer(c, playerMo.value);
        else if (player != null && playerMo.target() == 0) player = null;
        // drawer button (the bar's only button): grey → amber with the drawer
        drawerButton.set(12 * d, barTop + 6 * d, 76 * d, barTop + 50 * d);
        paint.setColor(blend(SURFACE2, ACCENT, t));
        c.drawRoundRect(drawerButton, 12 * d, 12 * d, paint);
        paint.setColor(blend(TEXT, BG, t));
        float cx = drawerButton.centerX(), cy = drawerButton.centerY(), s = 7 * d, g = 2 * d;
        for (int i = 0; i < 4; i++) {
            float x = cx + (i % 2 == 0 ? -s - g / 2 : g / 2), y = cy + (i < 2 ? -s - g / 2 : g / 2);
            c.drawRoundRect(x, y, x + s, y + s, 2 * d, 2 * d, paint);
        }
        // on the phone's own screen: the app's icon next to it, back to the controls page
        homeButton.setEmpty();
        if (phoneOut != EGL14.EGL_NO_SURFACE) {
            homeButton.set(drawerButton.right + 8 * d, drawerButton.top, drawerButton.right + 72 * d, drawerButton.bottom);
            paint.setColor(SURFACE2);
            c.drawRoundRect(homeButton, 12 * d, 12 * d, paint);
            int px = Math.round(32 * d);
            if (homeIcon == null || homeIcon.getWidth() != px) {
                try {
                    android.content.pm.PackageManager pm = FakeContext.get().getPackageManager();
                    homeIcon = Apps.icon(pm, pm.getApplicationInfo("com.j4ckgrey.zerodash", 0), px);
                } catch (Exception ignored) { }
            }
            if (homeIcon != null) c.drawBitmap(homeIcon, homeButton.centerX() - px / 2f, homeButton.centerY() - px / 2f, null);
        }
        // clock + connection, passive text on the right
        paint.setTextAlign(Paint.Align.RIGHT);
        paint.setTypeface(bold);
        paint.setTextSize(20 * d);
        paint.setColor(TEXT);
        String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date());
        float right = width - 12 * d, base = barTop + bar / 2 + 7 * d;
        c.drawText(time, right, base, paint);
        float tw = paint.measureText(time);
        paint.setTypeface(medium);
        paint.setTextSize(15 * d);
        paint.setColor(MUTED);
        c.drawText(Build.MODEL, right - tw - 16 * d, base - 1 * d, paint);
        paint.setTextAlign(Paint.Align.LEFT);

        // press feedback: a light veil on what the finger is on
        if (pressed != null) {
            paint.setColor(0x26FFFFFF);
            c.drawRoundRect(pressed, 14 * d, 14 * d, paint);
        }
        // startup / resize cover: hides the apps settling into their new size and density
        if (cover.value > 0) {
            int a = Math.round(255 * cover.value);
            paint.setColor(BG);
            paint.setAlpha(a);
            c.drawRect(0, 0, width, height, paint);
        }
        if (cover.value == 0) coverLogo = true;
        if (cover.value > 0 && coverLogo) {
            int a = Math.round(255 * cover.value);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(bold);
            paint.setTextSize(30 * d);
            paint.setColor(TEXT);
            paint.setAlpha(a);
            c.drawText("zero_dash", width / 2f, height / 2f, paint);
            paint.setColor(ACCENT);
            paint.setAlpha(a);
            c.drawRoundRect(width / 2f - 24 * d, height / 2f + 18 * d, width / 2f + 24 * d, height / 2f + 22 * d, 2 * d, 2 * d, paint);
            paint.setTextAlign(Paint.Align.LEFT);
            paint.setAlpha(255);
        }

        uiDirty = true;
        requestRender();
    }

    private static int blend(int a, int b, float t) {
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF, br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        return 0xFF000000 | Math.round(ar + (br - ar) * t) << 16 | Math.round(ag + (bg - ag) * t) << 8 | Math.round(ab + (bb - ab) * t);
    }

    // t: 0 closed … 1 open. The panel rises out of the bar, the panes dim behind it.
    private void drawDrawer(Canvas c, float barTop, float t) {
        boolean header = !cells.isEmpty();                   // "Open in": the design's cells
        float headH = header ? 62 * d : 0;
        float panelH = Math.min(376 * d + headH, barTop - 40 * d), top = barTop - panelH, dy = (1 - t) * (panelH + 24 * d);
        drawerPanel.set(0, top, width, barTop);
        paint.setColor(0xFF000000);
        paint.setAlpha(Math.round(120 * t));
        c.drawRect(0, 0, width, barTop, paint);
        paint.setColor(SURFACE);
        paint.setAlpha(Math.round(255 * t));
        c.drawRect(0, barTop, width, height, paint);          // the bar joins the panel while it is open
        paint.setAlpha(255);
        c.save();
        c.clipRect(0, 0, width, barTop);
        c.translate(0, dy);
        paint.setColor(SURFACE);
        c.drawRoundRect(0, top, width, barTop + 22 * d, 22 * d, 22 * d, paint);
        paint.setColor(0xFF3A414B);
        c.drawRoundRect(width / 2f - 22 * d, top + 16 * d, width / 2f + 22 * d, top + 21 * d, 3 * d, 3 * d, paint);

        float pad = 22 * d, colGap = 18 * d, colW = (width - 2 * pad - 3 * colGap) / 4f;
        chipHits.clear();
        if (header) drawOpenIn(c, pad, top + 38 * d, dy);
        for (int gi = 0; gi < GROUPS.length; gi++) {
            float x = pad + gi * (colW + colGap), y = top + 50 * d + headH;
            paint.setTypeface(medium);
            paint.setTextSize(13 * d);
            paint.setColor(LABEL);
            c.drawText(GROUPS[gi][1], x + 6 * d, y, paint);
            y += 10 * d;
            for (Apps.CarApp a : apps) {
                if (!a.kind.equals(GROUPS[gi][0])) continue;
                if (y + 58 * d > barTop) break;
                RectF row = new RectF(x, y, x + colW, y + 58 * d);
                drawerHits.add(new Object[] {row, a});
                if (pressed != null && pressed.equals(row)) {
                    paint.setColor(0x26FFFFFF);
                    c.drawRoundRect(row, 14 * d, 14 * d, paint);
                }
                float ix = x + 8 * d, iy = y + 7 * d, is = 44 * d;
                if (a.icon != null) c.drawBitmap(a.icon, null, new RectF(ix, iy, ix + is, iy + is), paint);
                paint.setTypeface(medium);
                paint.setTextSize(17 * d);
                paint.setColor(TEXT);
                c.drawText(ellipsize(a.label, colW - 72 * d), ix + is + 12 * d, y + 35 * d, paint);
                y += 58 * d;
            }
        }
        c.restore();
    }

    // the drawer's first row: "Open in" + a chip per cell (the target amber), then our two panels
    private void drawOpenIn(Canvas c, float left, float y, float dy) {
        Object[] sel = targetCell();
        float h = 44 * d, x = left;
        paint.setTypeface(medium);
        paint.setTextSize(13 * d);
        paint.setColor(LABEL);
        c.drawText("OPEN IN", x + 6 * d, y + h / 2 + 5 * d, paint);
        x += paint.measureText("OPEN IN") + 22 * d;
        paint.setTextSize(16 * d);
        for (Object[] cell : cells) {
            String place = cellPlace(cell), name = cellName(cell);
            paint.setTypeface(bold);
            float pw = paint.measureText(place);
            paint.setTypeface(medium);
            String shown = ellipsize(name, 220 * d);
            float w = pw + paint.measureText(" · " + shown) + 36 * d;
            RectF r = new RectF(x, y, x + w, y + h);
            boolean on = cell == sel;
            paint.setColor(on ? ACCENT : SURFACE2);
            c.drawRoundRect(r, h / 2, h / 2, paint);
            paint.setTypeface(bold);
            paint.setColor(on ? BG : TEXT);
            c.drawText(place, x + 18 * d, y + h / 2 + 6 * d, paint);
            paint.setTypeface(medium);
            paint.setColor(on ? BG : MUTED);
            c.drawText(" · " + shown, x + 18 * d + pw, y + h / 2 + 6 * d, paint);
            chipHits.add(new Object[] {new RectF(r.left, r.top + dy, r.right, r.bottom + dy), new int[] {(int) cell[1], (int) cell[2]}});
            x += w + 10 * d;
        }
        // our panels, right-aligned: they go into the target cell like an app
        float right = width - left;
        String[][] ours = {{"media", "Music player"}, {"widgets", "Widgets"}};
        for (String[] o : ours) {
            paint.setTypeface(bold);
            float w = paint.measureText(o[1]) + 36 * d;
            RectF r = new RectF(right - w, y, right, y + h);
            if (r.left < x) break;                           // no room next to the chips
            paint.setColor(0xFF3A414B);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f * d);
            c.drawRoundRect(r, h / 2, h / 2, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(TEXT);
            c.drawText(o[1], r.left + 18 * d, y + h / 2 + 6 * d, paint);
            chipHits.add(new Object[] {new RectF(r.left, r.top + dy, r.right, r.bottom + dy), o[0]});
            right = r.left - 10 * d;
        }
    }

    // The phone's media notification, for the car. t: 1 = the card (top right of the map),
    // 0 = the bubble at its edge; in between the one shape morphs into the other.
    private void drawFloating(Canvas c, Rect pane, float t) {
        float w = 372 * d, cardH = 148 * d, br = 42 * d, m = 14 * d, side = floatSide.value, oy = floatY.value + dragDy;
        float cardLeft = Motion.lerp(pane.left + m, pane.right - m - w, side) + dragDx;
        RectF card = new RectF(cardLeft, pane.top + m + oy, cardLeft + w, pane.top + m + oy + cardH);
        float bcx = Motion.lerp(pane.left + m + br, pane.right - m - br, side) + dragDx, bcy = pane.top + 132 * d + br + oy;
        RectF bubble = new RectF(bcx - br, bcy - br, bcx + br, bcy + br);
        RectF box = new RectF(Motion.lerp(bubble.left, card.left, t), Motion.lerp(bubble.top, card.top, t),
                Motion.lerp(bubble.right, card.right, t), Motion.lerp(bubble.bottom, card.bottom, t));
        float radius = Motion.lerp(br, 18 * d, t);
        floatRect.set(box);
        paint.setColor(SURFACE);
        c.drawRoundRect(box, radius, radius, paint);
        c.save();
        Path clip = new Path();
        clip.addRoundRect(box, radius, radius, Path.Direction.CW);
        c.clipPath(clip);
        if (t > 0.5f) {
            c.saveLayerAlpha(box, Math.round(255 * (t - 0.5f) * 2));
            drawCard(c, card, t > 0.98f);
            c.restore();
        } else {
            c.saveLayerAlpha(box, Math.round(255 * (0.5f - t) * 2));
            drawBubble(c, bubble, t < 0.02f);
            c.restore();
        }
        c.restore();
    }

    private void drawBubble(Canvas c, RectF b, boolean live) {
        JSONObject now = floatSrc.now();
        boolean playing = now.optInt("state") == 3;
        long dur = now.optLong("duration"), pos = now.optLong("position");
        float progress = dur > 0 ? Math.min(1f, (float) pos / dur) : 0;
        Bitmap art = floatSrc.nowArt();
        float cx = b.centerX(), cy = b.centerY(), r = b.width() / 2;
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(5 * d);
        ring.setColor(0xFF2A3039);
        c.drawCircle(cx, cy, r - 4 * d, ring);
        ring.setColor(ACCENT);
        ring.setStrokeCap(Paint.Cap.ROUND);
        c.drawArc(new RectF(cx - r + 4 * d, cy - r + 4 * d, cx + r - 4 * d, cy + r - 4 * d), -90, 360 * progress, false, ring);
        RectF in = new RectF(cx - 31 * d, cy - 31 * d, cx + 31 * d, cy + 31 * d);
        if (art != null) { c.save(); Path p = new Path(); p.addOval(in, Path.Direction.CW); c.clipPath(p); c.drawBitmap(art, null, in, paint); c.restore(); }
        else { paint.setColor(0xFF3B2A55); c.drawOval(in, paint); }
        float bx = cx + r - 14 * d, by = cy + r - 14 * d;
        paint.setColor(ACCENT);
        c.drawCircle(bx, by, 16 * d, paint);
        glyph(c, bx, by, playing, 0.7f);
        if (live) floatHits.add(new Object[] {new RectF(b), (Runnable) () -> { floatMo.to(1); requestRender(); }});
    }

    private void drawCard(Canvas c, RectF card, boolean live) {
        JSONObject now = floatSrc.now();
        boolean playing = now.optInt("state") == 3;
        long dur = now.optLong("duration"), pos = now.optLong("position");
        float progress = dur > 0 ? Math.min(1f, (float) pos / dur) : 0;
        Bitmap art = floatSrc.nowArt();
        float p = 12 * d, x = card.left, y = card.top, w = card.width(), h = card.height();
        RectF a = new RectF(x + p, y + p, x + p + 64 * d, y + p + 64 * d);
        if (art != null) { c.save(); Path pa = new Path(); pa.addRoundRect(a, 10 * d, 10 * d, Path.Direction.CW); c.clipPath(pa); c.drawBitmap(art, null, a, paint); c.restore(); }
        else { paint.setColor(0xFF3B2A55); c.drawRoundRect(a, 10 * d, 10 * d, paint); }
        float tx = a.right + 12 * d, tw = x + w - p - tx;
        drawText(c, now.optString("label", "").toUpperCase(Locale.ROOT), tx, a.top + 12 * d, 12, medium, LABEL, tw);
        drawText(c, now.optString("title"), tx, a.top + 36 * d, 17, bold, TEXT, tw);
        drawText(c, now.optString("artist"), tx, a.top + 56 * d, 14, medium, MUTED, tw);
        float by = a.bottom + 10 * d;
        paint.setColor(0xFF2A3039);
        c.drawRoundRect(x + p, by, x + w - p, by + 4 * d, 2 * d, 2 * d, paint);
        paint.setColor(ACCENT);
        c.drawRoundRect(x + p, by, x + p + (w - 2 * p) * progress, by + 4 * d, 2 * d, 2 * d, paint);
        float bh = 52 * d, top = y + h - p - bh + 4 * d;
        RectF prev = new RectF(x + p, top, x + p + 56 * d, top + bh);
        RectF play = new RectF(prev.right + 12 * d, top, prev.right + 12 * d + 120 * d, top + bh);
        RectF next = new RectF(play.right + 12 * d, top, play.right + 12 * d + 56 * d, top + bh);
        RectF shrink = new RectF(x + w - p - 56 * d, top, x + w - p, top + bh);
        paint.setColor(SURFACE2);
        c.drawRoundRect(prev, 14 * d, 14 * d, paint);
        c.drawRoundRect(next, 14 * d, 14 * d, paint);
        paint.setColor(ACCENT);
        c.drawRoundRect(play, 14 * d, 14 * d, paint);
        glyph(c, play.centerX(), play.centerY(), playing, 1);
        paint.setColor(TEXT);
        float cy = prev.centerY();
        c.drawRect(prev.centerX() - 9 * d, cy - 9 * d, prev.centerX() - 6 * d, cy + 9 * d, paint);
        tri(c, prev.centerX() + 8 * d, cy, 14 * d, false);
        tri(c, next.centerX() - 8 * d, cy, 14 * d, true);
        c.drawRect(next.centerX() + 6 * d, cy - 9 * d, next.centerX() + 9 * d, cy + 9 * d, paint);
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setColor(MUTED);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(2.2f * d);
        line.setStrokeCap(Paint.Cap.ROUND);
        float sx = shrink.centerX(), sy = shrink.centerY(), k = 7 * d;    // ↗↙ arrows: shrink
        c.drawLine(sx + 2 * d, sy - 2 * d, sx + k, sy - k, line);
        c.drawLine(sx - 2 * d, sy + 2 * d, sx - k, sy + k, line);
        c.drawLine(sx + 2 * d, sy - 2 * d, sx + 2 * d, sy - k + 1 * d, line);
        c.drawLine(sx + 2 * d, sy - 2 * d, sx + k - 1 * d, sy - 2 * d, line);
        c.drawLine(sx - 2 * d, sy + 2 * d, sx - 2 * d, sy + k - 1 * d, line);
        c.drawLine(sx - 2 * d, sy + 2 * d, sx - k + 1 * d, sy + 2 * d, line);
        if (!live) return;
        floatHits.add(new Object[] {prev, (Runnable) () -> floatSrc.control("prev")});
        floatHits.add(new Object[] {play, (Runnable) () -> floatSrc.control(playing ? "pause" : "play")});
        floatHits.add(new Object[] {next, (Runnable) () -> floatSrc.control("next")});
        floatHits.add(new Object[] {shrink, (Runnable) () -> { floatMo.to(0); requestRender(); }});
        floatHits.add(new Object[] {new RectF(card), (Runnable) () -> openPlayer(floatSrc)});   // the rest: full player
    }

    // ---- the full Now playing screen ------------------------------------------------------------

    private void openPlayer(MediaPanel m) {
        if (m == null) return;
        player = m;
        placePlayer(m);
        playerMo.to(1);
        drawerOpen = false;
        drawerMo.to(0);
        tickPlayer();
        redrawUi();
    }

    private void closePlayer() {
        playerMo.to(0);
        seeking = false;
        seekFrac = -1;
        requestRender();
    }

    // the thumb moves with the song: a redraw twice a second while it is open
    private void tickPlayer() {
        gl.postDelayed(() -> {
            if (player == null) return;
            if (playerMo.target() > 0 && !seeking) redrawUi();
            if (playerMo.target() > 0) tickPlayer();
        }, 500);
    }

    private static String clock(long ms) {
        long s = Math.max(0, ms / 1000);
        return s / 60 + ":" + String.format(Locale.ROOT, "%02d", s % 60);
    }

    // where the player opens: the space its music lives in (a widgets grid, the music player), the
    // map's for the card
    private final Rect playerArea = new Rect();

    private void placePlayer(MediaPanel m) {
        playerArea.setEmpty();
        for (Pane p : panes) {
            if (p.hidden) continue;
            if (p.panel instanceof WidgetPanel && ((WidgetPanel) p.panel).media == m || p.panel == m) playerArea.set(p.rect);
        }
        if (playerArea.isEmpty()) for (Pane p : panes) if (!p.hidden && p.panel == null) { playerArea.set(p.rect); break; }
        if (playerArea.isEmpty()) playerArea.set(0, 0, width, height - Math.round(BAR_DP * d));
    }

    // In its own space, t: 0 closed … 1 open (rises inside the space). Tall spaces: art on top,
    // the rest below; wide ones: art left, the rest right.
    private void drawPlayer(Canvas c, float t) {
        MediaPanel m = player;
        JSONObject now = m.now();
        boolean playing = now.optInt("state") == 3;
        long dur = now.optLong("duration"), pos = seekFrac >= 0 ? (long) (seekFrac * dur) : m.positionNow();
        RectF area = new RectF(playerArea);
        float r = PANE_RADIUS_DP * d;
        c.save();
        Path clip = new Path();
        clip.addRoundRect(area, r, r, Path.Direction.CW);
        c.clipPath(clip);
        c.translate(0, (1 - t) * area.height());
        paint.setColor(SURFACE);
        c.drawRect(area, paint);
        playerHits.clear();
        float pad = 18 * d, L = area.left, T = area.top, W = area.width(), H = area.height();
        boolean wide = W > H * 1.3f;
        // ⌄ close (top left), Library (top right, when it came from a widgets grid)
        RectF close = new RectF(L + 12 * d, T + 12 * d, L + 60 * d, T + 60 * d);
        paint.setColor(SURFACE2);
        c.drawRoundRect(close, 14 * d, 14 * d, paint);
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setColor(TEXT);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(3 * d);
        line.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(close.centerX() - 10 * d, close.centerY() - 4 * d, close.centerX(), close.centerY() + 6 * d, line);
        c.drawLine(close.centerX() + 10 * d, close.centerY() - 4 * d, close.centerX(), close.centerY() + 6 * d, line);
        playerHits.add(new Object[] {close, (Runnable) this::closePlayer});
        WidgetPanel from = null;
        for (Pane p : panes) if (p.panel instanceof WidgetPanel && ((WidgetPanel) p.panel).media == m && !p.hidden) from = (WidgetPanel) p.panel;
        if (from != null) {
            paint.setTypeface(bold);
            paint.setTextSize(15 * d);
            float lw = paint.measureText("Library") + 32 * d;
            RectF lib = new RectF(L + W - 12 * d - lw, T + 12 * d, L + W - 12 * d, T + 60 * d);
            paint.setColor(SURFACE2);
            c.drawRoundRect(lib, 24 * d, 24 * d, paint);
            drawText(c, "Library", lib.left + 16 * d, lib.centerY() + 5 * d, 15, bold, TEXT, lw);
            WidgetPanel f = from;
            playerHits.add(new Object[] {lib, (Runnable) () -> { closePlayer(); f.openLibrary(); }});
        }
        // sizes from the space: the narrower, the smaller the type and the buttons
        float k = Math.max(0.75f, Math.min(1.3f, (wide ? W * 0.5f : W) / (420 * d)));
        float titleSp = 24 * k, artistSp = 16 * k, big = 80 * d * k, small = 58 * d * k, gapB = 24 * d * k;
        float infoH = (titleSp + artistSp + 12) * d + 26 * d + 34 * d + big + 28 * d;   // title, artist, bar, times, buttons
        RectF art;
        float x0, x1, y;
        if (wide) {
            float a = Math.min(H - 72 * d - pad, W * 0.42f);
            art = new RectF(L + pad + 8 * d, T + (H - a) / 2 + 20 * d, L + pad + 8 * d + a, T + (H + a) / 2 + 20 * d);
            x0 = art.right + 32 * d;
            x1 = L + W - pad - 8 * d;
            y = Math.max(T + 76 * d, art.centerY() - infoH / 2);
        } else {
            float a = Math.min(W - 2 * pad, H - 72 * d - infoH - 2 * pad);
            art = a < 72 * d ? null : new RectF(L + (W - a) / 2, T + 72 * d, L + (W + a) / 2, T + 72 * d + a);
            x0 = L + pad + 4 * d;
            x1 = L + W - pad - 4 * d;
            y = art == null ? T + 80 * d : art.bottom + 18 * d;
        }
        if (art != null) {
            Bitmap bmp = m.nowArt();
            if (bmp != null) {
                c.save();
                Path pa = new Path();
                pa.addRoundRect(art, 16 * d, 16 * d, Path.Direction.CW);
                c.clipPath(pa);
                c.drawBitmap(bmp, null, art, paint);
                c.restore();
            } else {
                paint.setColor(0xFF3B2A55);
                c.drawRoundRect(art, 16 * d, 16 * d, paint);
            }
        }
        float tw = x1 - x0;
        y += titleSp * d;
        drawText(c, now.has("title") ? now.optString("title") : "Nothing playing", x0, y, titleSp, bold, TEXT, tw);
        y += (artistSp + 10) * d;
        String sub = now.optString("artist");
        String src = now.optString("label", "");
        drawText(c, src.isEmpty() ? sub : sub.isEmpty() ? src : sub + " · " + src, x0, y, artistSp, medium, MUTED, tw);
        float by = y + 26 * d;
        seekTrack.set(x0, by - 3 * d, x1, by + 3 * d);
        float frac = dur > 0 ? Math.min(1f, (float) pos / dur) : 0;
        paint.setColor(0xFF2A3039);
        c.drawRoundRect(seekTrack, 3 * d, 3 * d, paint);
        paint.setColor(ACCENT);
        c.drawRoundRect(x0, seekTrack.top, x0 + tw * frac, seekTrack.bottom, 3 * d, 3 * d, paint);
        paint.setColor(TEXT);
        c.drawCircle(x0 + tw * frac, by, (seeking ? 14 : 10) * d, paint);
        drawText(c, clock(pos), x0, by + 30 * d, 14, medium, LABEL, tw / 2);
        paint.setTextAlign(Paint.Align.RIGHT);
        drawText(c, dur > 0 ? "-" + clock(dur - pos) : "", x1, by + 30 * d, 14, medium, LABEL, tw / 2);
        paint.setTextAlign(Paint.Align.LEFT);
        float ccx = (x0 + x1) / 2, ccy = by + 34 * d + 14 * d + big / 2;
        RectF play = new RectF(ccx - big / 2, ccy - big / 2, ccx + big / 2, ccy + big / 2);
        RectF prev = new RectF(play.left - gapB - small, ccy - small / 2, play.left - gapB, ccy + small / 2);
        RectF next = new RectF(play.right + gapB, ccy - small / 2, play.right + gapB + small, ccy + small / 2);
        paint.setColor(ACCENT);
        c.drawOval(play, paint);
        glyph(c, ccx, ccy, playing, 1.6f * k);
        paint.setColor(SURFACE2);
        c.drawOval(prev, paint);
        c.drawOval(next, paint);
        paint.setColor(TEXT);
        float g = 10 * d * k;
        c.drawRect(prev.centerX() - g - 3 * d, ccy - g, prev.centerX() - g, ccy + g, paint);
        tri(c, prev.centerX() + g, ccy, 1.6f * g, false);
        tri(c, next.centerX() - g, ccy, 1.6f * g, true);
        c.drawRect(next.centerX() + g, ccy - g, next.centerX() + g + 3 * d, ccy + g, paint);
        playerHits.add(new Object[] {play, (Runnable) () -> m.control(playing ? "pause" : "play")});
        playerHits.add(new Object[] {prev, (Runnable) () -> m.control("prev")});
        playerHits.add(new Object[] {next, (Runnable) () -> m.control("next")});
        c.restore();
    }

    // a finger on the open player: the seekbar (drag), else its buttons (tap)
    private void playerTouch(int action, float x, float y) {
        float grab = 28 * d;
        if (action == MotionEvent.ACTION_DOWN) {
            seeking = player != null && player.now().optLong("duration") > 0 && x >= seekTrack.left - grab && x <= seekTrack.right + grab
                    && Math.abs(y - seekTrack.centerY()) < grab;
        }
        if (seeking) {
            seekFrac = Math.max(0, Math.min(1, (x - seekTrack.left) / seekTrack.width()));
            if (action == MotionEvent.ACTION_UP) {
                player.seek((long) (seekFrac * player.now().optLong("duration")));
                seeking = false;
                seekFrac = -1;
            }
            redrawUi();
            return;
        }
        if (action != MotionEvent.ACTION_UP || Math.hypot(x - downX, y - downY) > 24 * d) return;
        for (Object[] hit : playerHits) if (((RectF) hit[0]).contains(x, y)) { ((Runnable) hit[1]).run(); break; }
        redrawUi();
    }

    private void glyph(Canvas c, float cx, float cy, boolean playing, float k) {
        paint.setColor(BG);
        if (playing) {
            c.drawRect(cx - 8 * d * k, cy - 10 * d * k, cx - 3 * d * k, cy + 10 * d * k, paint);
            c.drawRect(cx + 3 * d * k, cy - 10 * d * k, cx + 8 * d * k, cy + 10 * d * k, paint);
        } else {
            tri(c, cx - 6 * d * k, cy, 16 * d * k, true);
        }
    }

    private void tri(Canvas c, float x, float cy, float size, boolean right) {
        Path p = new Path();
        float dx = right ? size : -size;
        p.moveTo(x, cy - size * 0.6f);
        p.lineTo(x + dx, cy);
        p.lineTo(x, cy + size * 0.6f);
        p.close();
        c.drawPath(p, paint);
    }

    private void drawText(Canvas c, String s, float x, float y, float sizeDp, Typeface tf, int color, float max) {
        if (s == null || s.isEmpty()) return;
        paint.setTypeface(tf);
        paint.setTextSize(sizeDp * d);
        paint.setColor(color);
        c.drawText(ellipsize(s, max), x, y, paint);
    }

    private String ellipsize(String s, float max) {
        if (paint.measureText(s) <= max) return s;
        while (s.length() > 1 && paint.measureText(s + "…") > max) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    private void scheduleClock() {
        long now = System.currentTimeMillis();
        gl.postDelayed(() -> { redrawUi(); scheduleClock(); }, 60_000 - now % 60_000 + 50);
    }

    // ---- render -----------------------------------------------------------------------------

    private void requestRender() {
        if (renderPosted || !showing()) return;
        renderPosted = true;
        long frameNs = 1_000_000_000L / fps;
        long wait = Math.max(0, lastRenderNs + frameNs - System.nanoTime()) / 1_000_000;
        gl.postDelayed(this::render, wait);
    }

    private void render() {
        renderPosted = false;
        if (!showing()) return;
        lastRenderNs = System.nanoTime();
        stat.incrementAndGet(S_RENDER);
        float dt = lastTickNs == 0 ? 16 : Math.min(50, (lastRenderNs - lastTickNs) / 1e6f);
        lastTickNs = lastRenderNs;
        // the cover (startup 1, a layout change 0.85) lifts once its hold is over
        if (cover.target() > 0 && SystemClock.uptimeMillis() > coverHoldUntilMs) cover.to(0);
        boolean moving = false;
        if (cover.step(dt) | drawerMo.step(dt) | playerMo.step(dt) | floatMo.step(dt) | floatSide.step(dt) | floatY.step(dt)) { moving = true; redrawUi(); }
        for (Pane p : panes) if (p.panel != null && p.panel.tick(dt)) moving = true;
        for (Pane p : panes) {
            if (p.panel != null) {
                if (p.panel.bitmap() != null && p.panel.takeDirty()) {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, p.tex);
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, p.panel.bitmap(), 0);
                }
                continue;
            }
            // latch every queued frame (the last one wins), so the app's queue never fills up
            for (; p.pending > 0; p.pending--) p.st.updateTexImage();
            p.st.getTransformMatrix(p.mtx);
        }
        if (uiDirty) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uiTex);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, ui, 0);
            uiDirty = false;
        }
        // the phone's own screen: one surface, the whole frame
        EGLSurface[] outs = phoneOut != EGL14.EGL_NO_SURFACE ? new EGLSurface[] {phoneOut} : surfaces;
        int bh = outs.length == 1 ? height : bandHeight();
        for (int band = 0; band < outs.length; band++) {
            // the whole frame, shifted so this band's rows land in its surface (GL's y goes up)
            if (outs.length > 1) EGL14.eglMakeCurrent(eglDisplay, outs[band], outs[band], eglContext);
            GLES20.glViewport(0, (band + 1) * bh - height, width, height);
            GLES20.glClearColor(Color.red(BG) / 255f, Color.green(BG) / 255f, Color.blue(BG) / 255f, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glDisable(GLES20.GL_BLEND);
            for (Pane p : panes) {
                if (p.hidden) continue;
                if (p.panel != null) drawQuad(progTex, GLES20.GL_TEXTURE_2D, p.tex, p.rect, IDENTITY, true);
                else drawQuad(progOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p.tex, p.rect, p.mtx, false);
            }
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);   // Bitmap pixels are premultiplied
            drawQuad(progTex, GLES20.GL_TEXTURE_2D, uiTex, new Rect(0, 0, width, height), IDENTITY, true);
            EGLExt.eglPresentationTimeANDROID(eglDisplay, outs[band], lastRenderNs);
            EGL14.eglSwapBuffers(eglDisplay, outs[band]);
        }
        statMax(S_RENDER_MAX, (int) ((System.nanoTime() - lastRenderNs) / 1_000_000));
        // something still moves, or the cover waits to fade: the next frame, at the full rate
        if (moving || cover.value > 0) requestRender();
    }

    // ---- input ------------------------------------------------------------------------------

    private void onControl(ControlMessage m) {
        switch (m.getType()) {
            case ControlMessage.TYPE_INJECT_TOUCH_EVENT:
                if (m.getAction() == MotionEvent.ACTION_MOVE) stat.incrementAndGet(S_MOVES);
                // the client's coordinates are for the screen size it knows (it may lag a resize)
                Point pt = m.getPosition().getPoint();
                com.genymobile.scrcpy.model.Size cs = m.getPosition().getScreenSize();
                float sx = cs.getWidth() > 0 ? (float) width / cs.getWidth() : 1, sy = cs.getHeight() > 0 ? (float) height / cs.getHeight() : 1;
                onTouch(m.getAction(), m.getPointerId(), pt.getX() * sx, pt.getY() * sy);
                break;
            case ControlMessage.TYPE_INJECT_KEYCODE:
                Device.injectKeyEvent(m.getAction(), m.getKeycode(), m.getRepeat(), m.getMetaState(),
                        panes.get(focused).displayId, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);
                break;
            case ControlMessage.TYPE_START_APP:
                startApp(m.getText(), panes.get(focused).displayId, false);
                break;
            case ControlMessage.TYPE_RESET_VIDEO:
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                if (encoding) for (MediaCodec c : codecs) c.setParameters(b);
                break;
            case ControlMessage.TYPE_RESIZE_DISPLAY_DPI:
                clientSized = true;
                configure(m.getWidth(), m.getHeight(), m.getDpi());
                if (cardPlan != null) layout();                 // same size as before: the grid is reported now
                break;
            case ControlMessage.TYPE_CLIENT_CAPS:
                hevc = (m.getBands() & 0x10) != 0;
                bands = Math.max(1, Math.min(4, m.getBands() & 0x0f));
                clientCaps(m.getFps(), m.getBitrateKbps());
                break;
            default:
                break;
        }
    }

    private void onTouch(int action, long id, float x, float y) {
        if (action == MotionEvent.ACTION_CANCEL) action = MotionEvent.ACTION_UP;
        if (action == MotionEvent.ACTION_DOWN && pointers.isEmpty()) {
            if (!drawerOpen && y < height - BAR_DP * d && !floatRect.contains(x, y)) {
                for (Object[] c : cells) if (((Rect) c[0]).contains((int) x, (int) y)) { selGroup = (int) c[1]; selCell = (int) c[2]; }
            }
            downX = x;
            downY = y;
            downTime = SystemClock.uptimeMillis() - touchLeadMs;
            targetPane = null;
            if (drawerOpen) target = T_DRAWER;
            else if (y >= height - BAR_DP * d) target = T_BAR;
            else if (player != null && playerMo.target() > 0 && playerArea.contains((int) x, (int) y)) target = T_PLAYER;
            else if (floatRect.contains(x, y)) target = T_FLOAT;
            else {
                target = T_NONE;
                for (int i = 0; i < panes.size(); i++) {
                    Pane p = panes.get(i);
                    if (!p.rect.contains((int) x, (int) y)) continue;
                    targetPane = p;
                    if (p.panel != null) target = T_PANEL;
                    else { target = T_PANE; focused = i; }    // keys + drawer apps go to the last touched APP pane
                }
            }
        }
        if (target == T_PLAYER) {
            playerTouch(action, x, y);
            return;
        }
        if (target == T_PANE) {
            if (action == MotionEvent.ACTION_UP) imeWatchUntil = SystemClock.uptimeMillis() + 10_000;   // a text field, maybe
            injectPane(action, id, x, y);
            return;
        }
        if (target == T_PANEL) {                             // one finger: scroll or tap
            if (action == MotionEvent.ACTION_DOWN) pointers.put(id, new float[] {x, y});
            if (pointers.keySet().iterator().hasNext() && pointers.keySet().iterator().next() == id) {
                targetPane.panel.touch(action, x - targetPane.rect.left, y - targetPane.rect.top);
            }
            if (action == MotionEvent.ACTION_UP) pointers.remove(id);
            return;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            pointers.put(id, new float[] {x, y});
            pressed = pressedAt(x, y);
            floatDragging = false;
            if (pressed != null) redrawUi();
        }
        if (target == T_FLOAT && action == MotionEvent.ACTION_MOVE) {
            if (!floatDragging && Math.hypot(x - downX, y - downY) > 16 * d) { floatDragging = true; pressed = null; }
            if (floatDragging) { dragDx = x - downX; dragDy = y - downY; redrawUi(); }
            return;
        }
        if (target == T_FLOAT && action == MotionEvent.ACTION_UP && floatDragging) {
            System.out.println("[dash] card: drag " + Math.round(x - downX) + "," + Math.round(y - downY) + " px");
            dropFloating();
            pointers.remove(id);
            return;
        }
        if (action != MotionEvent.ACTION_UP) return;
        pointers.remove(id);
        if (pressed != null) { pressed = null; redrawUi(); }
        if (!pointers.isEmpty() || Math.hypot(x - downX, y - downY) > 24 * d) {    // a tap, not a drag
            if (target == T_FLOAT) System.out.println("[dash] card: not a tap (fingers still down " + pointers.keySet() + ")");
            return;
        }
        if (target == T_FLOAT) {
            int which = -1;
            for (int i = 0; i < floatHits.size(); i++) if (((RectF) floatHits.get(i)[0]).contains(x, y)) { which = i; break; }
            System.out.println("[dash] card: tap " + Math.round(x) + "," + Math.round(y) + " → hit " + which + " of " + floatHits.size()
                    + " (card " + floatRect.toShortString() + ", t " + floatMo.value + ")");
            if (which >= 0) ((Runnable) floatHits.get(which)[1]).run();
        } else if (target == T_BAR && drawerButton.contains(x, y)) {
            if (player != null) closePlayer();
            drawerOpen = true;
            drawerMo.to(1);
            requestRender();
        } else if (target == T_BAR && homeButton.contains(x, y)) {
            tellPhone("home");
        } else if (target == T_DRAWER) {
            for (Object[] hit : chipHits) {
                if (!((RectF) hit[0]).contains(x, y)) continue;
                if (hit[1] instanceof int[]) {                   // "Open in": another cell, the drawer stays
                    selGroup = ((int[]) hit[1])[0];
                    selCell = ((int[]) hit[1])[1];
                    redrawUi();
                    return;
                }
                putInCell((String) hit[1], null);               // widgets / music player
                closeDrawer();
                return;
            }
            Apps.CarApp app = null;
            for (Object[] hit : drawerHits) if (((RectF) hit[0]).contains(x, y)) app = (Apps.CarApp) hit[1];
            if (app != null && targetCell() != null) {
                putInCell("app", app.pkg);
            } else if (app != null) {
                Pane target = panes.get(focused);
                if (target.hidden || target.panel != null) {
                    for (Pane p : panes) if (!p.hidden && p.panel == null) { target = p; break; }
                }
                if (!target.hidden && target.panel == null) {
                    target.app = app.pkg;
                    startApp(app.pkg, target.displayId, false);
                }
            }
            else if (drawerPanel.contains(x, y)) return;      // an empty spot in the panel: stay open
            closeDrawer();                                    // an app, the button or outside: close
        }
    }

    private void closeDrawer() {
        drawerOpen = false;
        drawerMo.to(0);
        requestRender();
    }

    // the drawer's target: the selected cell, else the cell of the app pane keys go to, else the first
    private Object[] targetCell() {
        if (cells.isEmpty()) return null;
        for (Object[] c : cells) if ((int) c[1] == selGroup && (int) c[2] == selCell) return c;
        for (Object[] c : cells) if (c[3] == panes.get(focused)) return c;
        return cells.get(0);
    }

    // put an app / the widgets / the music player into the target cell: the phone app saves it into
    // the design (swapping with where that content was) and hands back the new layout, applied here
    private void putInCell(String type, String pkg) {
        Object[] c = targetCell();
        if (c == null) return;
        int group = (int) c[1], cell = (int) c[2];
        String cardId = c.length > 4 ? (String) c[4] : null;
        selGroup = group;
        selCell = cell;
        new Thread(() -> {
            try {
                JSONObject content = new JSONObject().put("type", cardId != null && type.equals("widgets") ? "widget" : type);
                if (pkg != null) content.put("pkg", pkg);
                if (cardId != null && type.equals("widgets")) content.put("kind", "music");
                JSONObject req = cardId != null ? new JSONObject().put("op", "setcard").put("id", cardId).put("content", content)
                        : new JSONObject().put("op", "setcell").put("group", group).put("cell", cell).put("content", content);
                JSONObject l = link.call(req);
                gl.post(() -> applyLayout(l));
            } catch (Exception e) {
                System.out.println("[dash] setcell failed: " + e);
            }
        }, "dash-setcell").start();
    }

    // what a cell shows, for the drawer's chips
    private String cellName(Object[] c) {
        Pane p = (Pane) c[3];
        if (p == null) return "Empty";
        if (p.panel instanceof WidgetPanel) return "Widgets";
        if (p.panel != null) return "Music player";
        String pkg = p.app == null ? p.pkg : p.app;
        for (Apps.CarApp a : apps) if (a.pkg.equals(pkg)) return a.label;
        return pkg.substring(pkg.lastIndexOf('.') + 1);
    }

    // where a cell is: Left / Middle / Right (rows: Top / Middle / Bottom), split ones with their half
    private String cellPlace(Object[] c) {
        if (c.length > 4 && c[4] != null) {                   // a card: by where it sits
            Rect r = (Rect) c[0];
            String h = r.width() > width * 0.7f ? "" : r.centerX() < width / 3f ? "Left" : r.centerX() > width * 2 / 3f ? "Right" : "Middle";
            String v = r.height() > (height - BAR_DP * d) * 0.7f ? "" : r.centerY() < (height - BAR_DP * d) / 2 ? "top" : "bottom";
            String out = (h + " " + v).trim();
            return out.isEmpty() ? "Screen" : Character.toUpperCase(out.charAt(0)) + out.substring(1);
        }
        int group = (int) c[1], cell = (int) c[2], n = columns == null ? 1 : columns.length();
        boolean rows = orientation.equals("rows");
        String[] mains = rows ? new String[] {"Top", "Middle", "Bottom"} : new String[] {"Left", "Middle", "Right"};
        String main = n == 1 ? "" : n == 2 ? mains[group == 0 ? 0 : 2] : mains[Math.min(group, 2)];
        int split = columns == null ? 1 : columns.optJSONObject(group).optJSONArray("cells").length();
        String half = split < 2 ? "" : rows ? (cell == 0 ? "left" : "right") : (cell == 0 ? "top" : "bottom");
        String out = (main + " " + half).trim();
        return out.isEmpty() ? "Screen" : Character.toUpperCase(out.charAt(0)) + out.substring(1);
    }

    // let go: keep the widget where it is on screen, then ease it to the nearer side and inside the pane
    private void dropFloating() {
        floatDragging = false;
        Rect pane = panes.get(0).rect;
        float m = 14 * d, boxW = floatRect.width(), boxH = floatRect.height();
        float minLeft = pane.left + m, maxLeft = pane.right - m - boxW;
        float frac = maxLeft > minLeft ? (floatRect.left - minLeft) / (maxLeft - minLeft) : 1;
        floatSide.snap(frac);
        floatSide.to(floatRect.centerX() < pane.centerX() ? 0 : 1);
        float maxY = Math.max(0, pane.height() - boxH - 2 * m - (floatMo.value < 0.5f ? 118 * d : 0));
        floatY.snap(floatY.value + dragDy);
        floatY.to(Math.max(0, Math.min(maxY, floatY.value)));
        dragDx = dragDy = 0;
        requestRender();
    }

    // the floating card shows the music when no panel of ours is on screen (map only): from the
    // hidden widget panel's media, else the off-screen media source made for panel-less layouts
    // The design's "floating": "on" shows it always (also next to the widgets), "off" never.
    private String floating = "auto";

    private MediaPanel floatingSource() {
        if (floating.equals("off")) return null;
        MediaPanel fallback = nowSource;
        boolean panelOnScreen = false;
        for (Pane p : panes) {
            if (p.panel == null) continue;
            panelOnScreen |= !p.hidden;
            if (p.panel instanceof WidgetPanel) fallback = ((WidgetPanel) p.panel).media;
            else if (p.panel instanceof MediaPanel) fallback = (MediaPanel) p.panel;
        }
        return panelOnScreen && !floating.equals("on") ? null : fallback;
    }

    // The phone app changed the design: give every cell its pane — an app cell takes the hidden
    // screen already showing that app, else a free one (switched to the app), else a new one;
    // panes no cell wants are hidden but kept running. Then fade over the re-layout.
    private String lastColumns;
    private String[] musicDefault;                    // {pkg, label}: for players made later (canvasPane)

    // weights → whole tiles: each at least 1, all of them `n` together (largest remainders first)
    static int[] tiles(double[] w, int n) {
        int k = w.length;
        int[] out = new int[k];
        double total = 0;
        for (double x : w) total += Math.max(0.0001, x);
        int left = n;
        double[] rest = new double[k];
        for (int i = 0; i < k; i++) {
            double exact = Math.max(0.0001, w[i]) / total * n;
            out[i] = Math.max(1, (int) Math.floor(exact));
            rest[i] = exact - Math.floor(exact);
            left -= out[i];
        }
        while (left > 0) {                                   // hand out what is left: the biggest remainders
            int best = 0;
            for (int i = 1; i < k; i++) if (rest[i] > rest[best]) best = i;
            out[best]++;
            rest[best] = -1;
            left--;
        }
        while (left < 0) {                                   // the 1-minimums took too much: from the biggest
            int big = 0;
            for (int i = 1; i < k; i++) if (out[i] > out[big]) big = i;
            if (out[big] <= 1) break;
            out[big]--;
            left++;
        }
        return out;
    }

    // the screen's tile grid, for the phone's designer (its dividers snap to whole tiles)
    private String reportedGrid;

    // ⛔ 10-26: only once the client said its real size (msg 30) — the 1280x720 start size had made the phone rescale the
    // design twice (10x6 → 13x7 → the browser's 15x11; Today ended up 1x1)
    private boolean clientSized;

    private void reportScreenGrid(int cols, int rowsN) {
        if (!clientSized) return;
        String key = cols + "x" + rowsN;
        if (key.equals(reportedGrid)) return;
        reportedGrid = key;
        new Thread(() -> {
            try { link.call(new JSONObject().put("op", "setscreen").put("cols", cols).put("rows", rowsN)); }
            catch (Exception e) { reportedGrid = null; }
        }, "dash-setscreen").start();
    }

    private static String paneShape(JSONArray cols) {
        if (cols == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < cols.length(); i++) {
            JSONObject g = cols.optJSONObject(i);
            b.append('[').append(g.optDouble("weight", 1));
            JSONArray cells = g.optJSONArray("cells");
            for (int j = 0; cells != null && j < cells.length(); j++) {
                JSONObject c = cells.optJSONObject(j);
                b.append('|').append(c.optString("type")).append(':').append(c.optString("pkg")).append(':')
                        .append(c.optString("id")).append(':').append(c.optDouble("weight", 1));
            }
            b.append(']');
        }
        return b.toString();
    }

    private void applyLayout(JSONObject l) {
        applySmoothness(l);
        // the user's music app: every player of ours starts there (widgets, the music player, the card)
        JSONObject music = l.optJSONObject("music");
        if (music != null) {
            String mp = music.optString("pkg"), ml = music.optString("label", mp);
            if (nowSource != null) nowSource.setDefault(mp, ml);
            for (Pane p : panes) {
                if (p.panel instanceof WidgetPanel) ((WidgetPanel) p.panel).media.setDefault(mp, ml);
                else if (p.panel instanceof MediaPanel) ((MediaPanel) p.panel).setDefault(mp, ml);
            }
            musicDefault = new String[] {mp, ml};
        }
        if (l.has("cards")) { applyCards(l); return; }
        cardPlan = null;
        JSONArray cols = l.optJSONArray("columns");
        // what decides the panes: not the tiles inside a widgets cell (their grid redraws itself)
        String key = l.optString("orientation", "columns") + l.optString("floating", "auto") + paneShape(cols);
        if (cols == null || key.equals(lastColumns)) return;
        floating = l.optString("floating", "auto");
        lastColumns = key;
        columns = cols;
        orientation = l.optString("orientation", "columns");
        System.out.println("[dash] design: " + orientation + ", " + cols.length() + " group(s)");
        plan.clear();
        java.util.Set<Pane> taken = new java.util.HashSet<>();
        List<Object[]> appCells = new ArrayList<>();             // {column, cell, pkg}
        for (int i = 0; i < cols.length(); i++) {
            JSONArray cells = cols.optJSONObject(i).optJSONArray("cells");
            for (int j = 0; j < cells.length(); j++) {
                JSONObject cell = cells.optJSONObject(j);
                String type = cell.optString("type", "empty");
                Pane p = null;
                if (type.equals("app") && !cell.optString("pkg").isEmpty()) { appCells.add(new Object[] {i, j, cell.optString("pkg")}); continue; }
                if (type.equals("widgets")) {
                    p = canvasPane(WidgetPanel.class, taken);
                    if (p != null) ((WidgetPanel) p.panel).setCellId(cell.optString("id", null));
                }
                if (type.equals("media")) p = canvasPane(MediaPanel.class, taken);
                if (p != null) taken.add(p);
                plan.add(new Object[] {p, i, j});
            }
        }
        // apps: first the panes already showing them, then free ones, then new ones
        for (int pass = 0; pass < 3; pass++) {
            for (java.util.Iterator<Object[]> it = appCells.iterator(); it.hasNext(); ) {
                Object[] ac = it.next();
                String pkg = (String) ac[2];
                Pane got = null;
                for (Pane p : panes) {
                    if (p.panel != null || taken.contains(p)) continue;
                    String showing = p.app == null ? p.pkg : p.app;
                    if (pass == 0 ? showing.equals(pkg) : pass == 1) { got = p; break; }
                }
                if (pass == 2) {
                    got = new Pane(pkg, 1);
                    panes.add(got);
                    try { createPane(got, panes.size() - 1); } catch (Exception e) { e.printStackTrace(); panes.remove(got); got = null; }
                    if (got != null) got.app = pkg;
                } else if (got != null && pass == 1) {
                    got.app = pkg;                                // a free pane, another app
                    startApp(pkg, got.displayId, false);
                }
                if (got == null) continue;
                taken.add(got);
                plan.add(new Object[] {got, ac[0], ac[1]});
                it.remove();
            }
        }
        // keys and drawer apps go to an app pane on screen
        if (!taken.contains(panes.get(focused)) || panes.get(focused).panel != null) {
            for (int i = 0; i < panes.size(); i++) if (taken.contains(panes.get(i)) && panes.get(i).panel == null) { focused = i; break; }
        }
        cover.snap(Math.max(cover.value, 0.85f));
        coverHoldUntilMs = SystemClock.uptimeMillis() + 450;
        layout();
        requestRender();
    }

    // ---- the card design (phone app, 2026-10-26): apps, widgets and the player as cards on the tile grid

    private List<Object[]> cardPlan;                       // {Pane, col, row, w, h, card id} in the design's grid
    private int cardCols = 10, cardRows = 5;

    private void applyCards(JSONObject l) {
        JSONArray cards = l.optJSONArray("cards");
        JSONObject g = l.optJSONObject("grid");
        String key = l.optString("floating", "auto") + g + cards;
        if (cards == null || key.equals(lastColumns)) return;
        lastColumns = key;
        floating = l.optString("floating", "auto");
        cardCols = g == null ? 10 : g.optInt("cols", 10);
        cardRows = g == null ? 5 : g.optInt("rows", 5);
        System.out.println("[dash] design: " + cards.length() + " card(s) on " + cardCols + "x" + cardRows);
        List<Object[]> plan2 = new ArrayList<>();
        java.util.Set<Pane> taken = new java.util.HashSet<>();
        List<JSONObject> apps = new ArrayList<>();
        for (int i = 0; i < cards.length(); i++) {
            JSONObject c = cards.optJSONObject(i);
            String type = c.optString("type");
            if (type.equals("app")) { if (!c.optString("pkg").isEmpty()) apps.add(c); continue; }
            Pane p = null;
            if (type.equals("widget")) {
                p = canvasPane(WidgetPanel.class, taken);
                if (p != null) ((WidgetPanel) p.panel).setCellId(c.optString("id"));
            }
            if (type.equals("media")) p = canvasPane(MediaPanel.class, taken);
            if (p == null) continue;
            taken.add(p);
            plan2.add(new Object[] {p, c.optInt("col"), c.optInt("row"), c.optInt("w", 1), c.optInt("h", 1), c.optString("id")});
        }
        // apps: the pane already showing it, else a free one (switched), else a new one
        for (int pass = 0; pass < 3; pass++) {
            for (java.util.Iterator<JSONObject> it = apps.iterator(); it.hasNext(); ) {
                JSONObject c = it.next();
                String pkg = c.optString("pkg");
                Pane got = null;
                for (Pane p : panes) {
                    if (p.panel != null || taken.contains(p)) continue;
                    String showing = p.app == null ? p.pkg : p.app;
                    if (pass == 0 ? showing.equals(pkg) : pass == 1) { got = p; break; }
                }
                if (pass == 2) {
                    got = new Pane(pkg, 1);
                    panes.add(got);
                    try { createPane(got, panes.size() - 1); } catch (Exception e) { e.printStackTrace(); panes.remove(got); got = null; }
                    if (got != null) got.app = pkg;
                } else if (got != null && pass == 1) {
                    got.app = pkg;
                    startApp(pkg, got.displayId, false);
                }
                if (got == null) continue;
                taken.add(got);
                plan2.add(new Object[] {got, c.optInt("col"), c.optInt("row"), c.optInt("w", 1), c.optInt("h", 1), c.optString("id")});
                it.remove();
            }
        }
        cardPlan = plan2;
        if (!taken.contains(panes.get(focused)) || panes.get(focused).panel != null) {
            for (int i = 0; i < panes.size(); i++) if (taken.contains(panes.get(i)) && panes.get(i).panel == null) { focused = i; break; }
        }
        cover.snap(Math.max(cover.value, 0.85f));
        coverHoldUntilMs = SystemClock.uptimeMillis() + 450;
        layout();
        requestRender();
    }

    // the cards on the car's own tile grid (the design's grid scaled to it when they differ)
    private void layoutCards(int gap, int top, int bottom) {
        for (Pane p : panes) { p.hidden = true; p.rect.setEmpty(); }
        // SQUARE tiles (user, 10-26: "1×1 should be square"): the row count whose square tile (~105 dp)
        // leaves the least width over; the rest is an even margin left and right. This unit:
        // 1260 × 724 dp → 12 × 7 tiles of 95 dp, 11 dp over (10 × 5 stretched was 116 × 137).
        int x0 = gap, x1 = width - gap;
        float spanW = x1 - x0 + gap, spanH = bottom - top + gap, best = Float.MAX_VALUE, pitch = 0;
        int nCols = 1, nRows = 1;
        for (int r = 3; r <= 14; r++) {
            float pr = spanH / r, tile = (pr - gap) / d;
            if (tile < 80 || tile > 150) continue;
            int cc = (int) (spanW / pr);
            float score = (spanW - cc * pr) / d + Math.abs(tile - 105) * 0.5f;
            if (score < best) { best = score; pitch = pr; nCols = cc; nRows = r; }
        }
        if (pitch == 0) { pitch = spanH / 5; nRows = 5; nCols = Math.max(1, (int) (spanW / pitch)); }
        x0 += Math.round((spanW - nCols * pitch) / 2);
        reportScreenGrid(nCols, nRows);
        float px = pitch, py = pitch;
        float sx = nCols / (float) cardCols, sy = nRows / (float) cardRows;
        for (int i = 0; i < cardPlan.size(); i++) {
            Object[] e = cardPlan.get(i);
            int c0 = Math.round((int) e[1] * sx), r0 = Math.round((int) e[2] * sy);
            int c1 = Math.max(c0 + 1, Math.round(((int) e[1] + (int) e[3]) * sx)), r1 = Math.max(r0 + 1, Math.round(((int) e[2] + (int) e[4]) * sy));
            Rect r = new Rect(x0 + Math.round(c0 * px), top + Math.round(r0 * py), x0 + Math.round(c1 * px) - gap, top + Math.round(r1 * py) - gap);
            place((Pane) e[0], r);
            cells.add(new Object[] {r, i, 0, e[0], e[5]});
        }
    }

    // our widgets / music player pane, made when a cell first wants it
    private Pane canvasPane(Class<?> kind, java.util.Set<Pane> taken) {
        for (Pane p : panes) if (kind.isInstance(p.panel) && !taken.contains(p)) return p;
        Pane p = new Pane(kind == WidgetPanel.class ? "ui.home" : "ui.media", 1);   // another grid / the player
        panes.add(p);
        try { createPane(p, panes.size() - 1); } catch (Exception e) { e.printStackTrace(); panes.remove(p); return null; }
        if (musicDefault != null) {
            if (p.panel instanceof WidgetPanel) ((WidgetPanel) p.panel).media.setDefault(musicDefault[0], musicDefault[1]);
            else if (p.panel instanceof MediaPanel) ((MediaPanel) p.panel).setDefault(musicDefault[0], musicDefault[1]);
        }
        return p;
    }

    private RectF pressedAt(float x, float y) {
        if (target == T_BAR && drawerButton.contains(x, y)) return new RectF(drawerButton);
        if (target == T_BAR && homeButton.contains(x, y)) return new RectF(homeButton);
        List<Object[]> list = target == T_FLOAT ? floatHits : target == T_DRAWER ? drawerHits : null;
        if (list == null) return null;
        for (Object[] hit : list) if (((RectF) hit[0]).contains(x, y)) return new RectF((RectF) hit[0]);
        return null;
    }

    // one gesture → MotionEvents on the pane's own display, in its own coordinates
    private void injectPane(int action, long id, float x, float y) {
        Pane p = targetPane;
        if (action == MotionEvent.ACTION_DOWN) pointers.put(id, new float[] {x, y});
        float[] mine = pointers.get(id);
        if (mine == null) return;
        mine[0] = x;
        mine[1] = y;
        int n = pointers.size(), index = 0, k = 0;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (Map.Entry<Long, float[]> e : pointers.entrySet()) {
            if (e.getKey() == id) index = k;
            props[k] = new MotionEvent.PointerProperties();
            props[k].id = k;
            props[k].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[k] = new MotionEvent.PointerCoords();
            coords[k].x = Math.max(0, Math.min(p.rect.width() - 1, e.getValue()[0] - p.rect.left));
            coords[k].y = Math.max(0, Math.min(p.rect.height() - 1, e.getValue()[1] - p.rect.top));
            coords[k].pressure = 1;
            coords[k].size = 1;
            k++;
        }
        int a;
        if (action == MotionEvent.ACTION_DOWN) a = n == 1 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_POINTER_DOWN | index << 8;
        else if (action == MotionEvent.ACTION_UP) a = n == 1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_POINTER_UP | index << 8;
        else a = MotionEvent.ACTION_MOVE;
        MotionEvent ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis() - touchLeadMs, a, n, props, coords, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        Device.injectEvent(ev, p.displayId, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);
        ev.recycle();
        if (action == MotionEvent.ACTION_UP) pointers.remove(id);
    }
}
