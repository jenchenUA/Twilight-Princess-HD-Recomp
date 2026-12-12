package org.tphdrecomp.tphd;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

// The app's own look (setup screen, the in-game drawer, dialogs): a twilight sky from dark teal to amber,
// gold frames, serif type; the focused control glows, so a controller always shows where it is.
final class Style {
    private Style() {}

    static final int GOLD = Color.rgb(232, 196, 110), GOLD_DARK = Color.rgb(168, 132, 62),
        CREAM = Color.rgb(240, 228, 196), MUTED = Color.rgb(150, 160, 150);

    static float dp(Context c) { return c.getResources().getDisplayMetrics().density; }

    static Drawable sky() {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {Color.rgb(14, 30, 34), Color.rgb(9, 14, 16), Color.rgb(9, 12, 13), Color.rgb(48, 28, 12)});
    }

    /** a panel: dark fill, a gold frame */
    static GradientDrawable frame(int fill, int stroke, int width, float dp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setStroke(Math.max(1, (int) (width * dp)), stroke);
        d.setCornerRadius(3 * dp);
        return d;
    }

    static TextView title(Context c, CharSequence text, float size) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(GOLD);
        t.setTextSize(size);
        t.setLetterSpacing(0.06f);
        t.setTypeface(Typeface.create(Typeface.SERIF, Typeface.BOLD));
        t.setShadowLayer(18 * dp(c), 0, 0, Color.argb(150, 230, 170, 60));
        t.setGravity(Gravity.CENTER);
        return t;
    }

    static TextView text(Context c, CharSequence text, float size, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(size);
        t.setTypeface(Typeface.SERIF);
        return t;
    }

    static Button button(Context c, CharSequence text, View.OnClickListener click) {
        float dp = dp(c);
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(click);
        b.setTypeface(Typeface.create(Typeface.SERIF, Typeface.BOLD));
        b.setTextSize(16);
        b.setLetterSpacing(0.03f);
        b.setStateListAnimator(null);
        b.setPadding((int) (22 * dp), (int) (10 * dp), (int) (22 * dp), (int) (10 * dp));
        b.setMinHeight((int) (48 * dp));
        b.setFocusable(true);
        b.setTextColor(new ColorStateList(
            new int[][] {{-android.R.attr.state_enabled}, {android.R.attr.state_focused}, {android.R.attr.state_selected},
                {android.R.attr.state_pressed}, {}},
            new int[] {Color.rgb(95, 100, 95), Color.WHITE, Color.WHITE, Color.WHITE, CREAM}));
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {-android.R.attr.state_enabled}, frame(Color.argb(150, 18, 22, 22), Color.rgb(70, 72, 66), 1, dp));
        bg.addState(new int[] {android.R.attr.state_pressed}, frame(Color.rgb(92, 66, 26), Color.rgb(255, 226, 140), 2, dp));
        bg.addState(new int[] {android.R.attr.state_focused}, frame(Color.rgb(66, 50, 22), Color.rgb(255, 214, 110), 3, dp));
        // selected: a controller cursor of our own (GameDrawer), looks focused
        bg.addState(new int[] {android.R.attr.state_selected}, frame(Color.rgb(66, 50, 22), Color.rgb(255, 214, 110), 3, dp));
        bg.addState(new int[] {}, frame(Color.argb(220, 20, 28, 28), GOLD_DARK, 2, dp));
        b.setBackground(bg);
        return b;
    }

    /** a thin gold rule with a diamond in the middle */
    static View ornament(Context c, int halfWidthDp) {
        float dp = dp(c);
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER);
        row.setPadding(0, (int) (10 * dp), 0, (int) (4 * dp));
        for (int i = 0; i < 3; i++) {
            if (i == 1) {
                TextView diamond = text(c, "◆", 12, GOLD);
                diamond.setPadding((int) (10 * dp), 0, (int) (10 * dp), 0);
                row.addView(diamond);
                continue;
            }
            View line = new View(c);
            line.setBackground(new GradientDrawable(i == 0 ? GradientDrawable.Orientation.LEFT_RIGHT
                : GradientDrawable.Orientation.RIGHT_LEFT, new int[] {Color.TRANSPARENT, GOLD_DARK}));
            row.addView(line, new LinearLayout.LayoutParams((int) (halfWidthDp * dp), Math.max(1, (int) dp)));
        }
        return row;
    }

    /** the progress bar: a framed dark track, filled with a warm gold gradient */
    static Drawable bar(float dp) {
        GradientDrawable track = frame(Color.rgb(12, 16, 16), GOLD_DARK, 1, dp);
        GradientDrawable fill = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
            new int[] {Color.rgb(150, 96, 30), Color.rgb(240, 200, 100)});
        fill.setCornerRadius(2 * dp);
        ClipDrawable clip = new ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new Drawable[] {track, clip});
        int inset = (int) (2 * dp);
        layers.setLayerInset(1, inset, inset, inset, inset);
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        return layers;
    }

    /** a dialog in this style: its content is a framed panel on the sky */
    static AlertDialog dialog(Context c, CharSequence heading, View body) {
        float dp = dp(c);
        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (22 * dp);
        panel.setPadding(pad, pad, pad, pad);
        LayerDrawable bg = new LayerDrawable(new Drawable[] {sky(), frame(Color.TRANSPARENT, GOLD_DARK, 2, dp)});
        panel.setBackground(bg);
        panel.addView(title(c, heading, 22));
        panel.addView(ornament(c, 120));
        panel.addView(body);
        AlertDialog d = new AlertDialog.Builder(c).setView(panel).create();
        d.setOnShowListener(x -> {
            if (d.getWindow() != null) d.getWindow().setBackgroundDrawable(new GradientDrawable());
        });
        return d;
    }
}
