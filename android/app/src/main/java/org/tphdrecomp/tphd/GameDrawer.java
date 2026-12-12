package org.tphdrecomp.tphd;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

// The drawer Back opens over the game (TphdActivity): continue, the text language (when the dump has more than
// one), the setup screen, quit. It slides in from the left in the app's style (Style).
// A controller drives it with its own cursor (the selected button glows; Android's focus is not used, as touch
// mode hides it): D-pad or left stick up/down, A presses, B closes (or goes back from the language page).
final class GameDrawer {
    private final Activity activity;
    private final FrameLayout shade;
    private final LinearLayout panel, page;
    private final List<Button> buttons = new ArrayList<>();
    private int selected;
    private boolean open, languagePage;
    private int stick;  // the left stick's last direction (-1 up, 1 down, 0 centre): one step per push

    GameDrawer(Activity a) {
        activity = a;
        float dp = Style.dp(a);
        shade = new FrameLayout(a);
        shade.setBackgroundColor(Color.argb(150, 0, 0, 0));
        shade.setVisibility(View.GONE);
        shade.setOnClickListener(v -> close());  // a tap beside the panel

        panel = new LinearLayout(a);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = (int) (24 * dp);
        panel.setPadding(pad, (int) (36 * dp), pad, pad);
        panel.setBackground(new LayerDrawable(new Drawable[] {Style.sky(),
            Style.frame(Color.TRANSPARENT, Style.GOLD_DARK, 2, dp)}));
        panel.setClickable(true);  // taps on the panel stay in it
        panel.addView(Style.title(a, a.getString(R.string.app_name), 24));
        panel.addView(Style.ornament(a, 90));
        page = new LinearLayout(a);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        ScrollView scroll = new ScrollView(a);  // the language page can be taller than the screen
        scroll.addView(page, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        TextView hint = Style.text(a, a.getString(R.string.drawer_controls), 11, Style.MUTED);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, (int) (10 * dp), 0, 0);
        panel.addView(hint);

        shade.addView(panel, new FrameLayout.LayoutParams((int) (360 * dp), ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.START));
        a.addContentView(shade, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT));
        mainPage();
    }

    // ---- pages

    private void mainPage() {
        languagePage = false;
        clear();
        item(activity.getString(R.string.drawer_resume), v -> close());
        if (GameLanguages.available(activity).size() > 1)
            item(activity.getString(R.string.drawer_language, activity.getString(GameLanguages.current(activity).name)),
                v -> languagesPage());
        item(activity.getString(R.string.drawer_setup), v -> toSetup());
        item(activity.getString(R.string.drawer_quit), v -> quit());
        note(activity.getString(R.string.drawer_note));
        select(0);
    }

    private void languagesPage() {
        languagePage = true;
        clear();
        GameLanguages.Language now = GameLanguages.current(activity);
        int current = 0;
        for (GameLanguages.Language l : GameLanguages.available(activity)) {
            String by = GameLanguages.translatedBy(activity, l);
            String label = (l == now ? "◆ " : "") + activity.getString(l.name)
                + (by != null ? "\n" + activity.getString(R.string.drawer_language_pack, by) : "");
            if (l == now) current = buttons.size();
            item(label, v -> {
                if (l == now) { mainPage(); return; }
                try {
                    GameLanguages.choose(activity, l);
                } catch (Exception e) {
                    Toast.makeText(activity, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
                    return;
                }
                restart();
            });
        }
        item(activity.getString(R.string.drawer_back), v -> mainPage());
        note(activity.getString(R.string.drawer_language_note));
        select(current);
    }

    private void clear() {
        page.removeAllViews();
        buttons.clear();
    }

    private void item(String text, View.OnClickListener click) {
        float dp = Style.dp(activity);
        Button b = Style.button(activity, text, click);
        b.setFocusable(false);  // the drawer's own cursor (select), not Android's focus
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, (int) (12 * dp), 0, 0);
        page.addView(b, lp);
        buttons.add(b);
    }

    private void note(String text) {
        TextView note = Style.text(activity, text, 12, Style.MUTED);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, (int) (16 * Style.dp(activity)), 0, 0);
        page.addView(note);
    }

    private void select(int i) {
        if (buttons.isEmpty()) return;
        selected = Math.floorMod(i, buttons.size());
        for (int k = 0; k < buttons.size(); k++) buttons.get(k).setSelected(k == selected);
        Button b = buttons.get(selected);
        b.post(() -> b.requestRectangleOnScreen(new android.graphics.Rect(0, 0, b.getWidth(), b.getHeight())));
    }

    // ---- open / close

    boolean isOpen() { return open; }

    void toggle() { if (open) close(); else show(); }

    void show() {
        if (open) return;
        open = true;
        mainPage();  // the language may have changed the label
        shade.setVisibility(View.VISIBLE);
        shade.bringToFront();
        shade.setAlpha(0f);
        shade.animate().alpha(1f).setDuration(150).start();
        panel.setTranslationX(-panel.getLayoutParams().width);
        panel.animate().translationX(0).setDuration(180).start();
    }

    void close() {
        if (!open) return;
        open = false;
        stick = 0;
        panel.animate().translationX(-panel.getWidth()).setDuration(150).start();
        shade.animate().alpha(0f).setDuration(150).withEndAction(() -> shade.setVisibility(View.GONE)).start();
        TphdActivity.hideSystemBars(activity.getWindow());
    }

    /** Back: closes, or leaves the language page */
    void back() {
        if (open && languagePage) mainPage();
        else toggle();
    }

    // ---- controller

    /** a key while open: everything is the drawer's (the game gets nothing) */
    boolean key(KeyEvent e) {
        final boolean down = e.getAction() == KeyEvent.ACTION_DOWN, up = e.getAction() == KeyEvent.ACTION_UP;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) select(selected - 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) select(selected + 1);
                return true;
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (up && !buttons.isEmpty()) buttons.get(selected).performClick();
                return true;
            case KeyEvent.KEYCODE_BUTTON_B:
            case KeyEvent.KEYCODE_ESCAPE:
                if (up) back();
                return true;
            default:
                return true;
        }
    }

    /** the sticks and the D-pad hat while open: up/down move the cursor, one step per push */
    boolean motion(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return true;
        float y = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
        if (Math.abs(y) < 0.5f) y = e.getAxisValue(MotionEvent.AXIS_Y);
        int dir = y < -0.6f ? -1 : y > 0.6f ? 1 : Math.abs(y) < 0.3f ? 0 : stick;
        if (dir != stick && dir != 0) select(selected + dir);
        stick = dir;
        return true;
    }

    // ---- leaving

    private void toSetup() {
        // the setup screen runs in its own process (":setup"), so the game's can end
        activity.startActivity(new Intent(activity, SetupActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        activity.finishAndRemoveTask();
        panel.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 400);
    }

    /** a new language: the game reads it only when it starts, so it starts again (through the setup process) */
    private void restart() {
        activity.startActivity(new Intent(activity, SetupActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(SetupActivity.EXTRA_PLAY, true));
        activity.finishAndRemoveTask();
        panel.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
    }

    private void quit() {
        activity.finishAndRemoveTask();
        panel.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
    }
}
