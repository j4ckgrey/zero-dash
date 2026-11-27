// zero_dash media panel: ONE car player for every music app, drawn with Canvas by Dash into the
// pane's rect. It follows whatever is playing (the media session), like Android Auto:
//   - "Up next": the session's queue — works for every app, even ones that refuse browsing (YT Music)
//   - then the app's own library (its Android Auto browse tree) where the app lets us (TIDAL, VLC…)
//   - a now-playing strip with controls; the source button picks another car music app by hand
// The data comes from the zero_dash phone app (phone_app/…/MediaService.java) over TCP
// 127.0.0.1:27190: uid shell may not bind other apps' media services itself.
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class MediaPanel implements CanvasPane {
    @Override public Bitmap bitmap() { return bitmap; }
    @Override public boolean takeDirty() { boolean was = dirty; dirty = false; return was; }

    // design tokens, as Dash's
    private static final int SURFACE = 0xFF14171C, SURFACE2 = 0xFF1C2027, BG = 0xFF0A0C0F;
    private static final int TEXT = 0xFFF2F4F7, MUTED = 0xFFB4BCC6, LABEL = 0xFF9AA3AE, ACCENT = 0xFFFFB020;
    private static final String QUEUE = "\u0000queue";       // the "Up next" chip's node id

    /** Dash's side: run on the GL thread, and "draw me again". */
    interface Host {
        void post(Runnable r);
        void changed();
        /** the full Now playing screen for this player (Dash draws it over the car screen) */
        default void openPlayer(MediaPanel m) { }
    }

    /** A car music app the source picker offers (from Dash's car app list). */
    static final class Source {
        final String pkg, label;
        final Bitmap icon;
        Source(String pkg, String label, Bitmap icon) { this.pkg = pkg; this.label = label; this.icon = icon; }
    }

    static final class Item {
        String id, title, subtitle;
        long qid = -1;                     // queue items: play by queue id
        boolean browsable, playable;
        Bitmap art;
    }

    private static final class Node {
        final String id, title;
        List<Item> items = new ArrayList<>();
        boolean loading = true;
        float scroll;
        Node(String id, String title) { this.id = id; this.title = title; }
    }

    private final Host host;
    private final String token;
    private final Typeface bold, medium;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final ExecutorService browseThread = Executors.newSingleThreadExecutor();
    private final ZdLink browseLink, nowLink;
    private Runnable onClose;                              // opened from a widget: the way back

    Bitmap bitmap;
    boolean dirty = true;
    private int w, h;
    private float d = 1;

    // the source: the playing app, or the one picked by hand until another app starts playing
    private String pkg, label;
    private int generation;                // bumps on every source change: late answers are dropped
    private String lastPlayingPkg;
    private List<Source> sources = new ArrayList<>();
    private boolean picking;

    private List<Item> roots = new ArrayList<>();          // the app's library top level (may stay empty)
    private String browseNote;                             // why there is no library ("refused")
    private int chip;                                      // 0 = Up next, then roots
    private final Map<String, Node> chipNodes = new HashMap<>();
    private final List<Node> stack = new ArrayList<>();    // stack[0] = the chip's node
    private String error;

    private JSONObject now = new JSONObject();
    private Bitmap nowArt;
    private String nowArtKey, nowTitle;

    private final List<Object[]> hits = new ArrayList<>(); // {RectF, Runnable}, panel coordinates
    private float contentTop, contentBottom, maxScroll;
    private float downY, downScroll;
    private boolean dragging;

    // motion: content transitions (folder in/out slide, chip cross-fade), momentum scroll, press veil
    private Bitmap content, previous;                      // this frame's content; the one we leave
    private int direction;                                 // +1 push (new from the right), -1 back, 0 fade
    private final Motion transition = new Motion(1, 45);
    private float flingVelocity;                           // px/ms, after a drag
    private float lastMoveY;
    private long lastMoveMs;
    private RectF pressed;

    MediaPanel(Host host, String pkg, String label, String token, Typeface bold, Typeface medium) {
        this.host = host;
        this.token = token;
        browseLink = new ZdLink(token);
        nowLink = new ZdLink(token);
        this.bold = bold;
        this.medium = medium;
        setSource(pkg, label);
        Thread poll = new Thread(this::pollNow, "dash-now");
        poll.setDaemon(true);
        poll.start();
    }

    void setSources(List<Source> list) { sources = list; if (picking) redraw(); }

    void setOnClose(Runnable r) { onClose = r; }

    // for the widgets (music tile, Up next): what plays, its artwork, the queue, the controls
    JSONObject now() { return now; }

    // where the song is now: the last answer moved on by the time since (it comes once a second)
    private long nowAtMs;

    long positionNow() {
        long pos = now.optLong("position"), dur = now.optLong("duration");
        if (now.optInt("state") == 3) pos += android.os.SystemClock.uptimeMillis() - nowAtMs;
        return dur > 0 ? Math.max(0, Math.min(dur, pos)) : Math.max(0, pos);
    }

    void seek(long ms) {
        try {
            command(new JSONObject().put("op", "control").put("action", "seek").put("position", ms).put("pkg", pkg));
            now.put("position", ms);                       // the thumb stays where it was let go
            nowAtMs = android.os.SystemClock.uptimeMillis();
        } catch (Exception ignored) { }
    }
    Bitmap nowArt() { return nowArt; }
    List<Item> queue() { Node q = chipNodes.get(QUEUE); return q == null ? new ArrayList<>() : q.items; }
    // to the app this player shows (the phone starts it when it is not running: play with nothing playing)
    void control(String action) { command(jo("op", "control", "action", action, "pkg", pkg)); }

    // the user's music app (the phone app's design, "music"): the player starts there; another app
    // that is playing still shows while it plays
    private String defaultPkg;

    void setDefault(String p, String l) {
        if (p == null || p.isEmpty() || p.equals(defaultPkg)) return;
        defaultPkg = p;
        boolean otherPlaying = now.optInt("state") == 3 && !p.equals(now.optString("pkg"));
        if (!otherPlaying && !p.equals(pkg)) setSource(p, l);
    }

    @Override public void resize(int width, int height, float density) {
        if (width == w && height == h && density == d) return;
        w = width;
        h = height;
        d = density;
        bitmap = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
        content = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
        redraw();
    }

    @Override public boolean tick(float dt) {
        boolean moving = transition.step(dt);
        Node top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
        if (flingVelocity != 0 && top != null) {
            top.scroll = Math.max(0, Math.min(maxScroll, top.scroll + flingVelocity * dt));
            flingVelocity *= (float) Math.exp(-dt / 320);
            if (Math.abs(flingVelocity) < 0.02f || top.scroll == 0 || top.scroll == maxScroll) flingVelocity = 0;
            moving = true;
        }
        if (moving) redraw();
        return moving;
    }

    // the content we leave stays for the transition; the new one slides or fades in over it
    private void beginTransition(int dir) {
        if (content == null) return;
        previous = content.copy(Bitmap.Config.ARGB_8888, false);
        direction = dir;
        transition.snap(0);
        transition.to(1);
    }

    // ---- data (background threads; results come back to the GL thread) ------------------------

    // GL thread: a new source → forget the old one's library and queue
    private void setSource(String newPkg, String newLabel) {
        pkg = newPkg;
        label = newLabel == null ? newPkg : newLabel;
        generation++;
        roots = new ArrayList<>();
        browseNote = null;
        chipNodes.clear();
        chip = 0;
        stack.clear();
        Node q = new Node(QUEUE, "Up next");
        chipNodes.put(QUEUE, q);
        stack.add(q);
        load(q);
        loadRoots(generation);
        redraw();
    }

    private void loadRoots(int gen) {
        String p = pkg;
        browseThread.execute(() -> {
            try {
                JSONObject r = browseLink.call(new JSONObject().put("op", "browse").put("pkg", p).put("id", JSONObject.NULL));
                List<Item> list = r.has("error") ? new ArrayList<>() : items(r);
                String note = r.has("error") ? (r.getString("error").contains("refused") ? "Library not shared by this app" : r.getString("error")) : null;
                host.post(() -> {
                    if (gen != generation) return;
                    roots = list;
                    browseNote = note;
                    error = null;
                    // a source picked by hand that is not playing: its library is the useful start
                    boolean playingHere = pkg.equals(now.optString("pkg"));
                    if (!list.isEmpty() && !playingHere && chip == 0 && stack.size() == 1) selectChip(1);
                    else redraw();
                });
            } catch (Exception e) {
                // the app is not reachable yet: say so, try again
                host.post(() -> { if (gen == generation) { error = "Start the zero_dash app on the phone"; redraw(); } });
                try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
                host.post(() -> { if (gen == generation) loadRoots(gen); });
            }
        });
    }

    private void load(Node n) {
        int gen = generation;
        String p = pkg;
        browseThread.execute(() -> {
            try {
                JSONObject req = n.id.equals(QUEUE) ? new JSONObject().put("op", "queue").put("pkg", p)
                        : new JSONObject().put("op", "browse").put("pkg", p).put("id", n.id);
                List<Item> list = items(browseLink.call(req));
                host.post(() -> { if (gen != generation) return; n.items = list; n.loading = false; error = null; redraw(); });
            } catch (Exception e) {
                host.post(() -> { if (gen != generation) return; n.loading = false; redraw(); });
            }
        });
    }

    private static List<Item> items(JSONObject r) throws Exception {
        List<Item> list = new ArrayList<>();
        JSONArray a = r.optJSONArray("items");
        if (a == null) return list;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            Item it = new Item();
            it.id = o.optString("id");
            it.qid = o.optLong("qid", -1);
            it.title = o.optString("title");
            it.subtitle = o.optString("subtitle");
            it.browsable = o.optBoolean("browsable");
            it.playable = o.optBoolean("playable") || it.qid >= 0;
            if (o.has("art")) {
                byte[] b = Base64.decode(o.getString("art"), Base64.DEFAULT);
                it.art = BitmapFactory.decodeByteArray(b, 0, b.length);
            }
            list.add(it);
        }
        return list;
    }

    private void pollNow() {
        for (;;) {
            try {
                JSONObject r = nowLink.call(new JSONObject().put("op", "now"));
                String key = r.optString("artKey", null);
                Bitmap art = null;
                boolean newArt = key != null && !key.equals(nowArtKey);
                if (newArt) {
                    JSONObject withArt = nowLink.call(new JSONObject().put("op", "now").put("art", true));
                    if (withArt.has("art")) {
                        byte[] b = Base64.decode(withArt.getString("art"), Base64.DEFAULT);
                        art = BitmapFactory.decodeByteArray(b, 0, b.length);
                    }
                }
                Bitmap a = art;
                host.post(() -> onNow(r, newArt, a, key));
            } catch (Exception ignored) {
                // the app is not there yet: try again
            }
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    // GL thread
    private void onNow(JSONObject r, boolean newArt, Bitmap art, String key) {
        String playing = r.optString("pkg", null);
        // follow the playing app; a hand-picked source holds until ANOTHER app starts playing
        if (playing != null && !playing.equals(lastPlayingPkg)) {
            lastPlayingPkg = playing;
            if (!playing.equals(pkg)) setSource(playing, r.optString("label", playing));
        }
        boolean changed = !r.toString().equals(now.toString()) || newArt;
        String title = r.optString("title", null);
        boolean newTrack = title != null && !title.equals(nowTitle);
        now = r;
        nowAtMs = android.os.SystemClock.uptimeMillis();
        nowTitle = title;
        if (newArt) { nowArt = art; nowArtKey = key; }
        // a new track moves the queue on (the Up next widget shows it too, so always)
        if (newTrack && playing != null && playing.equals(pkg) && chipNodes.get(QUEUE) != null) load(chipNodes.get(QUEUE));
        if (changed) redraw();
    }

    private void command(JSONObject req) {
        browseThread.execute(() -> {
            try { browseLink.call(req); } catch (Exception ignored) { }
        });
    }

    // ---- navigation (GL thread) -----------------------------------------------------------------

    private void selectChip(int i) {
        if (i != chip) beginTransition(0);
        flingVelocity = 0;
        chip = i;
        String id = i == 0 ? QUEUE : roots.get(i - 1).id;
        Node n = chipNodes.get(id);
        if (n == null) {
            n = new Node(id, roots.get(i - 1).title);
            chipNodes.put(id, n);
            load(n);
        } else if (id.equals(QUEUE)) {
            load(n);                       // the queue moves: always fresh
        }
        stack.clear();
        stack.add(n);
        redraw();
    }

    private void open(Item it) {
        if (it.qid >= 0) {
            command(jo("op", "queueplay", "pkg", pkg, "qid", String.valueOf(it.qid)));
        } else if (it.browsable) {
            beginTransition(1);
            flingVelocity = 0;
            Node n = new Node(it.id, it.title);
            stack.add(n);
            load(n);
            redraw();
        } else if (it.playable) {
            command(jo("op", "play", "pkg", pkg, "id", it.id));
        }
    }

    private static JSONObject jo(String... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < kv.length; i += 2) {
                if (kv[i].equals("qid")) o.put(kv[i], Long.parseLong(kv[i + 1]));
                else o.put(kv[i], kv[i + 1]);
            }
        } catch (Exception ignored) { }
        return o;
    }

    // ---- touch (panel coordinates, GL thread) ---------------------------------------------------

    @Override public void touch(int action, float x, float y) {
        Node top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
        long nowMs = android.os.SystemClock.uptimeMillis();
        if (action == 0) {                                   // down
            downY = y;
            downScroll = top == null ? 0 : top.scroll;
            dragging = false;
            flingVelocity = 0;                               // a finger stops the momentum
            lastMoveY = y;
            lastMoveMs = nowMs;
            pressed = null;
            for (Object[] hit : hits) if (((RectF) hit[0]).contains(x, y)) pressed = new RectF((RectF) hit[0]);
            if (pressed != null) redraw();
        } else if (action == 2) {                            // move
            if (!picking && !dragging && Math.abs(y - downY) > 12 * d && downY > contentTop && downY < contentBottom) { dragging = true; pressed = null; }
            if (dragging && top != null) {
                long dtm = Math.max(1, nowMs - lastMoveMs);
                flingVelocity = 0.6f * flingVelocity + 0.4f * (lastMoveY - y) / dtm;   // smoothed, px/ms
                lastMoveY = y;
                lastMoveMs = nowMs;
                top.scroll = Math.max(0, Math.min(maxScroll, downScroll - (y - downY)));
                redraw();
            }
        } else if (action == 1) {
            boolean wasPressed = pressed != null;
            pressed = null;
            if (dragging) {                                  // let go: keep scrolling, slowing down
                if (nowMs - lastMoveMs > 80) flingVelocity = 0;
                host.changed();
                return;
            }
            flingVelocity = 0;
            for (Object[] hit : hits) {
                if (((RectF) hit[0]).contains(x, y)) { ((Runnable) hit[1]).run(); redraw(); return; }
            }
            if (picking) { picking = false; redraw(); return; }   // a tap beside the list closes the picker
            if (wasPressed) redraw();
        }
    }

    // ---- drawing (GL thread) --------------------------------------------------------------------

    void redraw() {
        if (bitmap == null) { host.changed(); return; }    // not on screen: only its data is used (floating card)
        Canvas c = new Canvas(content);
        c.drawColor(SURFACE);
        hits.clear();
        float pad = 16 * d, stripH = 84 * d;
        Node top = stack.isEmpty() ? null : stack.get(stack.size() - 1);

        // header: the source (tap: pick another), or back + the folder's name
        if (stack.size() > 1 && !picking) {
            RectF back = new RectF(8 * d, 6 * d, 52 * d, 50 * d);
            paint.setColor(SURFACE2);
            c.drawRoundRect(back, 22 * d, 22 * d, paint);
            chevron(c, back.centerX() + 2 * d, back.centerY(), 8 * d, false);
            hits.add(new Object[] {back, (Runnable) () -> { beginTransition(-1); flingVelocity = 0; stack.remove(stack.size() - 1); redraw(); }});
            text(c, top.title, 64 * d, 36 * d, 20, bold, TEXT, w - 76 * d);
        } else {
            float sx = 8 * d;
            if (onClose != null) {                           // back to the widgets
                RectF back = new RectF(8 * d, 6 * d, 52 * d, 50 * d);
                paint.setColor(SURFACE2);
                c.drawRoundRect(back, 22 * d, 22 * d, paint);
                chevron(c, back.centerX() + 2 * d, back.centerY(), 8 * d, false);
                hits.add(new Object[] {back, (Runnable) () -> { picking = false; onClose.run(); }});
                sx = 60 * d;
            }
            paint.setTypeface(bold);
            paint.setTextSize(20 * d);
            float tw = Math.min(paint.measureText(label), w - sx - pad - 40 * d);
            RectF src = new RectF(sx, 6 * d, sx + 8 * d + tw + 40 * d, 50 * d);
            paint.setColor(picking ? SURFACE2 : SURFACE);
            c.drawRoundRect(src, 22 * d, 22 * d, paint);
            text(c, label, sx + 8 * d, 35 * d, 20, bold, TEXT, tw + 1);
            chevron(c, sx + 8 * d + tw + 16 * d, 26 * d, 6 * d, true);
            hits.add(new Object[] {src, (Runnable) () -> { picking = !picking; redraw(); }});
        }
        float y = 56 * d;

        if (picking) {
            drawPicker(c, y, h - stripH);
        } else {
            // chips: Up next, then the app's library top level
            if (stack.size() <= 1) {
                float x = pad;
                List<String> names = new ArrayList<>();
                names.add("Up next");
                for (Item r : roots) names.add(r.title);
                for (int i = 0; i < names.size(); i++) {
                    paint.setTypeface(medium);
                    paint.setTextSize(15 * d);
                    float tw = paint.measureText(names.get(i));
                    RectF r = new RectF(x, y, x + tw + 32 * d, y + 40 * d);
                    if (r.right > w - pad && i > 0) break;
                    paint.setColor(i == chip ? ACCENT : SURFACE2);
                    c.drawRoundRect(r, 20 * d, 20 * d, paint);
                    text(c, names.get(i), x + 16 * d, y + 26 * d, 15, medium, i == chip ? BG : TEXT, tw + 1);
                    int index = i;
                    hits.add(new Object[] {r, (Runnable) () -> selectChip(index)});
                    x = r.right + 8 * d;
                }
                y += 52 * d;
            }
            contentTop = y;
            contentBottom = h - stripH;
            // why there is no library: its own line above the strip, under the list
            if (browseNote != null && stack.size() <= 1) {
                contentBottom -= 30 * d;
                text(c, browseNote, pad, contentBottom + 20 * d, 13, medium, LABEL, w - 2 * pad);
            }
            if (error != null) text(c, error, pad, y + 30 * d, 15, medium, MUTED, w - 2 * pad);
            else if (top == null || top.loading) text(c, "Loading…", pad, y + 30 * d, 15, medium, MUTED, w - 2 * pad);
            else if (top.id.equals(QUEUE)) drawQueue(c, top, pad);
            else drawGrid(c, top, pad);
        }

        drawNowStrip(c, h - stripH);
        if (pressed != null) {
            paint.setColor(0x26FFFFFF);
            c.drawRoundRect(pressed, 12 * d, 12 * d, paint);
        }
        compose();
        dirty = true;
        host.changed();
    }

    // content → bitmap; during a transition only the list area moves, header and strip stay
    private void compose() {
        Canvas out = new Canvas(bitmap);
        out.drawBitmap(content, 0, 0, null);
        if (previous == null || !transition.moving()) { previous = transition.moving() ? previous : null; return; }
        float t = transition.value;
        out.save();
        out.clipRect(0, contentTop, w, contentBottom);
        paint.setColor(SURFACE);
        out.drawRect(0, contentTop, w, contentBottom, paint);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        if (direction == 0) {
            p.setAlpha(Math.round(255 * (1 - t)));
            out.drawBitmap(previous, 0, 0, p);
            p.setAlpha(Math.round(255 * t));
            out.drawBitmap(content, 0, 0, p);
        } else {
            float off = w * (1 - t) * direction;          // push: new from the right; back: from the left
            p.setAlpha(Math.round(255 * (1 - t * 0.6f)));
            out.drawBitmap(previous, -w * t * direction * 0.3f, 0, p);
            p.setAlpha(255);
            out.drawBitmap(content, off, 0, p);
        }
        out.restore();
    }

    // the library: an artwork grid
    private void drawGrid(Canvas c, Node top, float pad) {
        int cols = Math.max(2, (int) ((w - 2 * pad) / (150 * d)));
        float gap = 12 * d, colW = (w - 2 * pad - (cols - 1) * gap) / cols, tileH = colW + 52 * d;
        int rows = (top.items.size() + cols - 1) / cols;
        maxScroll = Math.max(0, rows * (tileH + gap) - (contentBottom - contentTop));
        top.scroll = Math.min(top.scroll, maxScroll);
        c.save();
        c.clipRect(0, contentTop, w, contentBottom);
        for (int i = 0; i < top.items.size(); i++) {
            Item it = top.items.get(i);
            float tx = pad + (i % cols) * (colW + gap), ty = contentTop + (i / cols) * (tileH + gap) - top.scroll;
            if (ty + tileH < contentTop || ty > contentBottom) continue;
            RectF art = new RectF(tx, ty, tx + colW, ty + colW);
            if (it.art != null) {
                roundBitmap(c, it.art, art, 12 * d);
            } else {
                paint.setColor(SURFACE2);
                c.drawRoundRect(art, 12 * d, 12 * d, paint);
                text(c, it.title, tx + 12 * d, ty + colW - 14 * d, 16, bold, TEXT, colW - 24 * d);
            }
            text(c, it.title, tx, ty + colW + 22 * d, 15, bold, TEXT, colW);
            text(c, it.subtitle, tx, ty + colW + 42 * d, 13, medium, LABEL, colW);
            hits.add(new Object[] {new RectF(tx, Math.max(ty, contentTop), tx + colW, Math.min(ty + tileH, contentBottom)), (Runnable) () -> open(it)});
        }
        c.restore();
        if (top.items.isEmpty()) text(c, "Nothing here", pad, contentTop + 30 * d, 15, medium, MUTED, w - 2 * pad);
    }

    // Up next: rows, the playing one marked
    private void drawQueue(Canvas c, Node top, float pad) {
        float rowH = 64 * d;
        maxScroll = Math.max(0, top.items.size() * rowH - (contentBottom - contentTop));
        top.scroll = Math.min(top.scroll, maxScroll);
        c.save();
        c.clipRect(0, contentTop, w, contentBottom);
        for (int i = 0; i < top.items.size(); i++) {
            Item it = top.items.get(i);
            float ty = contentTop + i * rowH - top.scroll;
            if (ty + rowH < contentTop || ty > contentBottom) continue;
            boolean current = it.title.equals(nowTitle);
            if (current) {
                paint.setColor(SURFACE2);
                c.drawRoundRect(new RectF(8 * d, ty + 2 * d, w - 8 * d, ty + rowH - 2 * d), 12 * d, 12 * d, paint);
            }
            RectF art = new RectF(pad, ty + 8 * d, pad + 48 * d, ty + 56 * d);
            if (it.art != null) roundBitmap(c, it.art, art, 6 * d);
            else { paint.setColor(SURFACE2); c.drawRoundRect(art, 6 * d, 6 * d, paint); }
            float tx = art.right + 12 * d, tw = w - tx - pad;
            text(c, it.title, tx, ty + 30 * d, 16, bold, current ? ACCENT : TEXT, tw);
            text(c, it.subtitle, tx, ty + 50 * d, 13, medium, LABEL, tw);
            hits.add(new Object[] {new RectF(0, Math.max(ty, contentTop), w, Math.min(ty + rowH, contentBottom)), (Runnable) () -> open(it)});
        }
        c.restore();
        if (top.items.isEmpty()) {
            text(c, "This app shares no queue", pad, contentTop + 30 * d, 15, medium, MUTED, w - 2 * pad);
        }
    }

    // the source picker: the car music apps
    private void drawPicker(Canvas c, float top, float bottom) {
        float pad = 16 * d, rowH = 60 * d, y = top + 4 * d;
        text(c, "MUSIC APPS", pad, y + 14 * d, 13, medium, LABEL, w - 2 * pad);
        y += 26 * d;
        for (Source s : sources) {
            if (y + rowH > bottom) break;
            RectF row = new RectF(8 * d, y, w - 8 * d, y + rowH - 4 * d);
            if (s.pkg.equals(pkg)) { paint.setColor(SURFACE2); c.drawRoundRect(row, 12 * d, 12 * d, paint); }
            if (s.icon != null) c.drawBitmap(s.icon, null, new RectF(pad, y + 8 * d, pad + 40 * d, y + 48 * d), paint);
            text(c, s.label, pad + 54 * d, y + 35 * d, 17, medium, s.pkg.equals(pkg) ? ACCENT : TEXT, w - pad * 2 - 54 * d);
            hits.add(new Object[] {row, (Runnable) () -> { picking = false; if (!s.pkg.equals(pkg)) setSource(s.pkg, s.label); else redraw(); }});
            y += rowH;
        }
    }

    private void drawNowStrip(Canvas c, float top) {
        paint.setColor(SURFACE2);
        c.drawRect(0, top, w, h, paint);
        float pad = 12 * d, art = 56 * d, cy = top + (h - top) / 2;
        RectF a = new RectF(pad, cy - art / 2, pad + art, cy + art / 2);
        if (nowArt != null) roundBitmap(c, nowArt, a, 8 * d);
        else { paint.setColor(0xFF3B2A55); c.drawRoundRect(a, 8 * d, 8 * d, paint); }
        boolean playing = now.optInt("state") == 3;
        float btn = 52 * d, right = w - pad;
        RectF next = new RectF(right - btn, cy - btn / 2, right, cy + btn / 2);
        RectF play = new RectF(next.left - 8 * d - 60 * d, cy - 30 * d, next.left - 8 * d, cy + 30 * d);
        RectF prev = new RectF(play.left - 8 * d - btn, cy - btn / 2, play.left - 8 * d, cy + btn / 2);
        paint.setColor(ACCENT);
        c.drawOval(play, paint);
        paint.setColor(BG);
        if (playing) {
            c.drawRect(play.centerX() - 9 * d, cy - 11 * d, play.centerX() - 3 * d, cy + 11 * d, paint);
            c.drawRect(play.centerX() + 3 * d, cy - 11 * d, play.centerX() + 9 * d, cy + 11 * d, paint);
        } else {
            triangle(c, play.centerX() - 7 * d, cy, 18 * d, true);
        }
        paint.setColor(TEXT);
        c.drawRect(prev.centerX() - 9 * d, cy - 9 * d, prev.centerX() - 6 * d, cy + 9 * d, paint);
        triangle(c, prev.centerX() + 8 * d, cy, 14 * d, false);
        triangle(c, next.centerX() - 8 * d, cy, 14 * d, true);
        c.drawRect(next.centerX() + 6 * d, cy - 9 * d, next.centerX() + 9 * d, cy + 9 * d, paint);
        hits.add(new Object[] {prev, (Runnable) () -> control("prev")});
        hits.add(new Object[] {play, (Runnable) () -> control(playing ? "pause" : "play")});
        hits.add(new Object[] {next, (Runnable) () -> control("next")});

        float tx = a.right + 12 * d, tw = prev.left - 12 * d - tx;
        if (now.has("title")) {
            text(c, now.optString("title"), tx, cy - 2 * d, 16, bold, TEXT, tw);
            text(c, now.optString("artist"), tx, cy + 18 * d, 13, medium, MUTED, tw);
        } else {
            text(c, "Nothing playing", tx, cy + 6 * d, 15, medium, MUTED, tw);
        }
        hits.add(new Object[] {new RectF(0, top, w, h), (Runnable) () -> host.openPlayer(this)});   // beside the buttons: full player
    }

    // ---- small drawing helpers ------------------------------------------------------------------

    private void roundBitmap(Canvas c, Bitmap b, RectF r, float radius) {
        c.save();
        Path p = new Path();
        p.addRoundRect(r, radius, radius, Path.Direction.CW);
        c.clipPath(p);
        c.drawBitmap(b, null, r, paint);
        c.restore();
    }

    private void text(Canvas c, String s, float x, float y, float sizeDp, Typeface tf, int color, float max) {
        if (s == null || s.isEmpty()) return;
        paint.setTypeface(tf);
        paint.setTextSize(sizeDp * d);
        paint.setColor(color);
        if (paint.measureText(s) > max) {
            while (s.length() > 1 && paint.measureText(s + "…") > max) s = s.substring(0, s.length() - 1);
            s += "…";
        }
        c.drawText(s, x, y, paint);
    }

    private void triangle(Canvas c, float x, float cy, float size, boolean right) {
        Path p = new Path();
        float dx = right ? size : -size;
        p.moveTo(x, cy - size * 0.6f);
        p.lineTo(x + dx, cy);
        p.lineTo(x, cy + size * 0.6f);
        p.close();
        c.drawPath(p, paint);
    }

    // ‹ (back) or ⌄ (down: the source picker)
    private void chevron(Canvas c, float cx, float cy, float s, boolean down) {
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setColor(TEXT);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(2.5f * d);
        line.setStrokeCap(Paint.Cap.ROUND);
        Path p = new Path();
        if (down) { p.moveTo(cx - s, cy - s / 2); p.lineTo(cx, cy + s / 2); p.lineTo(cx + s, cy - s / 2); }
        else { p.moveTo(cx + s / 2, cy - s); p.lineTo(cx - s / 2, cy); p.lineTo(cx + s / 2, cy + s); }
        c.drawPath(p, line);
    }
}
