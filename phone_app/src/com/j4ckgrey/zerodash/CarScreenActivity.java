package com.j4ckgrey.zerodash;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.j4ckgrey.zerodash.Ui.*;

/**
 * This phone (or tablet) as the car screen: full screen, sideways, kept on. Dash (on this same phone) draws the
 * whole car screen straight into this page's surface (no video in between) and gets its touches; the app button
 * on Dash's bar, or Back, returns to the controls page. A car connecting takes the screen over.
 * Link: TCP 127.0.0.1:27191, one JSON object per line (Dash.java, "the phone itself as the car screen").
 */
public class CarScreenActivity extends Activity {
    /** what ScreenProvider hands to Dash (null: no surface right now) */
    static volatile Surface surface;

    private static final int PORT = 27191;
    private static final int MAX_PX = 1920;               // the long side Dash draws at most (the head unit's size): sharp, but
                                                          // the apps' screens stay within what they draw at 60

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService send = Executors.newSingleThreadExecutor();   // writes, in order, off the main thread
    private SurfaceView view;
    private LinearLayout waiting;
    private TextView waitHint;
    private volatile boolean open = true;
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile CountDownLatch released;
    // the surface's pixels: the view's, scaled down to MAX_PX
    private int sw, sh, sdpi;
    private float scale = 1;

    private int dp(float v) { return Ui.dp(this, v); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(GROUND);
        getWindow().setNavigationBarColor(GROUND);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(GROUND);
        view = new SurfaceView(this);
        root.addView(view, new FrameLayout.LayoutParams(MATCH, MATCH));

        waiting = column(this);
        waiting.setGravity(Gravity.CENTER);
        waiting.setBackgroundColor(GROUND);
        android.widget.ImageView mark = new android.widget.ImageView(this);
        mark.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        waiting.addView(mark, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView t = text(this, "Waiting for Zero Dash on this phone", 18, TEXT, 800);
        t.setGravity(Gravity.CENTER);
        waiting.addView(t, lp(this, WRAP, -1, 16));
        waitHint = text(this, "Start it from the computer: this page connects by itself. Back returns to the controls.", 13, MUTED, 500);
        waitHint.setGravity(Gravity.CENTER);
        waitHint.setPadding(dp(32), 0, dp(32), 0);
        waiting.addView(waitHint, lp(this, MATCH, -1, 8));
        root.addView(waiting, new FrameLayout.LayoutParams(MATCH, MATCH));
        setContentView(root);
        hideBars();

        view.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { }

            @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) {
                int vw = view.getWidth(), vh = view.getHeight();
                if (vw <= 0 || vh <= 0) return;
                float s = Math.min(1f, MAX_PX / (float) Math.max(vw, vh));
                int tw = Math.round(vw * s) & ~7, th = Math.round(vh * s) & ~7;
                if (w != tw || hh != th) { h.setFixedSize(tw, th); return; }   // comes back here at that size
                sw = tw;
                sh = th;
                scale = tw / (float) vw;
                sdpi = Math.round(getResources().getDisplayMetrics().densityDpi * scale);
                surface = h.getSurface();
                sendScreen();
            }

            @Override public void surfaceDestroyed(SurfaceHolder h) {
                // Dash lets go of it before it goes (at most a second)
                surface = null;
                CountDownLatch done = new CountDownLatch(1);
                released = done;
                if (out != null) {
                    write("{\"op\":\"gone\"}");
                    try { done.await(1, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                }
            }
        });
        view.setOnTouchListener((v, e) -> { touch(e); return true; });
        new Thread(this::link, "zero_dash-screen").start();
    }

    private void hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) hideBars();
    }

    @Override
    protected void onDestroy() {
        open = false;
        try { if (socket != null) socket.close(); } catch (Exception ignored) { }
        send.shutdown();
        super.onDestroy();
    }

    // connect to Dash, again after it restarts; it answers "home" (its app button), "car" (a car took over), "ok" (surface released)
    private void link() {
        while (open) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", PORT), 1000);
                s.setTcpNoDelay(true);
                String token = getSharedPreferences("car", MODE_PRIVATE).getString("token", null);
                s.getOutputStream().write(("{\"op\":\"hello\",\"token\":\"" + token + "\"}\n").getBytes(StandardCharsets.UTF_8));
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String first = in.readLine();
                if (first == null) {                       // Dash refused the token (an older run's)
                    main.post(() -> waitHint.setText("Zero Dash is running, but with another session: restart it from the computer."));
                    throw new java.io.IOException("refused");
                }
                socket = s;
                out = s.getOutputStream();
                sendScreen();
                main.post(() -> waiting.animate().alpha(0).setDuration(250).withEndAction(() -> waiting.setVisibility(View.GONE)).start());
                for (String line; (line = in.readLine()) != null; ) {
                    switch (new JSONObject(line).optString("op")) {
                        case "home": main.post(this::finish); break;
                        case "car":
                            main.post(() -> { Toast.makeText(this, "Zero Dash is on the car now", Toast.LENGTH_SHORT).show(); finish(); });
                            break;
                        case "ok": if (released != null) released.countDown(); break;
                        default: break;
                    }
                }
            } catch (Exception ignored) {
            }
            out = null;
            socket = null;
            if (released != null) released.countDown();
            if (!open) return;
            main.post(() -> { waiting.setVisibility(View.VISIBLE); waiting.setAlpha(1); });
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    private void sendScreen() {
        if (out == null || surface == null) return;
        float hz = getDisplay() != null ? getDisplay().getRefreshRate() : 60;
        write("{\"op\":\"screen\",\"w\":" + sw + ",\"h\":" + sh + ",\"dpi\":" + sdpi + ",\"hz\":" + Math.round(hz) + "}");
    }

    private void write(String line) {
        OutputStream o = out;
        if (o == null) return;
        try {
            send.submit(() -> {
                try { o.write((line + "\n").getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) { }
            }).get(1, TimeUnit.SECONDS);
        } catch (Exception ignored) { }
    }

    // as the car app: a pointer down / up for the one that changed, every pointer on a move (Dash: 0 down, 1 up, 2 move)
    private void touch(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE) {
            for (int i = 0; i < e.getPointerCount(); i++) sendTouch(2, e, i);
            return;
        }
        int a = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN ? 0
                : action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL ? 1 : -1;
        if (a >= 0) sendTouch(a, e, e.getActionIndex());
    }

    private void sendTouch(int a, MotionEvent e, int i) {
        OutputStream o = out;
        if (o == null) return;
        String line;
        try {
            line = new JSONObject().put("op", "touch").put("a", a).put("id", e.getPointerId(i))
                    .put("x", e.getX(i) * scale).put("y", e.getY(i) * scale) + "\n";
        } catch (Exception ex) {
            return;
        }
        send.execute(() -> {
            try { o.write(line.getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) { }
        });
    }
}
