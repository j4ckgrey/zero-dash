package com.j4ckgrey.zerodash;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

import java.util.HashMap;
import java.util.Map;

/**
 * Card icons: an app's own icon (from the phone), our widgets' and player's as drawn symbols on a
 * tinted square. Cached by key and size.
 */
final class Icons {
    private static final Map<String, Bitmap> cache = new HashMap<>();

    /** background tint of a widget kind / the player ("media") */
    static int tint(String kind) {
        switch (kind == null ? "" : kind) {
            case "music": return 0xFF3B2A55;
            case "today": return 0xFF1E3550;
            case "weather": return 0xFF3A2F12;
            case "clock": return 0xFF2A3039;
            case "upnext": return 0xFF2E2340;
            case "favorites": return 0xFF41222C;
            case "parking": return 0xFF143246;
            case "media": return Ui.ACCENT;
            default: return Ui.RAISED;
        }
    }

    static String name(String kind) {
        switch (kind == null ? "" : kind) {
            case "music": return "Now playing";
            case "today": return "Today";
            case "weather": return "Weather";
            case "clock": return "Clock";
            case "upnext": return "Up next";
            case "favorites": return "Favorites";
            case "parking": return "Parking";
            case "media": return "Music player";
            default: return kind;
        }
    }

    /** an app's icon, square, px */
    static Bitmap app(Context c, String pkg, int px) {
        String key = "app:" + pkg + ":" + px;
        Bitmap b = cache.get(key);
        if (b != null) return b;
        b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        try {
            Drawable d = c.getPackageManager().getApplicationIcon(pkg);
            d.setBounds(0, 0, px, px);
            d.draw(cv);
        } catch (PackageManager.NameNotFoundException e) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Ui.RAISED);
            cv.drawRoundRect(new RectF(0, 0, px, px), px * 0.28f, px * 0.28f, p);
        }
        cache.put(key, b);
        return b;
    }

    /** a widget kind's (or "media") symbol on its tinted square, px */
    static Bitmap widget(String kind, int px) {
        String key = "w:" + kind + ":" + px;
        Bitmap b = cache.get(key);
        if (b != null) return b;
        b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(tint(kind));
        c.drawRoundRect(new RectF(0, 0, px, px), px * 0.28f, px * 0.28f, p);
        boolean player = "media".equals(kind);
        Paint s = new Paint(Paint.ANTI_ALIAS_FLAG);
        s.setStyle(Paint.Style.STROKE);
        s.setStrokeWidth(px * 0.075f);
        s.setStrokeCap(Paint.Cap.ROUND);
        s.setStrokeJoin(Paint.Join.ROUND);
        s.setColor(player ? Ui.GROUND : "weather".equals(kind) ? Ui.ACCENT : Ui.TEXT);
        Paint f = new Paint(Paint.ANTI_ALIAS_FLAG);
        f.setColor(s.getColor());
        float u = px / 24f;                                  // a 24-unit icon grid, like the sketch's SVGs
        switch (kind == null ? "" : kind) {
            case "music":
            case "media": {
                Path n = new Path();
                n.moveTo(9 * u, 17 * u); n.lineTo(9 * u, 6 * u); n.lineTo(18 * u, 4.5f * u); n.lineTo(18 * u, 15 * u);
                c.drawPath(n, s);
                c.drawCircle(7 * u, 17 * u, 2.4f * u, f);
                c.drawCircle(16 * u, 15 * u, 2.4f * u, f);
                break;
            }
            case "weather":
                c.drawCircle(12 * u, 12 * u, 3.6f * u, s);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI / 4 * i;
                    c.drawLine((float) (12 * u + Math.cos(a) * 6.5 * u), (float) (12 * u + Math.sin(a) * 6.5 * u),
                            (float) (12 * u + Math.cos(a) * 8.5 * u), (float) (12 * u + Math.sin(a) * 8.5 * u), s);
                }
                break;
            case "clock":
                c.drawCircle(12 * u, 12 * u, 7.5f * u, s);
                c.drawLine(12 * u, 12 * u, 12 * u, 7.5f * u, s);
                c.drawLine(12 * u, 12 * u, 15.5f * u, 13.5f * u, s);
                break;
            case "today":
                c.drawRoundRect(new RectF(5 * u, 6.5f * u, 19 * u, 18.5f * u), 2 * u, 2 * u, s);
                c.drawLine(5 * u, 10.5f * u, 19 * u, 10.5f * u, s);
                c.drawLine(9 * u, 4.5f * u, 9 * u, 7.5f * u, s);
                c.drawLine(15 * u, 4.5f * u, 15 * u, 7.5f * u, s);
                break;
            case "upnext":
                c.drawLine(5 * u, 8 * u, 14 * u, 8 * u, s);
                c.drawLine(5 * u, 12 * u, 14 * u, 12 * u, s);
                c.drawLine(5 * u, 16 * u, 10 * u, 16 * u, s);
                Path t = new Path();
                t.moveTo(14 * u, 13.5f * u); t.lineTo(19.5f * u, 16 * u); t.lineTo(14 * u, 18.5f * u); t.close();
                c.drawPath(t, f);
                break;
            case "favorites": {
                Path h = new Path();
                h.moveTo(12 * u, 18.5f * u);
                h.cubicTo(5 * u, 14 * u, 4.5f * u, 9.5f * u, 7 * u, 7.5f * u);
                h.cubicTo(9 * u, 6 * u, 11 * u, 7 * u, 12 * u, 8.8f * u);
                h.cubicTo(13 * u, 7 * u, 15 * u, 6 * u, 17 * u, 7.5f * u);
                h.cubicTo(19.5f * u, 9.5f * u, 19 * u, 14 * u, 12 * u, 18.5f * u);
                c.drawPath(h, s);
                break;
            }
            case "parking": {
                Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
                tp.setColor(Ui.TEXT);
                tp.setTextSize(15 * u);
                tp.setFakeBoldText(true);
                tp.setTextAlign(Paint.Align.CENTER);
                c.drawText("P", 12 * u, 17.5f * u, tp);
                break;
            }
            default:
                c.drawCircle(12 * u, 12 * u, 3 * u, f);
        }
        cache.put(key, b);
        return b;
    }

    private Icons() { }
}
