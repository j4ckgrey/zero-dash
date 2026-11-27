package com.j4ckgrey.zerodash;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import static com.j4ckgrey.zerodash.Ui.*;

/**
 * Zero Dash on the phone (the 10-26 redesign, claude.ai/artifact/T2X2JfDiHWaq6jnbEmLSZe):
 * One screen: the car screen as cards (Board): drag to move, drop on a card to swap, tap for its
 * options; ready layouts; "Add an app or widget" (a sheet of same-size cards: tap to place, hold and
 * drag onto the car screen); "Music plays from" (a sheet: the music app, the music card over the map).
 * (A Music tab held only those two: redundant, 10-26 user.)
 * The design is saved as cards (Layout.java); Dash reads it every 2 s.
 */
public class DashboardActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private JSONObject layout;
    private List<CarApps.App> carApps = new ArrayList<>();

    private FrameLayout root, overlay;
    private ScrollView carPage;
    private Board board;
    private TextView chip;
    private LinearLayout access, musicRow, musicList, floatingRow, smoothRow;
    private TextView snack;

    // a card dragged out of the Add sheet
    private JSONObject dragContent;
    private ImageView ghost;

    private int dp(float v) { return Ui.dp(this, v); }

    private final Board.Listener boardListener = new Board.Listener() {
        @Override public void changed() { save(); }
        @Override public void tapped(JSONObject card) { cardSheet(card); }
        @Override public String label(String pkg) { return DashboardActivity.this.label(pkg); }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Layout.loadScreen(this);
        getWindow().setStatusBarColor(GROUND);
        getWindow().setNavigationBarColor(GROUND);
        // what the widgets read: calendar, location (weather), contacts + calls (favorites), the notification
        requestPermissions(new String[] {
            android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.ACCESS_COARSE_LOCATION,
            android.Manifest.permission.READ_CONTACTS, android.Manifest.permission.CALL_PHONE,
            android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        try { layout = Layout.load(this); } catch (Exception e) { layout = new JSONObject(); }
        // the car's link (MediaService) dies with this app (reinstall, force stop): opening the app brings it
        // back with the token the bridge last gave it
        if (getSharedPreferences("car", MODE_PRIVATE).getString("token", null) != null) {
            try { startForegroundService(new Intent(this, MediaService.class)); } catch (Exception ignored) { }
        }

        root = new FrameLayout(this);
        root.setBackgroundColor(GROUND);
        root.setFitsSystemWindows(true);
        carPage = carPage();
        root.addView(carPage);
        overlay = new FrameLayout(this);
        root.addView(overlay);
        snack = text(this, "", 14, TEXT, 600);
        snack.setBackground(round(this, 0xFF2A3039, 14));
        snack.setPadding(dp(16), dp(14), dp(16), dp(14));
        snack.setVisibility(View.GONE);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM);
        sp.setMargins(dp(16), 0, dp(16), dp(24));
        root.addView(snack, sp);
        setContentView(root);

        new Thread(() -> {                                  // the car apps take a moment to read
            List<CarApps.App> list = CarApps.load(getPackageManager());
            main.post(() -> { carApps = list; board.invalidate(); if (musicList != null && musicList.isAttachedToWindow()) fillMusic(); });
        }).start();
        tick();
        // testing without touching the phone: adb … am start -n …/.DashboardActivity --es sheet add|music|card
        // … or a whole card list (base64 JSON), to look at widgets on the car: --es cards64 <base64>
        String c64 = getIntent().getStringExtra("cards64");
        if (c64 != null) {
            try {
                layout.put("cards", new JSONArray(new String(android.util.Base64.decode(c64, android.util.Base64.DEFAULT), "UTF-8")));
                save();
            } catch (Exception ignored) { }
        }
        String open = getIntent().getStringExtra("sheet");
        if (open != null) main.postDelayed(() -> {
            if (open.equals("add")) addSheet(null);
            if (open.equals("music")) musicSheet();
            JSONArray cs = layout.optJSONArray("cards");
            if (open.equals("card") && cs != null && cs.length() > 0) cardSheet(cs.optJSONObject(0));
        }, 1500);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // notification access unlocks the music: offer it only while it is missing
        access.removeAllViews();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (!nm.isNotificationListenerAccessGranted(new ComponentName(this, Listener.class))) {
            Button b = button(this, "Allow notification access (music in the car)", false);
            b.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
            access.addView(b, lp(this, MATCH, 52, 14));
        }
    }

    // the car's state, every 2 s: "Car connected" while Dash is asking
    private void tick() {
        // the car's grid changed (the service moved the design onto it): show the moved design
        if (Layout.screenCols > 0 && (Layout.cols(layout) != Layout.screenCols || Layout.rows(layout) != Layout.screenRows)) {
            try {
                JSONObject fresh = Layout.load(this);
                if (Layout.cols(fresh) == Layout.screenCols && Layout.rows(fresh) == Layout.screenRows) {
                    layout = fresh;
                    board.set(layout, boardListener);
                    board.requestLayout();
                }
            } catch (Exception ignored) { }
        }
        boolean on = SystemClock.elapsedRealtime() - MediaService.lastCarMs < 6000 && MediaService.lastCarMs > 0;
        chip.setText(on ? "Car connected" : "No car");
        chip.setCompoundDrawablesRelativeWithIntrinsicBounds(dot(on ? GOOD : LINE), null, null, null);
        main.postDelayed(this::tick, 2000);
    }

    private android.graphics.drawable.Drawable dot(int color) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(color);
        g.setSize(dp(8), dp(8));
        return g;
    }

    private void save() {
        Layout.save(this, layout);
        board.invalidate();
    }

    private void toast(String s, String action, Runnable onAction) {
        snack.setText(action == null ? s : s + "   ·   " + action);
        snack.setOnClickListener(onAction == null ? null : v -> { onAction.run(); snack.setVisibility(View.GONE); });
        snack.setVisibility(View.VISIBLE);
        snack.setAlpha(0);
        snack.animate().alpha(1).setDuration(150).start();
        main.removeCallbacksAndMessages(snack);
        main.postAtTime(() -> snack.animate().alpha(0).setDuration(200).withEndAction(() -> snack.setVisibility(View.GONE)).start(),
                snack, SystemClock.uptimeMillis() + 5000);
    }

    // ---- the Car screen page -----------------------------------------------------------------------

    private ScrollView carPage() {
        ScrollView s = new ScrollView(this);
        LinearLayout p = column(this);
        p.setPadding(dp(20), dp(18), dp(20), dp(24));
        s.addView(p);

        LinearLayout head = row(this);
        android.widget.ImageView mark = new android.widget.ImageView(this);
        mark.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));   // the launcher icon itself
        head.addView(mark, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView name = text(this, "Zero Dash", 19, TEXT, 800);
        name.setPadding(dp(10), 0, 0, 0);
        head.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1));
        chip = text(this, "No car", 12, SOFT, 600);
        chip.setCompoundDrawablePadding(dp(6));
        chip.setBackground(round(this, SURFACE, 999));
        chip.setPadding(dp(12), dp(8), dp(12), dp(8));
        head.addView(chip);
        p.addView(head);

        TextView t = text(this, "Your car screen", 26, TEXT, 800);
        t.setLetterSpacing(-0.02f);
        p.addView(t, lp(this, MATCH, -1, 22));
        TextView sub = text(this, "Every app and widget is a card. Drag cards to move them, drop one on another to swap, tap one for its options.", 14, MUTED, 400);
        sub.setLineSpacing(0, 1.25f);
        p.addView(sub, lp(this, MATCH, -1, 8));

        access = column(this);
        p.addView(access);

        board = new Board(this);
        board.set(layout, boardListener);
        p.addView(board, lp(this, MATCH, -1, 18));

        p.addView(Ui.label(this, "Start from a layout"), lp(this, MATCH, -1, 24));
        LinearLayout presets = row(this);
        String[][] ps = {{"cards", "Map + cards"}, {"map", "Map only"}, {"two", "Two apps"}, {"music", "Map + music"}};
        for (int i = 0; i < ps.length; i++) {
            String[] pr = ps[i];
            LinearLayout b = column(this);
            b.setGravity(Gravity.CENTER);
            b.setBackground(pressable(this, round(this, SURFACE, 14), 14));
            b.addView(new PresetPic(this, pr[0]), new LinearLayout.LayoutParams(dp(42), dp(20)));
            TextView l = text(this, pr[1], 11, TEXT, 700);
            l.setPadding(0, dp(7), 0, 0);
            l.setGravity(Gravity.CENTER);
            b.addView(l, new LinearLayout.LayoutParams(MATCH, WRAP));
            b.setOnClickListener(v -> applyPreset(pr[0], pr[1]));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(76), 1);
            if (i > 0) lp.leftMargin = dp(8);
            presets.addView(b, lp);
        }
        p.addView(presets, lp(this, MATCH, -1, 10));

        Button add = button(this, "+   Add an app or widget", true);
        add.setTextSize(16);
        add.setOnClickListener(v -> addSheet(null));
        p.addView(add, lp(this, MATCH, 56, 18));

        Button here = button(this, "Use this phone as the car screen", false);
        here.setOnClickListener(v -> startActivity(new Intent(this, CarScreenActivity.class)));
        p.addView(here, lp(this, MATCH, 52, 10));
        TextView hh = text(this, "No head unit? This phone or tablet shows the car screen itself, sideways. The Zero Dash button on its bar brings you back here.", 12, MUTED, 500);
        hh.setLineSpacing(0, 1.25f);
        p.addView(hh, lp(this, MATCH, -1, 8));

        musicRow = row(this);
        musicRow.setBackground(pressable(this, round(this, SURFACE, 16), 16));
        musicRow.setPadding(dp(14), dp(12), dp(14), dp(12));
        musicRow.setOnClickListener(v -> musicSheet());
        p.addView(musicRow, lp(this, MATCH, -1, 14));
        fillMusicRow();

        p.addView(Ui.label(this, "Music card over the map"), lp(this, MATCH, -1, 22));
        floatingRow = row(this);
        floatingRow.setBackground(round(this, SURFACE, 14));
        floatingRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        p.addView(floatingRow, lp(this, MATCH, -1, 10));
        TextView fh = text(this, "Auto: only when no music card is on the car screen. On the car, drag it to either side.", 12, MUTED, 500);
        fh.setLineSpacing(0, 1.25f);
        p.addView(fh, lp(this, MATCH, -1, 8));
        fillFloating();

        p.addView(Ui.label(this, "Smoothness on the car"), lp(this, MATCH, -1, 22));
        smoothRow = row(this);
        smoothRow.setBackground(round(this, SURFACE, 14));
        smoothRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        p.addView(smoothRow, lp(this, MATCH, -1, 10));
        TextView sh = text(this, "60: the phone sleeps as usual. 120: the phone's screen stays on, black and locked, while the car is connected (more battery). Never faster than the car's screen.", 12, MUTED, 500);
        sh.setLineSpacing(0, 1.25f);
        p.addView(sh, lp(this, MATCH, -1, 8));
        fillSmooth();
        return s;
    }

    private void fillMusicRow() {
        musicRow.removeAllViews();
        ImageView ic = new ImageView(this);
        JSONObject m = layout.optJSONObject("music");
        ic.setImageBitmap(m == null ? Icons.widget("media", dp(40)) : Icons.app(this, m.optString("pkg"), dp(40)));
        musicRow.addView(ic, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout texts = column(this);
        texts.setPadding(dp(12), 0, 0, 0);
        texts.addView(text(this, "Music plays from", 12, MUTED, 600));
        TextView v = text(this, m == null ? "Choose your music app" : m.optString("label", m.optString("pkg")), 15, m == null ? ACCENT : TEXT, 700);
        v.setPadding(0, dp(3), 0, 0);
        texts.addView(v);
        musicRow.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1));
        musicRow.addView(text(this, "›", 22, MUTED, 600));
    }

    private void applyPreset(String name, String label) {
        try {
            JSONArray before = new JSONArray(layout.optJSONArray("cards") == null ? "[]" : layout.optJSONArray("cards").toString());
            String nav = installed(Layout.NAV_DEFAULT) ? Layout.NAV_DEFAULT : firstApp("navigation");
            JSONObject m = layout.optJSONObject("music");
            String second = m != null ? m.optString("pkg") : firstApp("media");
            layout.put("cards", Layout.preset(name, nav, second));
            if (!layout.has("grid")) layout.put("grid", Layout.grid(Layout.cols(layout), Layout.rows(layout)));
            save();
            toast(label + " on the car screen", "Undo", () -> {
                try { layout.put("cards", before); save(); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }

    private boolean installed(String pkg) {
        try { getPackageManager().getApplicationInfo(pkg, 0); return true; } catch (Exception e) { return false; }
    }

    private String firstApp(String kind) {
        for (CarApps.App a : carApps) if (a.kind.equals(kind)) return a.pkg;
        return null;
    }

    private String label(String pkg) {
        for (CarApps.App a : carApps) if (a.pkg.equals(pkg)) return a.label;
        try { return getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0)).toString(); }
        catch (Exception e) { return pkg; }
    }

    // ---- sheets (bottom, over a dimmed page) ------------------------------------------------------

    private LinearLayout openSheet(String title) {
        overlay.removeAllViews();
        View scrim = new View(this);
        scrim.setBackgroundColor(0x99000000);
        scrim.setOnClickListener(v -> closeSheet());
        overlay.addView(scrim, new FrameLayout.LayoutParams(MATCH, MATCH));
        LinearLayout sheet = column(this);
        sheet.setBackground(round(this, SURFACE, 26));
        sheet.setPadding(dp(20), dp(10), dp(20), dp(24));
        sheet.setClickable(true);
        View handle = new View(this);
        handle.setBackground(round(this, LINE, 3));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(dp(44), dp(5));
        hp.gravity = Gravity.CENTER_HORIZONTAL;
        sheet.addView(handle, hp);
        LinearLayout head = row(this);
        TextView t = text(this, title, 22, TEXT, 800);
        head.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView close = text(this, "✕", 18, TEXT, 700);
        close.setGravity(Gravity.CENTER);
        close.setBackground(pressable(this, round(this, RAISED, 14), 14));
        close.setContentDescription("Close");
        close.setOnClickListener(v -> closeSheet());
        head.addView(close, new LinearLayout.LayoutParams(dp(44), dp(44)));
        sheet.addView(head, lp(this, MATCH, -1, 12));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM);
        overlay.addView(sheet, sp);
        sheet.setTranslationY(dp(600));
        sheet.animate().translationY(0).setDuration(220).start();
        scrim.setAlpha(0);
        scrim.animate().alpha(1).setDuration(220).start();
        return sheet;
    }

    private void closeSheet() {
        if (overlay.getChildCount() < 2) { overlay.removeAllViews(); return; }
        View scrim = overlay.getChildAt(0), sheet = overlay.getChildAt(1);
        scrim.animate().alpha(0).setDuration(180).start();
        sheet.animate().translationY(sheet.getHeight()).setDuration(180).withEndAction(() -> overlay.removeAllViews()).start();
    }

    // ---- Add (or Replace): a sheet of same-size cards -------------------------------------------

    private boolean widgetsTab;

    /** replaceId null: add a card; else put the choice into that card */
    private void addSheet(String replaceId) {
        JSONObject replacing = replaceId == null ? null : Layout.findCard(layout.optJSONArray("cards"), replaceId);
        LinearLayout sheet = openSheet(replacing == null ? "Add to your car screen" : "Replace " + nameOf(replacing));
        LinearLayout tabs = row(this);
        tabs.setBackground(round(this, GROUND, 14));
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        TextView apps = tab("Apps"), widgets = tab("Widgets");
        tabs.addView(apps, new LinearLayout.LayoutParams(0, dp(40), 1));
        tabs.addView(widgets, new LinearLayout.LayoutParams(0, dp(40), 1));
        sheet.addView(tabs, lp(this, MATCH, -1, 14));
        ScrollView sc = new ScrollView(this);
        LinearLayout list = column(this);
        sc.addView(list);
        sheet.addView(sc, new LinearLayout.LayoutParams(MATCH, Math.round(getResources().getDisplayMetrics().heightPixels * 0.5f)));
        TextView hint = text(this, replacing == null ? "Tap a card to put it in the first free space, or hold it and drag it onto the car screen. Widgets shrink to fit small spots."
                : "Tap what this card should show instead.", 13, SOFT, 500);
        hint.setLineSpacing(0, 1.25f);
        hint.setBackground(round(this, GROUND, 14));
        hint.setPadding(dp(14), dp(12), dp(14), dp(12));
        sheet.addView(hint, lp(this, MATCH, -1, 12));
        Runnable fill = () -> {
            list.removeAllViews();
            tabStyle(apps, !widgetsTab);
            tabStyle(widgets, widgetsTab);
            if (widgetsTab) {
                List<Object[]> ws = new ArrayList<>();
                for (Object[] k : Layout.KINDS) ws.add(new Object[] {Icons.widget((String) k[0], dp(44)), Icons.name((String) k[0]), widget((String) k[0])});
                list.addView(group("Widgets · 2 × 2, smaller where needed", ws, replaceId));
            } else {
                String[][] groups = {{"navigation", "Navigation"}, {"media", "Music & audio"}, {"messaging", "Messages & calls"}, {"other", "More"}};
                List<Object[]> ours = new ArrayList<>();
                ours.add(new Object[] {Icons.widget("media", dp(44)), "Music player", mediaContent()});
                list.addView(group("Zero Dash", ours, replaceId));
                for (String[] g : groups) {
                    List<Object[]> items = new ArrayList<>();
                    for (CarApps.App a : carApps) if (a.kind.equals(g[0])) items.add(new Object[] {Icons.app(this, a.pkg, dp(44)), a.label, appContent(a.pkg)});
                    if (!items.isEmpty()) list.addView(group(g[1], items, replaceId));
                }
                if (carApps.isEmpty()) list.addView(text(this, "Reading your apps…", 14, MUTED, 500), lp(this, MATCH, -1, 16));
            }
        };
        apps.setOnClickListener(v -> { widgetsTab = false; fill.run(); });
        widgets.setOnClickListener(v -> { widgetsTab = true; fill.run(); });
        fill.run();
    }

    private TextView tab(String s) {
        TextView t = text(this, s, 14, SOFT, 800);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private void tabStyle(TextView t, boolean on) {
        t.setBackground(on ? round(this, ACCENT, 11) : null);
        t.setTextColor(on ? GROUND : SOFT);
    }

    private JSONObject appContent(String pkg) { try { return new JSONObject().put("type", "app").put("pkg", pkg); } catch (Exception e) { return null; } }
    private JSONObject widget(String kind) { try { return new JSONObject().put("type", "widget").put("kind", kind); } catch (Exception e) { return null; } }
    private JSONObject mediaContent() { try { return new JSONObject().put("type", "media"); } catch (Exception e) { return null; } }

    /** a titled grid of same-size cards: {icon, name, content} */
    private View group(String title, List<Object[]> items, String replaceId) {
        LinearLayout g = column(this);
        g.addView(Ui.label(this, title), lp(this, MATCH, -1, 16));
        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(4);
        int cell = (getResources().getDisplayMetrics().widthPixels - dp(40) - dp(30)) / 4;
        for (int i = 0; i < items.size(); i++) {
            Object[] it = items.get(i);
            LinearLayout c = column(this);
            c.setGravity(Gravity.CENTER);
            c.setBackground(pressable(this, round(this, RAISED, 16), 16));
            ImageView ic = new ImageView(this);
            ic.setImageBitmap((Bitmap) it[0]);
            c.addView(ic, new LinearLayout.LayoutParams(dp(44), dp(44)));
            TextView l = text(this, (String) it[1], 12, TEXT, 700);
            l.setSingleLine(true);
            l.setEllipsize(android.text.TextUtils.TruncateAt.END);
            l.setGravity(Gravity.CENTER);
            l.setPadding(dp(4), dp(8), dp(4), 0);
            c.addView(l, new LinearLayout.LayoutParams(MATCH, WRAP));
            JSONObject content = (JSONObject) it[2];
            c.setOnClickListener(v -> place(content, replaceId));
            if (replaceId == null) c.setOnLongClickListener(v -> { startDrag(content, (Bitmap) it[0]); return true; });
            GridLayout.LayoutParams p = new GridLayout.LayoutParams();
            p.width = cell;
            p.height = dp(92);
            p.setMargins(0, dp(10), i % 4 == 3 ? 0 : dp(10), 0);
            grid.addView(c, p);
        }
        g.addView(grid);
        return g;
    }

    // the sizes a new card tries, biggest first
    private static int[][] sizesFor(JSONObject content) { return Layout.sizes(content.optString("type")); }

    private void place(JSONObject content, String replaceId) {
        try {
            if (replaceId != null) {
                Layout.setCard(layout, replaceId, content);
                save();
                closeSheet();
                return;
            }
            JSONArray cards = layout.optJSONArray("cards");
            if (cards == null) { cards = new JSONArray(); layout.put("cards", cards); }
            for (int[] s : sizesFor(content)) {
                int[] at = Layout.firstFree(cards, Layout.cols(layout), Layout.rows(layout), s[0], s[1]);
                if (at == null) continue;
                cards.put(Layout.card(content.optString("type"), content.has("pkg") ? content.optString("pkg") : content.optString("kind", null), at[0], at[1], s[0], s[1]));
                save();
                closeSheet();
                return;
            }
            toast("No room left. Make a card smaller or remove one first.", null, null);
        } catch (Exception ignored) { }
    }

    // hold a card in the sheet: the sheet slides away, the card follows the finger to the car screen
    private void startDrag(JSONObject content, Bitmap icon) {
        dragContent = content;
        if (overlay.getChildCount() > 1) overlay.getChildAt(1).animate().translationY(overlay.getChildAt(1).getHeight()).setDuration(160).start();
        if (overlay.getChildCount() > 0) overlay.getChildAt(0).animate().alpha(0).setDuration(160).start();
        carPage.smoothScrollTo(0, 0);
        ghost = new ImageView(this);
        ghost.setImageBitmap(icon);
        ghost.setBackground(round(this, RAISED, 18));
        ghost.setPadding(dp(14), dp(14), dp(14), dp(14));
        ghost.setElevation(dp(12));
        root.addView(ghost, new FrameLayout.LayoutParams(dp(72), dp(72)));
        ghost.setVisibility(View.INVISIBLE);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (dragContent == null) return super.dispatchTouchEvent(e);
        float x = e.getRawX(), y = e.getRawY();
        int[] at = new int[2];
        root.getLocationOnScreen(at);
        ghost.setVisibility(View.VISIBLE);
        ghost.setX(x - at[0] - dp(36));
        ghost.setY(y - at[1] - dp(36));
        board.hover(dragContent, x, y);
        if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            boolean ok = false;
            if (e.getActionMasked() == MotionEvent.ACTION_UP && board.isOver(x, y)) {
                ok = board.drop(dragContent, x, y);
                if (!ok) toast("No room there. Try a free spot or drop it on a card to replace it.", null, null);
            }
            board.clearHover();
            root.removeView(ghost);
            ghost = null;
            dragContent = null;
            overlay.removeAllViews();
        }
        return true;
    }

    // ---- a card's options -------------------------------------------------------------------------

    private String nameOf(JSONObject card) {
        String type = card.optString("type");
        return type.equals("app") ? label(card.optString("pkg")) : Icons.name(type.equals("media") ? "media" : card.optString("kind"));
    }

    private void cardSheet(JSONObject card) {
        String type = card.optString("type");
        boolean sized = true;                               // widgets too: 1 x 1 up to the room there is
        LinearLayout sheet = openSheet(nameOf(card));
        LinearLayout who = row(this);
        ImageView ic = new ImageView(this);
        ic.setImageBitmap(type.equals("app") ? Icons.app(this, card.optString("pkg"), dp(56)) : Icons.widget(type.equals("media") ? "media" : card.optString("kind"), dp(56)));
        who.addView(ic, new LinearLayout.LayoutParams(dp(56), dp(56)));
        TextView kind = text(this, (type.equals("app") ? "App" : type.equals("media") ? "Zero Dash music player" : "Widget")
                + " · " + card.optInt("w") + " × " + card.optInt("h") + " tiles", 13, MUTED, 600);
        kind.setPadding(dp(14), 0, 0, 0);
        who.addView(kind);
        sheet.addView(who, lp(this, MATCH, -1, 10));

        if (sized) {
            LinearLayout box = column(this);
            box.setBackground(round(this, GROUND, 18));
            box.setPadding(dp(14), dp(4), dp(14), dp(4));
            box.addView(counter(card, "w", "Width"));
            View line = new View(this);
            line.setBackgroundColor(RAISED);
            box.addView(line, new LinearLayout.LayoutParams(MATCH, dp(1)));
            box.addView(counter(card, "h", "Height"));
            sheet.addView(box, lp(this, MATCH, -1, 16));
            TextView note = text(this, "The car screen is " + Layout.cols(layout) + " × " + Layout.rows(layout) + " tiles. Apps are at least "
                    + Layout.APP_MIN_W + " × " + Layout.APP_MIN_H + "; widgets can be as small as 1 × 1.", 12, MUTED, 500);
            note.setLineSpacing(0, 1.25f);
            sheet.addView(note, lp(this, MATCH, -1, 8));
        } else {
            TextView note = text(this, "Widgets are all one size. Drag it on the car screen to move it.", 13, MUTED, 500);
            sheet.addView(note, lp(this, MATCH, -1, 14));
        }
        Button replace = button(this, "Replace with something else", false);
        replace.setOnClickListener(v -> { overlay.removeAllViews(); addSheet(card.optString("id")); });
        sheet.addView(replace, lp(this, MATCH, 52, 16));
        Button remove = button(this, "Remove from car screen", false);
        remove.setTextColor(DANGER);
        remove.setBackground(pressable(this, outline(this, 0, 0xFF4A2A25, 1.5f, 16), 16));
        remove.setOnClickListener(v -> {
            try {
                JSONObject copy = new JSONObject(card.toString());
                Layout.removeCard(layout.getJSONArray("cards"), card.optString("id"));
                save();
                closeSheet();
                toast(nameOf(copy) + " removed", "Undo", () -> { try { layout.getJSONArray("cards").put(copy); save(); } catch (Exception ignored) { } });
            } catch (Exception ignored) { }
        });
        sheet.addView(remove, lp(this, MATCH, 52, 10));
    }

    /** "Width   −  6  +": as far as the room around the card allows */
    private View counter(JSONObject card, String key, String label) {
        LinearLayout r = row(this);
        r.addView(text(this, label, 16, TEXT, 700), new LinearLayout.LayoutParams(0, WRAP, 1));
        String type = card.optString("type");
        int min = key.equals("w") ? Layout.minW(type) : Layout.minH(type), value = card.optInt(key);
        TextView n = text(this, String.valueOf(value), 22, TEXT, 800);
        n.setGravity(Gravity.CENTER);
        TextView minus = stepper("−"), plus = stepper("+");
        Runnable refresh = () -> {
            int v = card.optInt(key);
            n.setText(String.valueOf(v));
            boolean canDown = v > min, canUp = grows(card, key, 1);
            minus.setEnabled(canDown);
            minus.setAlpha(canDown ? 1 : 0.35f);
            plus.setAlpha(canUp ? 1 : 0.35f);                // greyed but tappable: it says why
        };
        minus.setOnClickListener(v -> { resize(card, key, -1); refresh.run(); });
        plus.setOnClickListener(v -> {
            if (!grows(card, key, 1)) { toast("No room to grow: the cards around it are at their smallest. Remove one first.", null, null); return; }
            resize(card, key, 1);
            refresh.run();
        });
        minus.setContentDescription(label + " smaller");
        plus.setContentDescription(label + " bigger");
        r.addView(minus, new LinearLayout.LayoutParams(dp(44), dp(44)));
        r.addView(n, new LinearLayout.LayoutParams(dp(54), dp(60)));
        r.addView(plus, new LinearLayout.LayoutParams(dp(44), dp(44)));
        refresh.run();
        return r;
    }

    private int indexOf(String id) {
        JSONArray cs = layout.optJSONArray("cards");
        for (int i = 0; cs != null && i < cs.length(); i++) if (cs.optJSONObject(i).optString("id").equals(id)) return i;
        return -1;
    }

    private TextView stepper(String s) {
        TextView t = text(this, s, 22, TEXT, 700);
        t.setGravity(Gravity.CENTER);
        t.setBackground(pressable(this, round(this, RAISED, 13), 13));
        return t;
    }

    private boolean grows(JSONObject card, String key, int by) {
        return Layout.grow(layout, card.optString("id"), key, false);   // neighbours make room (Layout.grow)
    }

    private void resize(JSONObject card, String key, int by) {
        String type = card.optString("type");
        int min = key.equals("w") ? Layout.minW(type) : Layout.minH(type), v = card.optInt(key) + by;
        if (v < min) return;
        if (by > 0) {
            if (!Layout.grow(layout, card.optString("id"), key, true)) return;
            // the cards were replaced by the grown copy: follow it for the counters
            JSONObject now = Layout.findCard(layout.optJSONArray("cards"), card.optString("id"));
            try { for (String k : new String[] {"col", "row", "w", "h"}) card.put(k, now.optInt(k)); } catch (Exception ignored) { }
            try { layout.getJSONArray("cards").put(indexOf(card.optString("id")), card); } catch (Exception ignored) { }
        } else {
            try { card.put(key, v); } catch (Exception ignored) { }
        }
        save();
    }

    // ---- Music: a sheet from the "Music plays from" row ---------------------------------------------

    private void musicSheet() {
        LinearLayout sheet = openSheet("Music");
        TextView sub = text(this, "The car's player and music cards play from this app.", 14, MUTED, 400);
        sheet.addView(sub, lp(this, MATCH, -1, 6));
        ScrollView sc = new ScrollView(this);
        LinearLayout p = column(this);
        sc.addView(p);
        sheet.addView(sc, new LinearLayout.LayoutParams(MATCH, Math.round(getResources().getDisplayMetrics().heightPixels * 0.55f)));
        musicList = column(this);
        musicList.setBackground(round(this, GROUND, 18));
        musicList.setPadding(dp(6), dp(6), dp(6), dp(6));
        p.addView(musicList, lp(this, MATCH, -1, 14));
        fillMusic();
    }

    private void fillMusic() {
        musicList.removeAllViews();
        JSONObject m = layout.optJSONObject("music");
        String chosen = m == null ? "" : m.optString("pkg");
        List<String[]> found = new ArrayList<>();
        for (ResolveInfo ri : getPackageManager().queryIntentServices(new Intent(android.service.media.MediaBrowserService.SERVICE_INTERFACE), 0)) {
            String pkg = ri.serviceInfo.packageName;
            if (pkg.equals(getPackageName())) continue;
            // only apps made for car audio (as Android Auto lists them): many others have a media service too
            boolean car = false;
            for (CarApps.App a : carApps) car |= a.pkg.equals(pkg) && a.kind.equals("media");
            boolean dup = false;
            for (String[] f : found) dup |= f[0].equals(pkg);
            if (car && !dup) found.add(new String[] {pkg, ri.loadLabel(getPackageManager()).toString()});
        }
        found.sort((a, b) -> a[0].equals(chosen) ? -1 : b[0].equals(chosen) ? 1 : a[1].compareToIgnoreCase(b[1]));
        for (String[] f : found) {
            boolean on = f[0].equals(chosen);
            LinearLayout r = row(this);
            r.setPadding(dp(12), 0, dp(12), 0);
            r.setBackground(pressable(this, round(this, on ? RAISED : GROUND, 14), 14));
            ImageView ic = new ImageView(this);
            ic.setImageBitmap(Icons.app(this, f[0], dp(40)));
            r.addView(ic, new LinearLayout.LayoutParams(dp(40), dp(40)));
            TextView name = text(this, f[1], 15, TEXT, 700);
            name.setPadding(dp(12), 0, 0, 0);
            r.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1));
            r.addView(new Radio(this, on), new LinearLayout.LayoutParams(dp(24), dp(24)));
            r.setOnClickListener(v -> {
                try { layout.put("music", new JSONObject().put("pkg", f[0]).put("label", f[1])); } catch (Exception ignored) { }
                save();
                fillMusic();
                fillMusicRow();
            });
            musicList.addView(r, new LinearLayout.LayoutParams(MATCH, dp(62)));
        }
        if (found.isEmpty()) {
            TextView none = text(this, carApps.isEmpty() ? "Reading your apps…" : "No music app on this phone is made for the car.", 14, MUTED, 500);
            none.setPadding(dp(12), dp(16), dp(12), dp(16));
            musicList.addView(none);
        }

    }

    private void fillFloating() {
        floatingRow.removeAllViews();
        String mode = layout.optString("floating", "auto");
        String[][] modes = {{"auto", "Auto"}, {"on", "Always"}, {"off", "Off"}};
        for (String[] md : modes) {
            TextView b = tab(md[1]);
            tabStyle(b, md[0].equals(mode));
            b.setOnClickListener(v -> { try { layout.put("floating", md[0]); } catch (Exception ignored) { } save(); fillFloating(); });
            floatingRow.addView(b, new LinearLayout.LayoutParams(0, dp(44), 1));
        }
    }

    // design "fps": 60 (default) or 120 — Dash switches live (Dash.applySmoothness)
    private void fillSmooth() {
        smoothRow.removeAllViews();
        int fps = layout.optInt("fps", 60);
        for (int f : new int[] {60, 120}) {
            TextView b = tab(f + " fps");
            tabStyle(b, f == (fps >= 120 ? 120 : 60));
            b.setOnClickListener(v -> { try { layout.put("fps", f); } catch (Exception ignored) { } save(); fillSmooth(); });
            smoothRow.addView(b, new LinearLayout.LayoutParams(0, dp(44), 1));
        }
    }

    // ---- small drawn pieces -----------------------------------------------------------------------

    /** a preset's little picture */
    static final class PresetPic extends View {
        private final String name;
        PresetPic(android.content.Context c, String name) { super(c); this.name = name; }
        @Override protected void onDraw(Canvas c) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            float w = getWidth(), h = getHeight(), g = w / 20f, r = w / 14f;
            float[][] parts;                                 // {from, to, color} across the width
            switch (name) {
                case "map": parts = new float[][] {{0, 1, LINE}}; break;
                case "two": parts = new float[][] {{0, 0.5f, LINE}, {0.5f, 1, LINE}}; break;
                case "music": parts = new float[][] {{0, 0.6f, LINE}, {0.6f, 1, 0xFF6B4A1A}}; break;
                default: parts = new float[][] {{0, 0.6f, LINE}, {0.6f, 1, ACCENT}};
            }
            for (float[] part : parts) {
                p.setColor((int) part[2]);
                c.drawRoundRect(new RectF(part[0] * w + (part[0] > 0 ? g / 2 : 0), 0, part[1] * w - (part[1] < 1 ? g / 2 : 0), h), r, r, p);
            }
        }
    }

    static final class Radio extends View {
        private final boolean on;
        Radio(android.content.Context c, boolean on) { super(c); this.on = on; }
        @Override protected void onDraw(Canvas c) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            float r = getWidth() / 2f;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(r / 5);
            p.setColor(on ? ACCENT : LINE);
            c.drawCircle(r, r, r * 0.8f, p);
            if (on) {
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(r, r, r * 0.42f, p);
            }
        }
    }
}
