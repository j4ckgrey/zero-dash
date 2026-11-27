package com.j4ckgrey.zerodash;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The car screen in the phone app: its tile grid with every card on it (the 10-26 redesign).
 * Drag a card: drop on a free spot = it moves there, on another card = they swap. Tap = its options.
 * The Add sheet drags new cards in through {@link #hover} / {@link #drop}.
 */
final class Board extends View {
    interface Listener {
        void changed();                                    // a card moved / swapped / was added: save
        void tapped(JSONObject card);
        String label(String pkg);
    }

    private final float d;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private JSONObject layout;
    private Listener listener;
    private final int slop;

    // geometry (onDraw): the grid's left/top, one tile's pitch, the gap
    private float gx, gy, pitchX, pitchY, gap;

    // dragging a card of the board
    private JSONObject dragging;
    private float downX, downY, fingerX, fingerY, grabDx, grabDy;
    private boolean moved;

    // a card from the Add sheet hovering over the board
    private JSONObject hoverContent;
    private float hoverX, hoverY;

    Board(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        text.setTypeface(Ui.face(c, 700));
    }

    void set(JSONObject layout, Listener l) { this.layout = layout; this.listener = l; invalidate(); }

    private JSONArray cards() { JSONArray a = layout == null ? null : layout.optJSONArray("cards"); return a == null ? new JSONArray() : a; }
    private int cols() { return layout == null ? 10 : Layout.cols(layout); }
    private int rows() { return layout == null ? 5 : Layout.rows(layout); }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        float pad = 6 * d, g = 4 * d, bar = 24 * d;
        float px = (w - 2 * pad + g) / cols();
        int h = Math.round(2 * pad + px * rows() - g + bar);           // square tiles, as on the car
        setMeasuredDimension(w, h);
    }

    private RectF rectOf(int col, int row, int w, int h) {
        return new RectF(gx + col * pitchX, gy + row * pitchY, gx + (col + w) * pitchX - gap, gy + (row + h) * pitchY - gap);
    }

    private RectF rectOf(JSONObject c) { return rectOf(c.optInt("col"), c.optInt("row"), c.optInt("w", 1), c.optInt("h", 1)); }

    @Override protected void onDraw(Canvas c) {
        float pad = 6 * d, bar = 24 * d;
        gap = 4 * d;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Ui.DEEP);
        c.drawRoundRect(0, 0, getWidth(), getHeight(), 18 * d, 18 * d, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1 * d);
        paint.setColor(Ui.RAISED);
        c.drawRoundRect(0.5f * d, 0.5f * d, getWidth() - 0.5f * d, getHeight() - 0.5f * d, 18 * d, 18 * d, paint);
        paint.setStyle(Paint.Style.FILL);
        gx = pad;
        gy = pad;
        pitchX = (getWidth() - 2 * pad + gap) / cols();
        pitchY = (getHeight() - 2 * pad - bar + gap) / rows();
        // the empty grid, faintly
        paint.setColor(0x0EFFFFFF);
        for (int r = 0; r < rows(); r++) for (int k = 0; k < cols(); k++) c.drawRoundRect(rectOf(k, r, 1, 1), 6 * d, 6 * d, paint);
        // the bar: the drawer button, the clock
        paint.setColor(Ui.RAISED);
        c.drawRoundRect(pad, getHeight() - bar + 4 * d, pad + 24 * d, getHeight() - 6 * d, 5 * d, 5 * d, paint);
        JSONArray cards = cards();
        JSONObject target = dragging != null && moved ? cardAt(fingerX, fingerY, dragging) : hoverContent != null ? cardAt(hoverX, hoverY, null) : null;
        for (int i = 0; i < cards.length(); i++) {
            JSONObject card = cards.optJSONObject(i);
            if (card == dragging && moved) {                  // its spot while it is held: an outline
                dashed(c, rectOf(card), Ui.LINE);
                continue;
            }
            drawCard(c, card, rectOf(card), card == target);
        }
        // where it would land
        if (dragging != null && moved && target == null) {
            int[] at = snap(fingerX - grabDx, fingerY - grabDy);
            int w = dragging.optInt("w"), h = dragging.optInt("h");
            if (Layout.fits(cards, cols(), rows(), at[0], at[1], w, h, dragging.optString("id"))) landing(c, rectOf(at[0], at[1], w, h));
        }
        if (hoverContent != null && target == null) {
            int[] f = fitUnder(hoverContent, hoverX, hoverY);
            if (f != null) landing(c, rectOf(f[0], f[1], f[2], f[3]));
        }
        // the held card, lifted, under the finger
        if (dragging != null && moved) {
            RectF r = rectOf(dragging);
            r.offsetTo(fingerX - grabDx, fingerY - grabDy);
            paint.setColor(0x66000000);
            c.drawRoundRect(r.left + 3 * d, r.top + 8 * d, r.right + 3 * d, r.bottom + 8 * d, 10 * d, 10 * d, paint);
            drawCard(c, dragging, r, false);
            Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(2 * d);
            ring.setColor(Ui.ACCENT);
            c.drawRoundRect(r, 10 * d, 10 * d, ring);
        }
    }

    private void landing(Canvas c, RectF r) {
        paint.setColor(0x33FFB020);
        c.drawRoundRect(r, 10 * d, 10 * d, paint);
        dashed(c, r, Ui.ACCENT);
    }

    private void dashed(Canvas c, RectF r, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f * d);
        p.setColor(color);
        p.setPathEffect(new DashPathEffect(new float[] {5 * d, 4 * d}, 0));
        c.drawRoundRect(r, 10 * d, 10 * d, p);
    }

    private void drawCard(Canvas c, JSONObject card, RectF r, boolean target) {
        String type = card.optString("type");
        boolean app = type.equals("app"), media = type.equals("media");
        paint.setColor(app ? 0xFF18222C : media ? 0xFF2A2214 : Icons.tint(card.optString("kind")));
        c.drawRoundRect(r, 10 * d, 10 * d, paint);
        float icon = Math.min(Math.min(r.width(), r.height()) * 0.42f, 34 * d);
        Bitmap bmp = app ? Icons.app(getContext(), card.optString("pkg"), Math.round(icon)) : Icons.widget(media ? "media" : card.optString("kind"), Math.round(icon));
        String name = app ? (listener == null ? card.optString("pkg") : listener.label(card.optString("pkg"))) : Icons.name(media ? "media" : card.optString("kind"));
        boolean big = r.height() > icon + 26 * d;
        float iy = big ? r.centerY() - icon / 2 - 7 * d : r.centerY() - icon / 2;
        c.drawBitmap(bmp, r.centerX() - icon / 2, iy, null);
        if (big) {
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(11 * d);
            text.setColor(Ui.TEXT);
            CharSequence s = TextUtils.ellipsize(name, new android.text.TextPaint(text), r.width() - 8 * d, TextUtils.TruncateAt.END);
            c.drawText(s, 0, s.length(), r.centerX(), iy + icon + 15 * d, text);
            if (app || media) {
                text.setTextSize(9.5f * d);
                text.setColor(Ui.MUTED);
                c.drawText(card.optInt("w") + "×" + card.optInt("h"), r.centerX(), iy + icon + 28 * d, text);
            }
        }
        if (target) {
            paint.setColor(0x26FFB020);
            c.drawRoundRect(r, 10 * d, 10 * d, paint);
            Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(3 * d);
            ring.setColor(Ui.ACCENT);
            c.drawRoundRect(r, 10 * d, 10 * d, ring);
        }
    }

    /** the card under a point (local px), but not {@code except} */
    private JSONObject cardAt(float x, float y, JSONObject except) {
        JSONArray cards = cards();
        for (int i = 0; i < cards.length(); i++) {
            JSONObject c = cards.optJSONObject(i);
            if (c != except && rectOf(c).contains(x, y)) return c;
        }
        return null;
    }

    /** where a new card of this content would go with the finger at x,y: {col, row, w, h} or null */
    private int[] fitUnder(JSONObject content, float x, float y) {
        int col = (int) Math.floor((x - gx) / pitchX), row = (int) Math.floor((y - gy) / pitchY);
        if (col < 0 || row < 0 || col >= cols() || row >= rows()) return null;
        return Layout.fitAround(cards(), cols(), rows(), col, row, Layout.sizes(content.optString("type")));
    }

    /** the tile nearest to a card's top-left at x,y */
    private int[] snap(float x, float y) {
        return new int[] {Math.round((x - gx) / pitchX), Math.round((y - gy) / pitchY)};
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = cardAt(x, y, null);
                if (dragging == null) return false;
                getParent().requestDisallowInterceptTouchEvent(true);    // the page must not scroll under the finger
                downX = fingerX = x;
                downY = fingerY = y;
                RectF r = rectOf(dragging);
                grabDx = x - r.left;
                grabDy = y - r.top;
                moved = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragging == null) return false;
                fingerX = x;
                fingerY = y;
                if (!moved && Math.hypot(x - downX, y - downY) > slop) moved = true;
                if (moved) invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging == null) return false;
                JSONObject card = dragging;
                dragging = null;
                if (!moved) { invalidate(); if (listener != null) listener.tapped(card); return true; }
                dropMoved(card, x, y);
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                dragging = null;
                invalidate();
                return true;
            default:
                return true;
        }
    }

    // a board card let go: onto another card = swap them, onto a free spot = move it there
    private void dropMoved(JSONObject card, float x, float y) {
        try {
            JSONArray cards = cards();
            JSONObject other = cardAt(x, y, card);
            if (other != null) {
                swap(card, other);
            } else {
                int[] at = snap(x - grabDx, y - grabDy);
                if (!Layout.fits(cards, cols(), rows(), at[0], at[1], card.optInt("w"), card.optInt("h"), card.optString("id"))) return;
                card.put("col", at[0]).put("row", at[1]);
            }
            if (listener != null) listener.changed();
        } catch (Exception ignored) { }
    }

    /**
     * Two cards swap. The same size: they trade places. Else they trade what they show, and each
     * keeps to its kind's size: a widget shrinks to widget size, an app grows to the app minimum
     * where there is room.
     */
    private void swap(JSONObject a, JSONObject b) throws Exception {
        if (a.optInt("w") == b.optInt("w") && a.optInt("h") == b.optInt("h")) {
            int ac = a.optInt("col"), ar = a.optInt("row");
            a.put("col", b.optInt("col")).put("row", b.optInt("row"));
            b.put("col", ac).put("row", ar);
            return;
        }
        JSONObject ca = Layout.contentOf(a), cb = Layout.contentOf(b);
        Layout.putContent(a, cb);
        Layout.putContent(b, ca);
        fitKind(a);
        fitKind(b);
    }

    private void fitKind(JSONObject c) throws Exception {
        if (c.optString("type").equals("widget")) { c.put("w", Math.min(c.optInt("w"), Layout.WIDGET_W)).put("h", Math.min(c.optInt("h"), Layout.WIDGET_H)); return; }
        int w = Math.max(c.optInt("w"), Layout.APP_MIN_W), h = Math.max(c.optInt("h"), Layout.APP_MIN_H);
        if (Layout.fits(cards(), cols(), rows(), c.optInt("col"), c.optInt("row"), w, h, c.optString("id"))) c.put("w", w).put("h", h);
    }

    // ---- a new card dragged in from the Add sheet (raw screen coordinates) ------------------------

    private float[] local(float rawX, float rawY) {
        int[] at = new int[2];
        getLocationOnScreen(at);
        return new float[] {rawX - at[0], rawY - at[1]};
    }

    boolean isOver(float rawX, float rawY) {
        float[] l = local(rawX, rawY);
        return l[0] >= 0 && l[1] >= 0 && l[0] < getWidth() && l[1] < getHeight();
    }

    void hover(JSONObject content, float rawX, float rawY) {
        float[] l = local(rawX, rawY);
        boolean over = l[0] >= 0 && l[1] >= 0 && l[0] < getWidth() && l[1] < getHeight();
        hoverContent = over ? content : null;
        hoverX = l[0];
        hoverY = l[1];
        invalidate();
    }

    void clearHover() { hoverContent = null; invalidate(); }

    /** let go over the board: onto a card = it shows this instead, onto a free spot = a new card */
    boolean drop(JSONObject content, float rawX, float rawY) {
        hoverContent = null;
        float[] l = local(rawX, rawY);
        try {
            JSONArray cards = cards();
            JSONObject over = cardAt(l[0], l[1], null);
            if (over != null) {
                Layout.setCard(layout, over.optString("id"), content);
            } else {
                int[] f = fitUnder(content, l[0], l[1]);          // the biggest size that fits there
                if (f == null) { invalidate(); return false; }
                JSONObject c = Layout.card(content.optString("type"), content.has("pkg") ? content.optString("pkg") : content.optString("kind", null), f[0], f[1], f[2], f[3]);
                cards.put(c);
            }
            invalidate();
            if (listener != null) listener.changed();
            return true;
        } catch (Exception e) {
            invalidate();
            return false;
        }
    }
}
