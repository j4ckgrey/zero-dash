// zero_dash widget panel (Dash pane "ui.home"): a grid of our own widgets, drawn with Canvas.
// Grid: the car screen's one tile grid (Dash.layout), as many columns as fit the cell, tiles stretched to fill it. Which widgets, their size and order come from the phone app
// ("Car dashboard" screen, Layout.java); they are packed first-fit in that order.
// Widgets: music (every size), Today (calendar), weather, clock, Up next, favorites, parking.
// Tapping the music tile or Up next opens the full media panel (MediaPanel) in place of the grid;
// its back button returns. Data: the zero_dash phone app (calendar, weather) and MediaPanel (music).
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class WidgetPanel implements CanvasPane {
    @Override public Bitmap bitmap() { return bitmap; }
    @Override public boolean takeDirty() { boolean was = dirty; dirty = false; return was; }

    private static final int SURFACE = 0xFF14171C, SURFACE2 = 0xFF1C2027, BG = 0xFF0A0C0F, TRACK = 0xFF2A3039;
    private static final int TEXT = 0xFFF2F4F7, MUTED = 0xFFB4BCC6, LABEL = 0xFF9AA3AE, ACCENT = 0xFFFFB020, ART = 0xFF3B2A55;

    private final MediaPanel.Host dash;                    // Dash: GL thread, "draw me again"
    private final Typeface bold, medium;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final ZdLink link;
    final MediaPanel media;
    private boolean showMedia;

    Bitmap bitmap;
    boolean dirty = true;
    private int w, h;
    private float d = 1;

    private JSONObject weather;
    private JSONArray events = new JSONArray(), people = new JSONArray();
    private final Map<String, Bitmap> photos = new HashMap<>();
    private long parkedSince;
    // the user's widgets: {id, kind, size "CxR", col, row}; until the app answers, the default set
    private JSONArray layout = defaultLayout();
    // the columns and cells are Dash's business: passed on when the user changes them
    interface LayoutListener { void layout(JSONObject layout); }
    private LayoutListener layoutListener;
    private String seenPanes;              // the columns as last passed on
    private int screenW, screenH, reportedRows = -1, reportedCols = -1;

    void setLayoutListener(LayoutListener l) { layoutListener = l; }

    // which widgets cell of the design this grid shows (its tiles, its grid report); null = the first
    private volatile String cellId;

    void setCellId(String id) { if (id != null && !id.equals(cellId)) { cellId = id; reportedRows = -1; } }

    // this grid's tiles in the design: its cell's "widgets" (older designs: the global list)
    private JSONArray tilesOf(JSONObject lay) {
        // the card design: a widget card is one widget filling its own grid
        JSONArray cards = lay.optJSONArray("cards");
        if (cards != null) {
            for (int i = 0; i < cards.length(); i++) {
                JSONObject c = cards.optJSONObject(i);
                if (cellId == null || !cellId.equals(c.optString("id"))) continue;
                cardMode = true;
                try {
                    return new JSONArray().put(new JSONObject().put("id", c.optString("id") + "-w").put("kind", c.optString("kind"))
                            .put("size", c.optInt("w", 2) + "x" + c.optInt("h", 2)).put("col", 0).put("row", 0));
                } catch (Exception e) {
                    return null;
                }
            }
            return null;
        }
        JSONArray cols = lay.optJSONArray("columns");
        JSONArray first = null;
        for (int i = 0; cols != null && i < cols.length(); i++) {
            JSONArray cells = cols.optJSONObject(i).optJSONArray("cells");
            for (int j = 0; cells != null && j < cells.length(); j++) {
                JSONObject c = cells.optJSONObject(j);
                if (!c.optString("type").equals("widgets")) continue;
                if (first == null) first = c.optJSONArray("widgets");
                if (cellId != null && cellId.equals(c.optString("id"))) return c.optJSONArray("widgets");
            }
        }
        return first != null ? first : lay.optJSONArray("widgets");
    }

    void setScreen(int w, int h) { screenW = w; screenH = h; reportedRows = -1; }
    private final List<Object[]> hits = new ArrayList<>();   // {RectF, Runnable}
    private float downX, downY;
    // motion: 0 = the grid, 1 = the media panel (it rises out of the grid); press veil on tiles
    private final Motion open = new Motion(0, 55);
    private Bitmap grid;
    private RectF pressed;

    WidgetPanel(MediaPanel.Host host, String mediaPkg, String mediaLabel, String token, Typeface bold, Typeface medium) {
        this.bold = bold;
        this.medium = medium;
        this.link = new ZdLink(token);
        this.dash = host;
        // the media panel draws into its own bitmap: shown → copy it; hidden → the widgets use its data
        media = new MediaPanel(new MediaPanel.Host() {
            @Override public void post(Runnable r) { host.post(r); }
            @Override public void changed() { redraw(); }
        }, mediaPkg, mediaLabel, token, bold, medium);
        media.setOnClose(() -> { open.to(0); dash.changed(); });
        Thread poll = new Thread(this::poll, "dash-widgets");
        poll.setDaemon(true);
        poll.start();
    }

    @Override public void resize(int width, int height, float density) {
        if (width == w && height == h && density == d) return;
        w = width;
        h = height;
        d = density;
        bitmap = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
        grid = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
        media.resize(width, height, density);
        redraw();
    }

    private static JSONArray defaultLayout() {
        JSONArray a = new JSONArray();
        String[][] d = {{"music", "4x2"}, {"today", "2x2"}, {"weather", "1x1"}, {"clock", "1x1"}, {"upnext", "2x1"}, {"favorites", "2x1"}, {"parking", "1x1"}};
        try { for (String[] k : d) a.put(new JSONObject().put("kind", k[0]).put("size", k[1]).put("on", true)); } catch (Exception ignored) { }
        return a;
    }

    // the layout every 2 s (the user may be shaping it on the phone right now); calendar, favorites
    // and parking every minute (the clock with them); weather every 10 minutes (the app caches it)
    private void poll() {
        for (int i = 0; ; i++) {
            try {
                JSONObject lay = link.call(new JSONObject().put("op", "layout"));
                JSONArray ws = tilesOf(lay);
                String panes = lay.optString("orientation") + lay.optString("floating") + lay.optInt("fps", 60) + lay.optJSONObject("music") + lay.optJSONArray("columns") + lay.optJSONArray("cards");   // the design: orientation, groups, cells
                boolean minute = i % 30 == 0;
                JSONArray ev = minute ? link.call(new JSONObject().put("op", "calendar")).optJSONArray("events") : null;
                JSONArray ppl = minute ? link.call(new JSONObject().put("op", "favorites")).optJSONArray("people") : null;
                long parked = minute ? link.call(new JSONObject().put("op", "parking")).optLong("started") : parkedSince;
                JSONObject wx = i % 300 == 0 || weather == null && minute ? link.call(new JSONObject().put("op", "weather")) : null;
                Map<String, Bitmap> pics = new HashMap<>();
                if (ppl != null) for (int k = 0; k < ppl.length(); k++) {
                    JSONObject o = ppl.getJSONObject(k);
                    if (!o.has("photo")) continue;
                    byte[] b = android.util.Base64.decode(o.getString("photo"), android.util.Base64.DEFAULT);
                    pics.put(o.getString("number"), android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length));
                }
                boolean changed = ws != null && !ws.toString().equals(layout.toString()) || minute;
                dash.post(() -> {
                    if (ws != null) layout = ws;
                    if (layoutListener != null && !panes.equals(seenPanes)) {
                        seenPanes = panes;
                        layoutListener.layout(lay);
                    }
                    if (ev != null) events = ev;
                    if (ppl != null) { people = ppl; photos.clear(); photos.putAll(pics); }
                    parkedSince = parked;
                    if (wx != null && !wx.has("error")) weather = wx;
                    if (changed && !showMedia) redraw();
                });
            } catch (Exception ignored) {
                if (i % 30 == 0) dash.post(() -> { if (!showMedia) redraw(); });
            }
            try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
        }
    }

    private void command(JSONObject req) {
        new Thread(() -> { try { link.call(req); } catch (Exception ignored) { } }, "dash-widget-cmd").start();
    }

    // ---- touch (panel coordinates) --------------------------------------------------------------

    @Override public boolean tick(float dt) {
        boolean moving = open.step(dt);
        if (moving && open.value == 0) showMedia = false;   // closed: the grid takes touches again
        if (showMedia && media.tick(dt)) moving = true;
        if (moving) redraw();
        return moving;
    }

    @Override public void touch(int action, float x, float y) {
        if (showMedia) { if (open.value > 0.9f) media.touch(action, x, y); return; }
        if (action == 0) {
            downX = x;
            downY = y;
            pressed = null;
            for (Object[] hit : hits) if (((RectF) hit[0]).contains(x, y)) pressed = new RectF((RectF) hit[0]);
            if (pressed != null) redraw();
        }
        if (action == 2 && pressed != null && Math.hypot(x - downX, y - downY) > 24 * d) { pressed = null; redraw(); }
        if (action != 1) return;
        if (pressed != null) { pressed = null; redraw(); }
        if (Math.hypot(x - downX, y - downY) > 24 * d) return;
        // the last hit wins: buttons are added after the tile they sit on
        Runnable r = null;
        for (Object[] hit : hits) if (((RectF) hit[0]).contains(x, y)) r = (Runnable) hit[1];
        if (r != null) r.run();
    }

    /** the music library in this grid's cell (the full player's "Library") */
    void openLibrary() { openMedia(); }

    private void openMedia() { showMedia = true; media.redraw(); open.to(1); dash.changed(); }

    // ---- drawing ----------------------------------------------------------------------------

    void redraw() {
        if (bitmap == null) return;
        float t = open.value;
        if (t < 1) drawGrid();
        Canvas out = new Canvas(bitmap);
        if (t <= 0) {
            out.drawBitmap(grid, 0, 0, null);
        } else if (t >= 1) {
            out.drawBitmap(media.bitmap, 0, 0, null);
        } else {
            // the grid steps back and dims, the media panel rises over it
            out.drawColor(BG);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            out.save();
            float k = 1 - 0.05f * t;
            out.scale(k, k, w / 2f, h * 0.3f);
            p.setAlpha(Math.round(255 * (1 - t)));
            out.drawBitmap(grid, 0, 0, p);
            out.restore();
            p.setAlpha(Math.round(255 * Math.min(1, t * 1.5f)));
            out.drawBitmap(media.bitmap, 0, (1 - t) * h * 0.18f, p);
        }
        dirty = true;
        dash.changed();
    }

    private void drawGrid() {
        Canvas c = new Canvas(grid);
        c.drawColor(BG);
        hits.clear();
        // ONE tile grid for the whole car screen (Dash.layout): ~116 dp tiles, 10 dp apart, as many as
        // fit, stretched a little so they fill the cell exactly. Dash sizes every cell (apps too) in
        // whole tiles of that grid, so a widgets cell is filled edge to edge. A cell narrower than
        // 2 tiles shrinks them.
        float gap = 10 * d, base = UNIT_DP * d;
        int cols = Math.max(cardMode ? 1 : 2, (int) ((w + gap) / (base + gap)));
        int rows = Math.max(1, (int) ((h + gap) / (base + gap)));
        float unit = (w - (cols - 1) * gap) / cols;
        unitY = (h - (rows - 1) * gap) / rows;
        gridX = 0;
        if (rows != reportedRows || cols != reportedCols) reportGrid(cols, rows);
        // the user's widgets: where they put them (col/row from the editor) first, then the rest
        // first-fit in their order; what does not fit is left out (the editor shows the same)
        boolean[][] used = new boolean[rows][cols];
        List<Object[]> placed = new ArrayList<>();               // {widget, col, row, cs, rs}
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < layout.length(); i++) {
                JSONObject wdg = layout.optJSONObject(i);
                if (wdg == null || !wdg.optBoolean("on", true)) continue;
                boolean explicit = wdg.has("col") && wdg.has("row");
                if ((pass == 0) != explicit) continue;
                String[] size = wdg.optString("size", "1x1").split("x");
                int cs = Math.min(cols, Integer.parseInt(size[0])), rs = Math.min(rows, Integer.parseInt(size[1]));
                int[] at = explicit ? new int[] {wdg.optInt("col"), wdg.optInt("row")} : null;
                if (at == null || !fits(used, at[0], at[1], cs, rs)) at = place(used, cs, rs);
                else for (int y = at[1]; y < at[1] + rs; y++) for (int x = at[0]; x < at[0] + cs; x++) used[y][x] = true;
                if (at != null) placed.add(new Object[] {wdg, at[0], at[1], cs, rs});
            }
        }
        for (Object[] pl : placed) {
            JSONObject wdg = (JSONObject) pl[0];
            int cs = (int) pl[3], rs = (int) pl[4];
            RectF r = cell((int) pl[1], (int) pl[2], cs, rs, unit, gap);
            switch (wdg.optString("kind")) {
                case "music": music(c, r, cs, rs); break;
                case "today": today(c, r); break;
                case "weather": weatherTile(c, r); break;
                case "clock": clock(c, r); break;
                case "upnext": upNext(c, r); break;
                case "favorites": favorites(c, r); break;
                case "parking": parking(c, r); break;
                default: break;
            }
        }
        if (pressed != null) {
            paint.setColor(0x26FFFFFF);
            c.drawRoundRect(pressed, 18 * d, 18 * d, paint);
        }
    }

    private static boolean fits(boolean[][] used, int col, int row, int cs, int rs) {
        if (col < 0 || row < 0 || col + cs > used[0].length || row + rs > used.length) return false;
        for (int y = row; y < row + rs; y++) for (int x = col; x < col + cs; x++) if (used[y][x]) return false;
        return true;
    }

    // the phone app's editor draws the car in its real proportions with this grid
    private void reportGrid(int cols, int rows) {
        reportedRows = rows;
        reportedCols = cols;
        float screenAspect = screenH > 0 ? (float) screenW / screenH : 1024f / 480;
        try {
            command(new JSONObject().put("op", "setgrid").put("cell", cellId == null ? "default" : cellId)
                    .put("rows", rows).put("cols", cols).put("screenAspect", screenAspect)
                    .put("screenWidthDp", screenW / d).put("unitDp", UNIT_DP).put("gapDp", 10));
        } catch (Exception ignored) { }
    }

    // the first free cs×rs block, scanning row by row; marks it used
    private static int[] place(boolean[][] used, int cs, int rs) {
        for (int row = 0; row + rs <= used.length; row++) {
            for (int col = 0; col + cs <= used[0].length; col++) {
                boolean free = true;
                for (int y = row; y < row + rs && free; y++) for (int x = col; x < col + cs; x++) if (used[y][x]) { free = false; break; }
                if (!free) continue;
                for (int y = row; y < row + rs; y++) for (int x = col; x < col + cs; x++) used[y][x] = true;
                return new int[] {col, row};
            }
        }
        return null;
    }

    static final float UNIT_DP = 116;
    private volatile boolean cardMode;     // one widget card (the card design): its grid may be 1 tile wide
    private float gridX;                   // the grid's left edge in the cell
    private float unitY;                   // a tile's height (its width is the unit; both stretched to fill)

    private RectF cell(int col, int row, int cs, int rs, float unit, float gap) {
        float x = gridX + col * (unit + gap), y = row * (unitY + gap);
        return new RectF(x, y, x + cs * unit + (cs - 1) * gap, y + rs * unitY + (rs - 1) * gap);
    }

    private void card(Canvas c, RectF r) {
        paint.setColor(SURFACE);
        c.drawRoundRect(r, 18 * d, 18 * d, paint);
    }

    // the music tile, every size: each size adds only what still reads at a glance
    private void music(Canvas c, RectF r, int cs, int rs) {
        JSONObject now = media.now();
        boolean has = now.has("title"), playing = now.optInt("state") == 3;
        String title = has ? now.optString("title") : "Nothing playing", artist = now.optString("artist", "");
        String source = now.optString("label", "");
        long pos = now.optLong("position"), dur = now.optLong("duration");
        float progress = dur > 0 ? Math.min(1f, (float) pos / dur) : 0;
        hits.add(new Object[] {r, (Runnable) () -> dash.openPlayer(media)});   // the tile (not its buttons): full player
        float p = 12 * d;

        // any size the phone's counters give: 1 wide = artwork + play; 1 high = a strip (2 wide: compact);
        // 2+ high = the big layout (4+ wide: with times and up next)
        if (cs == 1) {                                             // 1×N: artwork + play/pause
            artwork(c, r, 18 * d);
            float b = 48 * d;
            RectF play = new RectF(r.right - p - b, r.bottom - p - b, r.right - p, r.bottom - p);
            playButton(c, play, playing);
            paint.setColor(TRACK);
            c.drawRect(r.left + 18 * d, r.bottom - 4 * d, r.right - 18 * d, r.bottom, paint);
            paint.setColor(ACCENT);
            c.drawRect(r.left + 18 * d, r.bottom - 4 * d, r.left + 18 * d + (r.width() - 36 * d) * progress, r.bottom, paint);
            return;
        }
        card(c, r);
        if (cs == 2 && rs == 1) {                                  // 2×1: + title, artist
            float a = r.height() - 2 * p;
            artwork(c, new RectF(r.left + p, r.top + p, r.left + p + a, r.top + p + a), 10 * d);
            float b = 48 * d;
            RectF play = new RectF(r.right - p - b, r.centerY() - b / 2, r.right - p, r.centerY() + b / 2);
            playButton(c, play, playing);
            float tx = r.left + p + a + 12 * d, tw = play.left - 10 * d - tx;
            text(c, title, tx, r.centerY() - 2 * d, 15, bold, TEXT, tw);
            text(c, artist, tx, r.centerY() + 18 * d, 13, medium, MUTED, tw);
            return;
        }
        if (rs == 1) {                                             // 3+×1: one strip
            float a = r.height() - 2 * p, b = 52 * d;
            artwork(c, new RectF(r.left + p, r.top + p, r.left + p + a, r.top + p + a), 12 * d);
            RectF next = new RectF(r.right - p - b, r.centerY() - b / 2, r.right - p, r.centerY() + b / 2);
            RectF play = new RectF(next.left - 6 * d - 60 * d, r.centerY() - 30 * d, next.left - 6 * d, r.centerY() + 30 * d);
            RectF prev = new RectF(play.left - 6 * d - b, r.centerY() - b / 2, play.left - 6 * d, r.centerY() + b / 2);
            controls(c, prev, play, next, playing, false);
            float tx = r.left + p + a + 14 * d, tw = prev.left - 12 * d - tx;
            text(c, title, tx, r.centerY() - 10 * d, 17, bold, TEXT, tw);
            text(c, source.isEmpty() ? artist : artist + " · " + source, tx, r.centerY() + 10 * d, 13, medium, MUTED, tw);
            bar(c, tx, r.centerY() + 24 * d, tw, progress);
            return;
        }
        // 2×2 and 4×2: big artwork, source, progress, controls (+ times and the next track at 4×2)
        boolean wide = cs >= 4;
        // 2×2 is laid out from the bottom up (buttons, bar, artist, title) and the artwork gets what is
        // left, so nothing overlaps whatever the tile's height (before: the buttons covered the bar)
        float bottomUp = r.bottom - p - 52 * d - 14 * d - 18 * d - 19 * d - 22 * d;   // the title's top
        float a = wide ? r.height() - 2 * p : Math.max(40 * d, Math.min(r.width() * 0.45f, bottomUp - 10 * d - (r.top + p)));
        RectF art = new RectF(r.left + p, r.top + p, r.left + p + a, r.top + p + a);
        artwork(c, art, 14 * d);
        float tx = wide ? art.right + 16 * d : r.left + p, tw = r.right - p - tx;
        float y = wide ? r.top + p + 14 * d : r.bottom - p - 52 * d - 14 * d - 18 * d - 19 * d;   // 2×2: the title's baseline
        if (!source.isEmpty()) {
            if (wide) text(c, source.toUpperCase(Locale.ROOT), tx, y, 11, bold, LABEL, tw);
            else text(c, source.toUpperCase(Locale.ROOT), art.right + 12 * d, art.bottom - 4 * d, 11, bold, LABEL, r.right - p - art.right - 12 * d);
        }
        if (wide) y += 30 * d;
        text(c, title, tx, y, wide ? 20 : 16, bold, TEXT, tw);
        y += (wide ? 22 : 19) * d;
        text(c, artist, tx, y, wide ? 14 : 13, medium, MUTED, tw);
        y += 18 * d;
        bar(c, tx, y, tw, progress);
        if (wide) {
            y += 16 * d;
            text(c, time(pos), tx, y, 12, medium, LABEL, tw);
            paint.setTextAlign(Paint.Align.RIGHT);
            text(c, time(dur), r.right - p, y, 12, medium, LABEL, tw);
            paint.setTextAlign(Paint.Align.LEFT);
        }
        float bh = 52 * d, by = wide ? r.bottom - p - bh - 26 * d : r.bottom - p - bh;
        float pw = wide ? 100 * d : 84 * d, sw = wide ? 56 * d : 52 * d;
        RectF prev = new RectF(tx, by, tx + sw, by + bh);
        RectF next = new RectF(r.right - p - sw, by, r.right - p, by + bh);
        RectF play = new RectF((prev.right + next.left) / 2 - pw / 2, by, (prev.right + next.left) / 2 + pw / 2, by + bh);
        controls(c, prev, play, next, playing, true);
        if (wide) {
            List<MediaPanel.Item> q = media.queue();
            String upNext = null;
            for (int i = 0; i + 1 < q.size(); i++) if (q.get(i).title.equals(title)) { upNext = q.get(i + 1).title + " — " + q.get(i + 1).subtitle; break; }
            if (upNext != null) text(c, "Up next · " + upNext, tx, r.bottom - p - 4 * d, 13, medium, LABEL, tw);
        }
    }

    // big cards: the day's list; small ones (1×N, N×1): the next thing, centred
    private void today(Canvas c, RectF r) {
        card(c, r);
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.getDefault());
        JSONObject next = null;
        for (int i = 0; i < events.length() && next == null; i++) {
            JSONObject e = events.optJSONObject(i);
            if (e != null && (e.optBoolean("allDay") || e.optLong("end") >= System.currentTimeMillis())) next = e;
        }
        if (r.height() < 150 * d || r.width() < 180 * d) {
            float p = 10 * d;
            paint.setTextAlign(Paint.Align.CENTER);
            text(c, "TODAY", r.centerX(), r.top + p + 11 * d, 11, medium, LABEL, r.width() - 2 * p);
            if (next == null) {
                text(c, "Free", r.centerX(), r.centerY() + 8 * d, 20, bold, TEXT, r.width() - 2 * p);
            } else {
                String when = next.optBoolean("allDay") ? "All day" : hm.format(new Date(next.optLong("begin")));
                float big = Math.max(18, Math.min(30, r.height() * 0.22f / d));
                text(c, when, r.centerX(), r.centerY() + big * 0.30f * d, big, bold, ACCENT, r.width() - 2 * p);
                if (r.height() > 90 * d) text(c, next.optString("title"), r.centerX(), r.centerY() + big * 0.30f * d + 20 * d, 13, medium, TEXT, r.width() - 2 * p);
            }
            paint.setTextAlign(Paint.Align.LEFT);
            return;
        }
        float p = 14 * d, y = r.top + p + 12 * d;
        text(c, "TODAY", r.left + p, y, 13, medium, LABEL, r.width());
        paint.setTextAlign(Paint.Align.RIGHT);
        text(c, new SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(new Date()), r.right - p, y, 13, medium, LABEL, r.width());
        paint.setTextAlign(Paint.Align.LEFT);
        y += 16 * d;
        int shown = 0;
        for (int i = 0; i < events.length() && y + 44 * d < r.bottom - p; i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null) continue;
            if (!e.optBoolean("allDay") && e.optLong("end") < System.currentTimeMillis()) continue;   // over already
            paint.setColor(e.optInt("color", 0xFF4C9AFF) | 0xFF000000);
            c.drawRoundRect(r.left + p, y + 4 * d, r.left + p + 4 * d, y + 40 * d, 2 * d, 2 * d, paint);
            text(c, e.optString("title"), r.left + p + 14 * d, y + 20 * d, 15, bold, TEXT, r.width() - 2 * p - 14 * d);
            String when = e.optBoolean("allDay") ? "all day" : hm.format(new Date(e.optLong("begin"))) + " – " + hm.format(new Date(e.optLong("end")));
            if (!e.optString("place").isEmpty()) when += " · " + e.optString("place");
            text(c, when, r.left + p + 14 * d, y + 38 * d, 13, medium, MUTED, r.width() - 2 * p - 14 * d);
            y += 52 * d;
            shown++;
        }
        if (shown == 0) {
            paint.setTextAlign(Paint.Align.CENTER);
            text(c, "Nothing else today", r.centerX(), r.centerY() + 10 * d, 15, medium, MUTED, r.width() - 2 * p);
            paint.setTextAlign(Paint.Align.LEFT);
        }
    }

    // any size: the icon and the temperature centred and scaled to the card; the place above, high/low
    // below when there is room (wide cards: icon beside the temperature)
    private void weatherTile(Canvas c, RectF r) {
        card(c, r);
        float p = 12 * d;
        if (weather == null) { paint.setTextAlign(Paint.Align.CENTER); text(c, "Weather…", r.centerX(), r.centerY() + 5 * d, 13, medium, LABEL, r.width() - 2 * p); paint.setTextAlign(Paint.Align.LEFT); return; }
        boolean wide = r.width() > r.height() * 1.4f, roomy = r.height() > 150 * d;
        float tempSp = Math.max(22, Math.min(r.height() * (roomy ? 0.30f : 0.36f), (r.width() - 2 * p) * (wide ? 0.22f : 0.34f)) / d);
        float icon = tempSp / 36f;                           // the icon's scale (it is drawn 18 dp across at 1)
        String temp = Math.round(weather.optDouble("temp")) + "°", hilo = Math.round(weather.optDouble("high")) + "° / " + Math.round(weather.optDouble("low")) + "°";
        paint.setTextAlign(Paint.Align.CENTER);
        if (roomy) text(c, weather.optString("place").toUpperCase(Locale.getDefault()), r.centerX(), r.top + p + 12 * d, 12, medium, LABEL, r.width() - 2 * p);
        if (wide) {
            paint.setTypeface(bold);
            paint.setTextSize(tempSp * d);
            float tw = paint.measureText(temp), iw = 26 * d * icon, gap = 10 * d, x0 = r.centerX() - (iw + gap + tw) / 2;
            c.save(); c.scale(icon * 1.4f, icon * 1.4f, x0 + iw / 2, r.centerY()); weatherIcon(c, x0 + iw / 2, r.centerY(), weather.optInt("code"), weather.optBoolean("day", true)); c.restore();
            paint.setTextAlign(Paint.Align.LEFT);
            text(c, temp, x0 + iw + gap, r.centerY() + tempSp * 0.36f * d, tempSp, bold, TEXT, r.width());
        } else {
            float block = 26 * d * icon + 8 * d + tempSp * 0.74f * d, top = r.centerY() - block / 2 - (roomy ? 0 : 0);
            c.save(); c.scale(icon * 1.4f, icon * 1.4f, r.centerX(), top + 13 * d * icon); weatherIcon(c, r.centerX(), top + 13 * d * icon, weather.optInt("code"), weather.optBoolean("day", true)); c.restore();
            text(c, temp, r.centerX(), top + block, tempSp, bold, TEXT, r.width() - 2 * p);
        }
        paint.setTextAlign(Paint.Align.CENTER);
        if (roomy || wide && r.height() > 100 * d) text(c, hilo, r.centerX(), r.bottom - p, 12, medium, MUTED, r.width() - 2 * p);
        paint.setTextAlign(Paint.Align.LEFT);
    }

    private void clock(Canvas c, RectF r) {
        card(c, r);
        float p = 12 * d;
        Date now = new Date();
        // the time centred and as big as the card allows (any size: 1×1 … 2×2 and wider), the date above it
        float timeSp = Math.max(22, Math.min(r.height() * 0.42f, (r.width() - 2 * p) * 0.30f) / d);
        float dateSp = Math.max(11, Math.min(16, timeSp * 0.32f));
        float block = (timeSp * 0.74f + dateSp + 8) * d;     // cap heights + the gap
        float top = r.centerY() - block / 2;
        paint.setTextAlign(Paint.Align.CENTER);
        text(c, new SimpleDateFormat("EEE d", Locale.getDefault()).format(now).toUpperCase(Locale.getDefault()), r.centerX(), top + dateSp * 0.74f * d, dateSp, medium, LABEL, r.width() - 2 * p);
        text(c, new SimpleDateFormat("HH:mm", Locale.getDefault()).format(now), r.centerX(), top + block, timeSp, bold, TEXT, r.width() - 2 * p);
        paint.setTextAlign(Paint.Align.LEFT);
    }

    // wide enough: artwork + title + artist; small: the title (and artist) centred
    private void upNext(Canvas c, RectF r) {
        card(c, r);
        hits.add(new Object[] {r, (Runnable) () -> dash.openPlayer(media)});
        float p = 12 * d;
        List<MediaPanel.Item> q = media.queue();
        String title = media.now().optString("title", null);
        MediaPanel.Item next = null;
        for (int i = 0; i + 1 < q.size(); i++) if (q.get(i).title.equals(title)) { next = q.get(i + 1); break; }
        boolean small = r.width() < 200 * d || r.height() < 90 * d;
        if (small || next == null) {
            paint.setTextAlign(Paint.Align.CENTER);
            text(c, "UP NEXT", r.centerX(), r.top + p + 11 * d, 11, medium, LABEL, r.width() - 2 * p);
            if (next == null) text(c, q.isEmpty() ? "No queue" : "End of queue", r.centerX(), r.centerY() + 6 * d, 15, medium, MUTED, r.width() - 2 * p);
            else {
                text(c, next.title, r.centerX(), r.centerY() + 4 * d, 15, bold, TEXT, r.width() - 2 * p);
                if (r.height() > 90 * d) text(c, next.subtitle, r.centerX(), r.centerY() + 22 * d, 12, medium, MUTED, r.width() - 2 * p);
            }
            paint.setTextAlign(Paint.Align.LEFT);
            return;
        }
        text(c, "UP NEXT", r.left + p, r.top + p + 12 * d, 12, medium, LABEL, r.width());
        float top = r.top + p + 20 * d, a = Math.min(Math.min(r.bottom - p - top, 120 * d), r.width() * 0.4f);
        float ay = (top + r.bottom - p) / 2 - a / 2;            // centred under the label
        RectF art = new RectF(r.left + p, ay, r.left + p + a, ay + a);
        if (next.art != null) roundBitmap(c, next.art, art, 8 * d);
        else { paint.setColor(SURFACE2); c.drawRoundRect(art, 8 * d, 8 * d, paint); }
        float tx = art.right + 10 * d, tw = r.right - p - tx;
        text(c, next.title, tx, art.centerY() - 2 * d, 15, bold, TEXT, tw);
        text(c, next.subtitle, tx, art.centerY() + 16 * d, 13, medium, MUTED, tw);
    }

    // starred contacts: photo (or initial) in a circle, tap = call
    private static final int[] AVATAR = {0xFF23415E, 0xFF4A3A23, 0xFF2E4A3A, 0xFF3B2A55};

    // the starred contacts as round avatars, as big as the card allows, centred; tap = call
    private void favorites(Canvas c, RectF r) {
        card(c, r);
        float p = 12 * d;
        boolean label = r.height() > 100 * d;
        paint.setTextAlign(Paint.Align.CENTER);
        if (label) text(c, "FAVORITES", r.centerX(), r.top + p + 11 * d, 11, medium, LABEL, r.width() - 2 * p);
        if (people.length() == 0) { text(c, "Star contacts", r.centerX(), r.centerY() + 5 * d, 13, medium, MUTED, r.width() - 2 * p); paint.setTextAlign(Paint.Align.LEFT); return; }
        paint.setTextAlign(Paint.Align.LEFT);
        float top = label ? r.top + p + 20 * d : r.top + p, gap = 10 * d;
        float size = Math.max(28 * d, Math.min(72 * d, Math.min(r.bottom - p - top, r.width() - 2 * p)));
        int n = Math.max(1, Math.min(people.length(), (int) ((r.width() - 2 * p + gap) / (size + gap))));
        float x = r.centerX() - (n * size + (n - 1) * gap) / 2, y = (top + r.bottom - p) / 2 - size / 2;
        for (int i = 0; i < n; i++) {
            JSONObject o = people.optJSONObject(i);
            RectF a = new RectF(x, y, x + size, y + size);
            Bitmap ph = photos.get(o.optString("number"));
            if (ph != null) {
                c.save(); Path cp = new Path(); cp.addOval(a, Path.Direction.CW); c.clipPath(cp); c.drawBitmap(ph, null, a, paint); c.restore();
            } else {
                paint.setColor(AVATAR[i % AVATAR.length]);
                c.drawOval(a, paint);
                paint.setTextAlign(Paint.Align.CENTER);
                String name = o.optString("name");
                text(c, name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.getDefault()), a.centerX(), a.centerY() + size * 0.17f, size * 0.42f / d, bold, TEXT, size);
                paint.setTextAlign(Paint.Align.LEFT);
            }
            String number = o.optString("number");
            hits.add(new Object[] {a, (Runnable) () -> command(jsonOf("op", "call", "number", number))});
            x += size + gap;
        }
    }

    // tap: start / stop; shows how long the car has been parked
    // centred: the time parked (scaled to the card), or a P and "Start timer"; tap toggles
    private void parking(Canvas c, RectF r) {
        card(c, r);
        float p = 12 * d;
        boolean parked = parkedSince > 0, roomy = r.height() > 100 * d;
        paint.setTextAlign(Paint.Align.CENTER);
        if (roomy) text(c, parked ? "PARKED" : "PARKING", r.centerX(), r.top + p + 11 * d, 11, medium, parked ? ACCENT : LABEL, r.width() - 2 * p);
        float big = Math.max(20, Math.min(r.height() * 0.30f, (r.width() - 2 * p) * 0.30f) / d);
        if (parked) {
            long min = (System.currentTimeMillis() - parkedSince) / 60_000;
            text(c, min / 60 + ":" + String.format(Locale.ROOT, "%02d", min % 60), r.centerX(), r.centerY() + big * 0.36f * d, big, bold, TEXT, r.width() - 2 * p);
            if (roomy) text(c, "tap to stop", r.centerX(), r.bottom - p, 12, medium, LABEL, r.width() - 2 * p);
        } else {
            text(c, "P", r.centerX(), r.centerY() + big * 0.36f * d - (roomy ? 8 * d : 0), big, bold, TEXT, r.width() - 2 * p);
            if (roomy) text(c, "Start timer", r.centerX(), r.bottom - p, 13, bold, MUTED, r.width() - 2 * p);
        }
        paint.setTextAlign(Paint.Align.LEFT);
        hits.add(new Object[] {r, (Runnable) () -> new Thread(() -> {
            try {
                long started = link.call(jsonOf("op", "parking", "toggle", "true")).optLong("started");
                dash.post(() -> { parkedSince = started; redraw(); });
            } catch (Exception ignored) { }
        }).start()});
    }

    private static JSONObject jsonOf(String... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < kv.length; i += 2) {
                String v = kv[i + 1];
                Object val = v.equals("true") ? (Object) Boolean.TRUE : v;          // phone numbers stay strings
                o.put(kv[i], val);
            }
        } catch (Exception ignored) { }
        return o;
    }

    // ---- pieces ---------------------------------------------------------------------------------

    private void artwork(Canvas c, RectF r, float radius) {
        Bitmap art = media.nowArt();
        if (art != null) roundBitmap(c, art, r, radius);
        else { paint.setColor(ART); c.drawRoundRect(r, radius, radius, paint); }
    }

    private void controls(Canvas c, RectF prev, RectF play, RectF next, boolean playing, boolean boxed) {
        if (boxed) {
            paint.setColor(SURFACE2);
            c.drawRoundRect(prev, 14 * d, 14 * d, paint);
            c.drawRoundRect(next, 14 * d, 14 * d, paint);
        }
        paint.setColor(ACCENT);
        if (boxed) c.drawRoundRect(play, 14 * d, 14 * d, paint); else c.drawOval(play, paint);
        playGlyph(c, play.centerX(), play.centerY(), playing);
        paint.setColor(TEXT);
        float cy = prev.centerY();
        c.drawRect(prev.centerX() - 9 * d, cy - 9 * d, prev.centerX() - 6 * d, cy + 9 * d, paint);
        triangle(c, prev.centerX() + 8 * d, cy, 14 * d, false);
        triangle(c, next.centerX() - 8 * d, cy, 14 * d, true);
        c.drawRect(next.centerX() + 6 * d, cy - 9 * d, next.centerX() + 9 * d, cy + 9 * d, paint);
        hits.add(new Object[] {prev, (Runnable) () -> media.control("prev")});
        hits.add(new Object[] {play, (Runnable) () -> media.control(playing ? "pause" : "play")});
        hits.add(new Object[] {next, (Runnable) () -> media.control("next")});
    }

    private void playButton(Canvas c, RectF r, boolean playing) {
        paint.setColor(ACCENT);
        c.drawOval(r, paint);
        playGlyph(c, r.centerX(), r.centerY(), playing);
        hits.add(new Object[] {r, (Runnable) () -> media.control(playing ? "pause" : "play")});
    }

    private void playGlyph(Canvas c, float cx, float cy, boolean playing) {
        paint.setColor(BG);
        if (playing) {
            c.drawRect(cx - 8 * d, cy - 10 * d, cx - 3 * d, cy + 10 * d, paint);
            c.drawRect(cx + 3 * d, cy - 10 * d, cx + 8 * d, cy + 10 * d, paint);
        } else {
            triangle(c, cx - 6 * d, cy, 16 * d, true);
        }
    }

    private void bar(Canvas c, float x, float y, float width, float progress) {
        paint.setColor(TRACK);
        c.drawRoundRect(x, y, x + width, y + 4 * d, 2 * d, 2 * d, paint);
        paint.setColor(ACCENT);
        c.drawRoundRect(x, y, x + width * progress, y + 4 * d, 2 * d, 2 * d, paint);
    }

    // WMO weather codes → sun (moon at night), cloud, rain, snow (storm counts as rain here)
    private void weatherIcon(Canvas c, float cx, float cy, int code, boolean day) {
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(2 * d);
        line.setStrokeCap(Paint.Cap.ROUND);
        float s = 9 * d;
        if (code <= 1 && !day) {                             // clear night: a crescent
            Path moon = new Path(), bite = new Path();
            moon.addCircle(cx, cy, s * 0.8f, Path.Direction.CW);
            bite.addCircle(cx + s * 0.45f, cy - s * 0.3f, s * 0.7f, Path.Direction.CW);
            moon.op(bite, Path.Op.DIFFERENCE);
            paint.setColor(MUTED);
            c.drawPath(moon, paint);
            return;
        }
        if (code <= 1) {
            line.setColor(ACCENT);
            c.drawCircle(cx, cy, s * 0.55f, line);
            for (int i = 0; i < 8; i++) {
                double a = Math.PI * i / 4;
                c.drawLine(cx + (float) Math.cos(a) * s * 0.85f, cy + (float) Math.sin(a) * s * 0.85f,
                        cx + (float) Math.cos(a) * s * 1.15f, cy + (float) Math.sin(a) * s * 1.15f, line);
            }
            return;
        }
        line.setColor(MUTED);
        Path cloud = new Path();
        cloud.addCircle(cx - s * 0.4f, cy + s * 0.1f, s * 0.45f, Path.Direction.CW);
        cloud.addCircle(cx + s * 0.25f, cy - s * 0.15f, s * 0.6f, Path.Direction.CW);
        c.drawPath(cloud, line);
        if (code >= 51) {
            line.setColor(code >= 71 && code <= 77 ? TEXT : 0xFF4C9AFF);
            for (int i = -1; i <= 1; i++) c.drawLine(cx + i * s * 0.5f, cy + s * 0.75f, cx + i * s * 0.5f - s * 0.15f, cy + s * 1.1f, line);
        }
    }

    private static String time(long ms) {
        long s = ms / 1000;
        return s / 60 + ":" + String.format(Locale.ROOT, "%02d", s % 60);
    }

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
}
