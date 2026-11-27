package com.j4ckgrey.zerodash;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The car dashboard the user designs in this app (DashboardActivity):
 *   {"orientation": "columns" | "rows",       columns: side by side, each split top/bottom;
 *                                              rows: stacked, each split left/right
 *    "columns": [{"weight": w, "cells": [cell, cell?]}, …],   1–3 groups ("columns" also for rows)
 *    cell = {"type": "app", "pkg": …} | {"type": "media"} | {"type": "empty"}
 *         | {"type": "widgets", "id": …, "widgets": [{"id", "kind", "size": "CxR", "col", "row"}, …]}
 *    each cell may carry "weight" (its share of the split, default 1)}
 * col/row = a tile's top-left cell on its widgets cell's 4-column grid (missing = Dash packs it first-fit).
 * Dash reads it every 2 s (op "layout") and reports each widgets cell's real grid back (op "setgrid").
 */
final class Layout {
    /** kind, label, the sizes it can take (first = default), a one-line description. */
    static final Object[][] KINDS = {
        {"music", "Now playing", new String[] {"4x2", "4x1", "2x2", "2x1", "1x1"}, "Whatever plays, with controls"},
        {"today", "Today", new String[] {"2x2", "2x1", "1x1"}, "Your calendar for today"},
        {"weather", "Weather", new String[] {"1x1", "2x1"}, "Where you are, now"},
        {"clock", "Clock", new String[] {"1x1", "2x1"}, "Time and date"},
        {"upnext", "Up next", new String[] {"2x1", "4x1"}, "The next track in the queue"},
        {"favorites", "Favorites", new String[] {"2x1", "4x1"}, "Starred contacts, tap to call"},
        {"parking", "Parking timer", new String[] {"1x1", "2x1"}, "How long the car has been parked"},
    };

    /** Templates: name, label, the groups' weights. */
    static final Object[][] TEMPLATES = {
        {"one", "Full", new int[] {1}},
        {"halves", "Halves", new int[] {1, 1}},
        {"wideFirst", "⅔ + ⅓", new int[] {2, 1}},
        {"wideLast", "⅓ + ⅔", new int[] {1, 2}},
        {"thirds", "Thirds", new int[] {1, 1, 1}},
    };

    /** The car screen's ONE tile grid (Dash reports it, op setscreen): every cell is whole tiles of it. 0 = not yet. */
    static volatile int screenCols, screenRows;

    /** Kept across restarts of this app (Dash only reports it when it changes). */
    static void saveScreen(Context ctx, int cols, int rows) {
        screenCols = cols;
        screenRows = rows;
        ctx.getSharedPreferences("car", Context.MODE_PRIVATE).edit().putInt("screenCols", cols).putInt("screenRows", rows).apply();
    }

    static void loadScreen(Context ctx) {
        if (screenCols > 0) return;
        screenCols = ctx.getSharedPreferences("car", Context.MODE_PRIVATE).getInt("screenCols", 0);
        screenRows = ctx.getSharedPreferences("car", Context.MODE_PRIVATE).getInt("screenRows", 0);
    }

