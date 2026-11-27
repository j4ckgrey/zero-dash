package com.j4ckgrey.zerodash;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The look of the phone app (the 10-26 redesign, claude.ai/artifact/T2X2JfDiHWaq6jnbEmLSZe): amber on
 * near-black, Manrope (assets/manrope.ttf, variable), round surfaces, 44 dp+ targets.
 */
final class Ui {
    static final int GROUND = 0xFF0A0C0F, DEEP = 0xFF050608, SURFACE = 0xFF14171C, RAISED = 0xFF1C2027, LINE = 0xFF3A414B;
    static final int TEXT = 0xFFF2F4F7, SOFT = 0xFFB4BCC6, MUTED = 0xFF9AA3AE, ACCENT = 0xFFFFB020, GOOD = 0xFF3DDC84, DANGER = 0xFFFF8A7A;

    private static Typeface[] faces;                       // 400, 600, 700, 800

    static Typeface face(Context c, int weight) {
        if (faces == null) {
            faces = new Typeface[4];
            int[] ws = {400, 600, 700, 800};
            for (int i = 0; i < 4; i++) {
                try {
                    faces[i] = new Typeface.Builder(c.getAssets(), "manrope.ttf").setFontVariationSettings("'wght' " + ws[i]).build();
                } catch (Exception e) {
                    faces[i] = Typeface.create(Typeface.DEFAULT, ws[i], false);
                }
            }
        }
        return faces[weight >= 800 ? 3 : weight >= 700 ? 2 : weight >= 600 ? 1 : 0];
    }

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable round(Context c, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static GradientDrawable outline(Context c, int fill, int stroke, float widthDp, float radiusDp) {
        GradientDrawable g = round(c, fill, radiusDp);
        g.setStroke(dp(c, widthDp), stroke);
        return g;
    }

    /** a surface that shows a soft ripple when pressed */
    static RippleDrawable pressable(Context c, android.graphics.drawable.Drawable base, float radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), base, round(c, Color.WHITE, radiusDp));
    }

    static TextView text(Context c, String s, float sp, int color, int weight) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(face(c, weight));
        t.setIncludeFontPadding(false);
        return t;
    }

    /** the small all-caps label above a group */
    static TextView label(Context c, String s) {
        TextView t = text(c, s.toUpperCase(), 12, MUTED, 700);
        t.setLetterSpacing(0.08f);
        return t;
    }

    /** filled (amber, dark text) or quiet (raised surface, light text); height set by the caller's params */
    static Button button(Context c, String s, boolean filled) {
        Button b = new Button(c);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(face(c, filled ? 800 : 700));
        b.setTextColor(filled ? GROUND : TEXT);
        b.setBackground(pressable(c, round(c, filled ? ACCENT : RAISED, 16), 16));
        b.setStateListAnimator(null);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 16), 0, dp(c, 16), 0);
        return b;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams lp(Context c, int w, int hDp, float topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, hDp < 0 ? LinearLayout.LayoutParams.WRAP_CONTENT : dp(c, hDp));
        p.topMargin = dp(c, topDp);
        return p;
    }

    static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT, WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;

    static void gone(View v, boolean gone) { v.setVisibility(gone ? View.GONE : View.VISIBLE); }

    private Ui() { }
}