    /** Weights → whole tiles: each at least 1, all of them {@code n} together (Dash.tiles, the same). */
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
        while (left > 0) {
            int best = 0;
            for (int i = 1; i < k; i++) if (rest[i] > rest[best]) best = i;
            out[best]++;
            rest[best] = -1;
            left--;
        }
        while (left < 0) {
            int big = 0;
            for (int i = 1; i < k; i++) if (out[i] > out[big]) big = i;
            if (out[big] <= 1) break;
            out[big]--;
            left++;
        }
        return out;
    }

    /** The car's widget grids as Dash reported them: {"screenAspect", "cells": {id: {cols, rows}}}. */
    static volatile JSONObject grid;

    /** {cols, rows} of a widgets cell's grid in the car, or null before it reported. */
    static int[] gridOf(String cellId) {
        JSONObject g = grid;
        if (g == null || cellId == null) return null;
        JSONObject cells = g.optJSONObject("cells"), c = cells == null ? null : cells.optJSONObject(cellId);
        return c == null ? null : new int[] {c.optInt("cols", 4), c.optInt("rows", 3)};
    }

    /** Change the template, keeping the groups' cells in order where they still fit. */
    static void applyTemplate(JSONObject layout, int[] weights) throws Exception {
        JSONArray old = layout.getJSONArray("columns"), cols = new JSONArray();
        for (int i = 0; i < weights.length; i++) {
            JSONObject c = i < old.length() ? old.getJSONObject(i) : null;
            JSONArray cells = c != null ? c.getJSONArray("cells") : new JSONArray().put(new JSONObject().put("type", "empty"));
            // more groups than before: the extra one starts empty; fewer: their contents are dropped
            cols.put(new JSONObject().put("weight", weights[i]).put("cells", cells));
        }
        layout.put("columns", cols);
    }

    static JSONObject load(Context ctx) throws Exception {
        String saved = ctx.getSharedPreferences("car", Context.MODE_PRIVATE).getString("layout", null);
        JSONObject o;
        if (saved == null) {
            // nothing designed yet: the map and four widgets
            o = new JSONObject().put("cards", preset("cards", NAV_DEFAULT, null)).put("grid", grid(10, 5));
            save(ctx, o);
            return o;
        }
        if (saved.trim().startsWith("[")) o = new JSONObject().put("widgets", new JSONArray(saved));   // the first version: a list
        else o = new JSONObject(saved);
        if (o.has("cards")) return o;                    // the card design (2026-10-26)
        if (!o.has("orientation")) o.put("orientation", "columns");
        if (!o.has("columns")) {
            // from the earlier mode/side/second settings (or nothing): the map ⅔ next to the widgets ⅓
            String nav = o.optString("nav", "com.google.android.apps.maps"), mode = o.optString("mode", "split");
            JSONObject navCell = new JSONObject().put("type", "app").put("pkg", nav);
            JSONObject second = o.optString("second").equals("app") && !o.optString("secondApp").isEmpty()
                    ? new JSONObject().put("type", "app").put("pkg", o.optString("secondApp")) : new JSONObject().put("type", "widgets");
            JSONArray cols = new JSONArray();
            if (mode.equals("map")) cols.put(column(1, navCell));
            else if (mode.equals("widgets")) cols.put(column(1, second));
            else if (o.optString("side").equals("right")) cols.put(column(1, second)).put(column(2, navCell));
            else cols.put(column(2, navCell)).put(column(1, second));
            o.put("columns", cols);
            for (String k : new String[] {"mode", "side", "nav", "second", "secondApp"}) o.remove(k);
        }
        // tiles live in their widgets cell now; the old global list goes to the first one
        JSONArray global = o.optJSONArray("widgets");
        o.remove("widgets");
        int n = 0;
        boolean made = false;                                // ids made up here are saved, so they stay the same
        for (JSONObject cell : widgetCells(o)) {
            if (!cell.has("id")) { cell.put("id", "w" + (n++) + "-" + Long.toHexString(System.nanoTime() & 0xffff)); made = true; }
            if (!cell.has("widgets")) {
                cell.put("widgets", global != null ? global : defaultTiles());
                global = new JSONArray();                    // only the first one inherits them
            }
            JSONArray kept = new JSONArray(), all = cell.getJSONArray("widgets");
            for (int i = 0; i < all.length(); i++) {
                JSONObject w = all.getJSONObject(i);
                if (!w.optBoolean("on", true)) continue;      // switched off in the list editor: gone now
                w.remove("on");
                if (!w.has("id")) { w.put("id", w.getString("kind") + "-" + i + "-" + Long.toHexString(System.nanoTime() & 0xffff)); made = true; }
                kept.put(w);
            }
            cell.put("widgets", kept);
        }
        // the columns design of 10-25 becomes cards, once
        JSONObject c = toCards(o);
        save(ctx, c);
        return c;
    }

    // ---- cards (2026-10-26): every app and widget is a card on the car screen's tile grid ---------
    //   {"cards": [{"id", "type": "app"|"widget"|"media", "pkg" | "kind", "col", "row", "w", "h"}],
    //    "grid": {"cols", "rows"} (the grid the cards were placed on), "music", "floating"}
    // Widgets are WIDGET_W × WIDGET_H by default and shrink to fit a smaller free spot (down to 1 × 1);
    // apps and the music player at least APP_MIN_W × APP_MIN_H.

    static final int WIDGET_W = 2, WIDGET_H = 2, APP_MIN_W = 3, APP_MIN_H = 2;
    static final String NAV_DEFAULT = "com.google.android.apps.maps";

    static JSONObject grid(int cols, int rows) throws Exception { return new JSONObject().put("cols", cols).put("rows", rows); }

    static int cols(JSONObject l) { JSONObject g = l.optJSONObject("grid"); return g != null ? g.optInt("cols", 10) : screenCols > 0 ? screenCols : 10; }
    static int rows(JSONObject l) { JSONObject g = l.optJSONObject("grid"); return g != null ? g.optInt("rows", 5) : screenRows > 0 ? screenRows : 5; }

    static String newId() { return "c" + Long.toHexString(System.nanoTime() & 0xffffff); }

    static JSONObject card(String type, String what, int col, int row, int w, int h) throws Exception {
        JSONObject c = new JSONObject().put("id", newId()).put("type", type).put("col", col).put("row", row).put("w", w).put("h", h);
        if (type.equals("app")) c.put("pkg", what);
        if (type.equals("widget")) c.put("kind", what);
        return c;
    }

    /** The ready layouts: "cards" (map + four widgets), "map", "two" (two apps), "music" (map + the player). */
    static JSONArray preset(String name, String nav, String second) throws Exception {
        if (nav == null) nav = NAV_DEFAULT;
        JSONArray a = new JSONArray();
        switch (name) {
            case "map":
                a.put(card("app", nav, 0, 0, 10, 5));
                break;
            case "two":
                a.put(card("app", nav, 0, 0, 5, 5));
                if (second != null) a.put(card("app", second, 5, 0, 5, 5));
                break;
            case "music":
                a.put(card("app", nav, 0, 0, 6, 5));
                a.put(card("media", null, 6, 0, 4, 5));
                break;
            default:
                a.put(card("app", nav, 0, 0, 6, 5));
                a.put(card("widget", "music", 6, 0, 2, 2));
                a.put(card("widget", "weather", 8, 0, 2, 2));
                a.put(card("widget", "clock", 6, 2, 2, 2));
                a.put(card("widget", "today", 8, 2, 2, 2));
        }
        return a;
    }

    /** Whether a w×h card fits at col,row: inside the grid, over no card but {@code except}. */
    static boolean fits(JSONArray cards, int cols, int rows, int col, int row, int w, int h, String except) {
        if (col < 0 || row < 0 || col + w > cols || row + h > rows) return false;
        for (int i = 0; i < cards.length(); i++) {
            JSONObject c = cards.optJSONObject(i);
            if (c.optString("id").equals(except)) continue;
            int cc = c.optInt("col"), cr = c.optInt("row"), cw = c.optInt("w"), ch = c.optInt("h");
            if (col < cc + cw && cc < col + w && row < cr + ch && cr < row + h) return false;
        }
        return true;
    }

    /** the sizes a new card of this type tries, biggest first */
    static int[][] sizes(String type) {
        if ("widget".equals(type)) return new int[][] {{WIDGET_W, WIDGET_H}, {2, 1}, {1, 2}, {1, 1}};
        return new int[][] {{4, 5}, {4, 4}, {4, 3}, {3, 3}, {APP_MIN_W, APP_MIN_H}};
    }

    static int minW(String type) { return "widget".equals(type) ? 1 : APP_MIN_W; }
    static int minH(String type) { return "widget".equals(type) ? 1 : APP_MIN_H; }

    /** {col, row, w, h}: the biggest of the sizes that fits free over the tile at col,row, or null */
    static int[] fitAround(JSONArray cards, int cols, int rows, int col, int row, int[][] sizes) {
        for (int[] s : sizes)
            for (int dy = 0; dy < s[1]; dy++)
                for (int dx = 0; dx < s[0]; dx++)
                    if (fits(cards, cols, rows, col - dx, row - dy, s[0], s[1], null)) return new int[] {col - dx, row - dy, s[0], s[1]};
        return null;
    }

    /**
     * Grow a card by one tile ("w": right, or left at the screen's edge; "h": down, or up) and make
     * room: each card in the way shrinks away (if it stays at its minimum), else is pushed one tile on,
     * else moves to a free spot (a widget may shrink to fit). Nothing changes if there is no way.
     * {@code apply} false = only ask whether it would work.
     */
    static boolean grow(JSONObject layout, String id, String key, boolean apply) {
        try {
            int cols = cols(layout), rows = rows(layout);
            JSONArray cards = new JSONArray(layout.getJSONArray("cards").toString());   // a copy: all or nothing
            JSONObject t = findCard(cards, id);
            if (t == null) return false;
            boolean horiz = key.equals("w");
            int col = t.optInt("col"), row = t.optInt("row"), w = t.optInt("w"), h = t.optInt("h");
            int dx = 0, dy = 0;                               // the direction it grows: +1 right/down, -1 left/up
            if (horiz) {
                if (col + w < cols) dx = 1; else if (col > 0) dx = -1; else return false;
                t.put("w", w + 1);
                if (dx < 0) t.put("col", col - 1);
            } else {
                if (row + h < rows) dy = 1; else if (row > 0) dy = -1; else return false;
                t.put("h", h + 1);
                if (dy < 0) t.put("row", row - 1);
            }
            int tc = t.optInt("col"), tr = t.optInt("row"), tw = t.optInt("w"), th = t.optInt("h");
            List<JSONObject> homeless = new ArrayList<>();
            // pass 1: each card in the way shrinks away from the growing card, else is pushed one tile on
            for (int i = 0; i < cards.length(); i++) {
                JSONObject b = cards.optJSONObject(i);
                if (b == t) continue;
                int bc = b.optInt("col"), br = b.optInt("row"), bw = b.optInt("w"), bh = b.optInt("h");
                if (!(bc < tc + tw && tc < bc + bw && br < tr + th && tr < br + bh)) continue;   // not in the way
                String type = b.optString("type");
                if (dx != 0 && bw - 1 >= minW(type)) { b.put("w", bw - 1); if (dx > 0) b.put("col", bc + 1); continue; }
                if (dy != 0 && bh - 1 >= minH(type)) { b.put("h", bh - 1); if (dy > 0) b.put("row", br + 1); continue; }
                b.put("col", -100);                               // out of the way while it looks for a place
                if (fits(cards, cols, rows, bc + dx, br + dy, bw, bh, b.optString("id"))) { b.put("col", bc + dx).put("row", br + dy); continue; }
                b.put("col", bc);
                homeless.add(b);
            }
            for (JSONObject b : homeless) b.put("col", -100);
            // pass 2: the rest move to a free spot (a widget may shrink to fit); a full screen first takes a
            // row or column from the biggest card that can give one
            for (JSONObject b : homeless) {
                String type = b.optString("type");
                int bw = b.optInt("w"), bh = b.optInt("h");
                int[][] tries = type.equals("widget") ? new int[][] {{bw, bh}, {Math.min(bw, 2), Math.min(bh, 2)}, {2, 1}, {1, 2}, {1, 1}}
                        : new int[][] {{bw, bh}, {APP_MIN_W, APP_MIN_H}};
                int[] spot = null;
                for (int round = 0; round < 12 && spot == null; round++) {
                    for (int[] sz : tries) {
                        int[] f = firstFree(cards, cols, rows, sz[0], sz[1]);
                        if (f != null) { spot = new int[] {f[0], f[1], sz[0], sz[1]}; break; }
                    }
                    if (spot == null && !giveTile(cards, t, b)) break;
                }
                if (spot == null) return false;
                b.put("col", spot[0]).put("row", spot[1]).put("w", spot[2]).put("h", spot[3]);
            }
            if (apply) layout.put("cards", cards);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // the biggest placed card (not these two) that can lose a row (else a column) above its minimum gives it up
    private static boolean giveTile(JSONArray cards, JSONObject keep1, JSONObject keep2) throws Exception {
        JSONObject best = null;
        for (int i = 0; i < cards.length(); i++) {
            JSONObject c = cards.optJSONObject(i);
            if (c == keep1 || c == keep2 || c.optInt("col") < 0) continue;
            String type = c.optString("type");
            boolean can = c.optInt("h") > minH(type) || c.optInt("w") > minW(type);
            if (can && (best == null || c.optInt("w") * c.optInt("h") > best.optInt("w") * best.optInt("h"))) best = c;
        }
        if (best == null) return false;
        String type = best.optString("type");
        if (best.optInt("h") > minH(type)) best.put("h", best.optInt("h") - 1); else best.put("w", best.optInt("w") - 1);
        return true;
    }

    /**
     * The car reported its tile grid (Dash: square tiles, e.g. 12 × 7): the cards move onto it once.
     * Apps keep their share of the screen, square widgets stay square, a card that lands on another
     * takes the biggest free size around that spot (else the first free one); returns whether it changed.
     */
    static boolean rescale(JSONObject layout, int cols, int rows) throws Exception {
        JSONArray cards = layout.optJSONArray("cards");
        int oc = cols(layout), or = rows(layout);
        if (cards == null || cols <= 0 || rows <= 0 || oc == cols && or == rows) return false;
        float sx = cols / (float) oc, sy = rows / (float) or;
        List<JSONObject> order = new ArrayList<>();
        for (int i = 0; i < cards.length(); i++) order.add(cards.getJSONObject(i));
        order.sort((a, b) -> b.optInt("w") * b.optInt("h") - a.optInt("w") * a.optInt("h"));   // big ones first
        JSONArray placed = new JSONArray();
        for (JSONObject c : order) {
            String type = c.optString("type");
            int w = Math.max(minW(type), Math.round(c.optInt("w") * sx)), h = Math.max(minH(type), Math.round(c.optInt("h") * sy));
            if (type.equals("widget") && c.optInt("w") == c.optInt("h")) h = w = Math.max(1, Math.round(c.optInt("w") * Math.min(sx, sy)));
            w = Math.min(w, cols);
            h = Math.min(h, rows);
            int col = Math.min(Math.round(c.optInt("col") * sx), cols - w), row = Math.min(Math.round(c.optInt("row") * sy), rows - h);
            int[] f = fits(placed, cols, rows, col, row, w, h, null) ? new int[] {col, row, w, h}
                    : fitAround(placed, cols, rows, col, row, type.equals("widget") ? new int[][] {{w, h}, {1, 1}} : new int[][] {{w, h}, {APP_MIN_W, APP_MIN_H}});
            if (f == null) {
                int[] at = firstFree(placed, cols, rows, type.equals("widget") ? 1 : APP_MIN_W, type.equals("widget") ? 1 : APP_MIN_H);
                if (at == null) continue;                     // no room at all: left out
                f = new int[] {at[0], at[1], type.equals("widget") ? 1 : APP_MIN_W, type.equals("widget") ? 1 : APP_MIN_H};
            }
            c.put("col", f[0]).put("row", f[1]).put("w", f[2]).put("h", f[3]);
            placed.put(c);
        }
        layout.put("cards", placed);
        layout.put("grid", grid(cols, rows));
        return true;
    }

    /** The first free spot for a w×h card, row by row, or null. */
    static int[] firstFree(JSONArray cards, int cols, int rows, int w, int h) {
        for (int r = 0; r + h <= rows; r++) for (int c = 0; c + w <= cols; c++) if (fits(cards, cols, rows, c, r, w, h, null)) return new int[] {c, r};
        return null;
    }

    static JSONObject findCard(JSONArray cards, String id) {
        for (int i = 0; cards != null && i < cards.length(); i++) if (cards.optJSONObject(i).optString("id").equals(id)) return cards.optJSONObject(i);
        return null;
    }

    static void removeCard(JSONArray cards, String id) {
        for (int i = 0; i < cards.length(); i++) if (cards.optJSONObject(i).optString("id").equals(id)) { cards.remove(i); return; }
    }

    /** The content of a card (what it shows), without its place. */
    static void putContent(JSONObject card, JSONObject content) throws Exception {
        card.remove("pkg");
        card.remove("kind");
        card.put("type", content.getString("type"));
        if (content.has("pkg")) card.put("pkg", content.get("pkg"));
        if (content.has("kind")) card.put("kind", content.get("kind"));
    }

    static JSONObject contentOf(JSONObject card) throws Exception {
        JSONObject c = new JSONObject().put("type", card.optString("type"));
        if (card.has("pkg")) c.put("pkg", card.get("pkg"));
        if (card.has("kind")) c.put("kind", card.get("kind"));
        return c;
    }

    /**
     * Put this content into that card (the car's drawer "Open in", Replace): the same app or the
     * music player elsewhere swaps with it; a widget makes the card widget-sized, an app grows to the
     * app minimum where there is room.
     */
    static void setCard(JSONObject layout, String id, JSONObject content) throws Exception {
        JSONArray cards = layout.getJSONArray("cards");
        JSONObject target = findCard(cards, id);
        if (target == null) return;
        String type = content.optString("type");
        for (int i = 0; i < cards.length(); i++) {
            JSONObject o = cards.optJSONObject(i);
            if (o == target) continue;
            boolean same = type.equals("app") ? "app".equals(o.optString("type")) && content.optString("pkg").equals(o.optString("pkg"))
                    : type.equals("media") && "media".equals(o.optString("type"));
            if (same) { putContent(o, contentOf(target)); break; }
        }
        putContent(target, content);
        int cols = cols(layout), rows = rows(layout);
        if (type.equals("widget")) { target.put("w", Math.min(target.optInt("w"), WIDGET_W)).put("h", Math.min(target.optInt("h"), WIDGET_H)); return; }
        int w = Math.max(target.optInt("w"), APP_MIN_W), h = Math.max(target.optInt("h"), APP_MIN_H);
        if (fits(cards, cols, rows, target.optInt("col"), target.optInt("row"), w, h, id)) target.put("w", w).put("h", h);
    }

    /** The columns design (10-25) as cards: each cell's tiles as Dash laid them out. */
    static JSONObject toCards(JSONObject o) throws Exception {
        int cols = screenCols > 0 ? screenCols : 10, rows = screenRows > 0 ? screenRows : 5;
        boolean byRows = o.optString("orientation", "columns").equals("rows");
        JSONArray groups = o.optJSONArray("columns"), cards = new JSONArray();
        int nMain = byRows ? rows : cols, nCross = byRows ? cols : rows;
        double[] gw = new double[groups == null ? 0 : groups.length()];
        for (int i = 0; i < gw.length; i++) gw[i] = groups.optJSONObject(i).optDouble("weight", 1);
        int[] gn = gw.length == 0 ? new int[0] : tiles(gw, nMain);
        int gStart = 0;
        for (int i = 0; i < gw.length; i++) {
            JSONArray cells = groups.optJSONObject(i).optJSONArray("cells");
            double[] cw = new double[cells.length()];
            for (int j = 0; j < cw.length; j++) cw[j] = cells.optJSONObject(j).optDouble("weight", 1);
            int[] cn = tiles(cw, nCross);
            int cStart = 0;
            for (int j = 0; j < cells.length(); j++) {
                JSONObject cell = cells.optJSONObject(j);
                int col = byRows ? cStart : gStart, row = byRows ? gStart : cStart, w = byRows ? cn[j] : gn[i], h = byRows ? gn[i] : cn[j];
                cStart += cn[j];
                String type = cell.optString("type");
                if (type.equals("app")) cards.put(card("app", cell.optString("pkg"), col, row, w, h));
                else if (type.equals("media")) cards.put(card("media", null, col, row, w, h));
                else if (type.equals("widgets")) {
                    JSONArray ws = cell.optJSONArray("widgets");
                    int k = 0;
                    for (int r = row; r + WIDGET_H <= row + h && ws != null && k < ws.length(); r += WIDGET_H)
                        for (int c = col; c + WIDGET_W <= col + w && k < ws.length(); c += WIDGET_W)
                            cards.put(card("widget", ws.optJSONObject(k++).optString("kind"), c, r, WIDGET_W, WIDGET_H));
                }
            }
            gStart += gn[i];
        }
        JSONObject out = new JSONObject().put("cards", cards).put("grid", grid(cols, rows));
        for (String k : new String[] {"music", "floating", "fps"}) if (o.has(k)) out.put(k, o.get(k));
        return out;
    }

    static JSONArray defaultTiles() throws Exception {
        JSONArray a = new JSONArray();
        for (Object[] k : KINDS) a.put(new JSONObject().put("kind", k[0]).put("size", ((String[]) k[2])[0]));
        return a;
    }

    /** Every widgets cell, in layout order. */
    static List<JSONObject> widgetCells(JSONObject layout) {
        List<JSONObject> out = new ArrayList<>();
        JSONArray cols = layout.optJSONArray("columns");
        for (int i = 0; cols != null && i < cols.length(); i++) {
            JSONArray cells = cols.optJSONObject(i).optJSONArray("cells");
            for (int j = 0; cells != null && j < cells.length(); j++) {
                if (cells.optJSONObject(j).optString("type").equals("widgets")) out.add(cells.optJSONObject(j));
            }
        }
        return out;
    }

    /**
     * The car's "Open in" (Dash's drawer): put an app, the widgets or the music player into one cell.
     * What it replaces moves to where the new content was (an app already on screen, the one music
     * player), so choosing Maps for the right cell swaps the two; else the old content is dropped.
     * A widgets cell that stays widgets keeps its tiles.
     */
    static void setCell(JSONObject layout, int group, int cell, JSONObject content) throws Exception {
        JSONArray cols = layout.getJSONArray("columns");
        JSONObject target = cols.getJSONObject(group).getJSONArray("cells").getJSONObject(cell);
        String type = content.optString("type"), pkg = content.optString("pkg");
        if (type.equals(target.optString("type")) && (!type.equals("app") || pkg.equals(target.optString("pkg")))) return;
        JSONObject old = new JSONObject(target.toString());
        // the same content elsewhere: it swaps with the target's
        for (int i = 0; i < cols.length(); i++) {
            JSONArray cells = cols.getJSONObject(i).getJSONArray("cells");
            for (int j = 0; j < cells.length(); j++) {
                if (i == group && j == cell) continue;
                JSONObject o = cells.getJSONObject(j);
                boolean same = type.equals("app") ? o.optString("type").equals("app") && pkg.equals(o.optString("pkg"))
                        : type.equals("media") && o.optString("type").equals("media");
                if (!same) continue;
                JSONObject swapped = new JSONObject(old.toString());
                if (o.has("weight")) swapped.put("weight", o.get("weight")); else swapped.remove("weight");
                cells.put(j, swapped);
                i = cols.length();
                break;
            }
        }
        JSONObject now = new JSONObject().put("type", type);
        if (type.equals("app")) now.put("pkg", pkg);
        if (target.has("weight")) now.put("weight", target.get("weight"));
        cols.getJSONObject(group).getJSONArray("cells").put(cell, now);
    }

    static JSONObject column(int weight, JSONObject cell) throws Exception {
        return new JSONObject().put("weight", weight).put("cells", new JSONArray().put(cell));
    }

    static void save(Context ctx, JSONObject layout) {
        ctx.getSharedPreferences("car", Context.MODE_PRIVATE).edit().putString("layout", layout.toString()).apply();
    }

    static Object[] kind(String k) {
        for (Object[] o : KINDS) if (o[0].equals(k)) return o;
        return null;
    }

    static int[] size(JSONObject w) {
        String[] s = w.optString("size", "1x1").split("x");
        return new int[] {Integer.parseInt(s[0]), Integer.parseInt(s[1])};
    }
}
