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

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// The drawer Back opens over the game (TphdActivity): continue, settings (languages, Cemu packs, the Vulkan driver,
// the log, the setup screen), quit. The app starts the game without the setup screen once it is prepared, so the
// settings are here. It slides in from the left in the app's style (Style).
// A controller drives it with its own cursor (the selected button glows; Android's focus is not used, as touch
// mode hides it): D-pad or left stick up/down, A presses, B closes (or goes back a page).
final class GameDrawer {
    private static final String MARK = "◆ ";
    private final Activity activity;
    private final FrameLayout shade;
    private final LinearLayout panel, page;
    private final List<Button> buttons = new ArrayList<>();
    private int selected;
    private boolean open;
    private Runnable current, parent;  // the page shown and the one Back goes to (null: closes)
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
        ScrollView scroll = new ScrollView(a);  // a page can be taller than the screen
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

    /** shows a page; Back goes to `parent` (null: closes the drawer) */
    private void page(Runnable self, Runnable parent) {
        current = self;
        this.parent = parent;
        clear();
    }

    private void mainPage() {
        page(this::mainPage, null);
        item(activity.getString(R.string.drawer_resume), v -> close());
        applyItem();
        item(activity.getString(R.string.drawer_settings), v -> settingsPage());
        item(activity.getString(R.string.drawer_quit), v -> quit());
        note(activity.getString(R.string.drawer_note));
        select(0);
    }

    /** what the setup screen sets, but for the dump */
    private void settingsPage() {
        page(this::settingsPage, this::mainPage);
        applyItem();
        if (GameLanguages.available(activity).size() > 1)
            item(activity.getString(R.string.drawer_language, activity.getString(GameLanguages.current(activity).name)),
                v -> languagesPage());
        item(activity.getString(R.string.packs_button), v -> packsPage());
        VulkanDrivers.Driver d = VulkanDrivers.selected(activity);
        item(activity.getString(R.string.driver_button) + "\n" + (d == null ? activity.getString(R.string.driver_system) : d.label()),
            v -> driversPage());
        item(activity.getString(R.string.app_language), v -> appLanguagePage());
        item(activity.getString(R.string.share_log), v -> LogShare.share(activity));
        item(activity.getString(R.string.drawer_setup), v -> toSetup());
        backItem();
        select(0);
    }

    /** packs or the driver were changed: the game reads them only when it starts */
    private void applyItem() {
        if (TphdActivity.settingsChanged(activity)) item(activity.getString(R.string.drawer_apply), v -> restart());
    }

    private void backItem() {
        Runnable to = parent;
        item(activity.getString(R.string.drawer_back), v -> to.run());
    }

    private void languagesPage() {
        page(this::languagesPage, this::settingsPage);
        GameLanguages.Language now = GameLanguages.current(activity);
        int at = 0;
        for (GameLanguages.Language l : GameLanguages.available(activity)) {
            String by = GameLanguages.translatedBy(activity, l);
            String label = (l == now ? MARK : "") + activity.getString(l.name)
                + (by != null ? "\n" + activity.getString(R.string.drawer_language_pack, by) : "");
            if (l == now) at = buttons.size();
            item(label, v -> {
                if (l == now) { settingsPage(); return; }
                if (attempt(() -> GameLanguages.choose(activity, l))) restart();
            });
        }
        backItem();
        note(activity.getString(R.string.drawer_language_note));
        select(at);
    }

    private void packsPage() {
        page(this::packsPage, this::settingsPage);
        applyItem();
        for (File pack : CemuPacks.codePacks(activity)) item(CemuPacks.title(pack), v -> codePackPage(pack));
        for (File pack : CemuPacks.filePacks(activity)) {
            boolean leaving = CemuPacks.removalAsked(activity, pack);
            item(CemuPacks.title(pack) + "\n" + activity.getString(leaving ? R.string.packs_leaving
                : CemuPacks.pending(activity, pack) ? R.string.packs_next_start : R.string.packs_file),
                v -> filePackPage(pack));
        }
        item(activity.getString(R.string.packs_add), v -> pick(PickActivity.PACK));
        backItem();
        note(activity.getString(R.string.drawer_packs_note));
        select(0);
    }

    /** a code pack: its presets (each press: the next one) and Remove */
    private void codePackPage(File pack) {
        page(() -> codePackPage(pack), this::packsPage);
        heading(CemuPacks.title(pack));
        Map<String, String> chosen = new LinkedHashMap<>(CemuPacks.choices(pack));
        for (CemuPacks.Category cat : CemuPacks.categories(pack)) {
            if (!cat.presets.contains(chosen.get(cat.name))) chosen.put(cat.name, cat.presets.get(cat.defaultIndex));
            String label = cat.name.isEmpty() ? activity.getString(R.string.packs_preset) : cat.name;
            item(label + "\n" + chosen.get(cat.name), v -> {
                int i = (cat.presets.indexOf(chosen.get(cat.name)) + 1) % cat.presets.size();
                chosen.put(cat.name, cat.presets.get(i));
                attempt(() -> CemuPacks.choose(pack, chosen));
                ((Button) v).setText(label + "\n" + cat.presets.get(i));
                select(buttons.indexOf(v));  // touch: the cursor goes along
            });
        }
        item(activity.getString(R.string.packs_remove), v -> {
            OnDeviceGame.deleteTree(pack);  // the running game has its code built in and does not read the pack
            packsPage();
        });
        backItem();
        select(0);
    }

    private void filePackPage(File pack) {
        page(() -> filePackPage(pack), this::packsPage);
        heading(CemuPacks.title(pack));
        boolean leaving = CemuPacks.removalAsked(activity, pack);
        item(activity.getString(leaving ? R.string.packs_keep : R.string.packs_remove), v -> {
            attempt(() -> CemuPacks.askRemoval(activity, pack, !leaving));
            packsPage();
        });
        backItem();
        select(0);
    }

    private void driversPage() {
        page(this::driversPage, this::settingsPage);
        applyItem();
        VulkanDrivers.Driver now = VulkanDrivers.selected(activity);
        int at = buttons.size();
        item((now == null ? MARK : "") + activity.getString(R.string.driver_system), v -> {
            attempt(() -> VulkanDrivers.select(activity, null));
            driversPage();
        });
        for (VulkanDrivers.Driver d : VulkanDrivers.installed(activity)) {
            boolean on = now != null && now.dir.equals(d.dir);
            if (on) at = buttons.size();
            item((on ? MARK : "") + d.label(), v -> { if (on) driversPage(); else driverPage(d); });
        }
        item(activity.getString(R.string.driver_add), v -> pick(PickActivity.DRIVER));
        backItem();
        note(activity.getString(R.string.drawer_driver_note));
        select(TphdActivity.settingsChanged(activity) ? 0 : at);
    }

    /** a driver that is not the chosen one */
    private void driverPage(VulkanDrivers.Driver d) {
        page(() -> driverPage(d), this::driversPage);
        heading(d.label());
        item(activity.getString(R.string.driver_use), v -> {
            attempt(() -> VulkanDrivers.select(activity, d));
            driversPage();
        });
        if (!TphdActivity.usesDriver(d)) item(activity.getString(R.string.packs_remove), v -> {
            attempt(() -> VulkanDrivers.remove(activity, d));
            driversPage();
        });
        backItem();
        select(0);
    }

    private void appLanguagePage() {
        page(this::appLanguagePage, this::settingsPage);
        android.app.LocaleManager lm = activity.getSystemService(android.app.LocaleManager.class);
        String now = lm.getApplicationLocales().isEmpty() ? "" : lm.getApplicationLocales().get(0).getLanguage();
        String[][] choices = {{"", activity.getString(R.string.app_language_system)}, {"en", "English"}, {"uk", "Українська"}};
        int at = 0;
        for (String[] c : choices) {
            if (c[0].equals(now)) at = buttons.size();
            // TphdActivity.onConfigurationChanged makes the drawer again in the new language
            item((c[0].equals(now) ? MARK : "") + c[1], v -> lm.setApplicationLocales(c[0].isEmpty()
                ? android.os.LocaleList.getEmptyLocaleList() : android.os.LocaleList.forLanguageTags(c[0])));
        }
        backItem();
        note(activity.getString(R.string.app_language_note));
        select(at);
    }

    private interface Step { void run() throws Exception; }

    private boolean attempt(Step s) {
        try {
            s.run();
            return true;
        } catch (Exception e) {
            Toast.makeText(activity, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void pick(String what) {
        activity.startActivity(new Intent(activity, PickActivity.class).setAction(what).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** the game's window is back (from the file picker, the share sheet): the open page may have changed */
    void resumed() {
        if (!open) return;
        int at = selected;
        current.run();
        select(Math.min(at, buttons.size() - 1));
    }

    /** the drawer in a new language, on the page that chooses it */
    void replace(GameDrawer old) {
        ((ViewGroup) old.shade.getParent()).removeView(old.shade);
        if (!old.open) return;
        open = true;
        shade.setVisibility(View.VISIBLE);
        appLanguagePage();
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

    private void heading(String text) {
        TextView t = Style.text(activity, text, 17, Style.GOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, (int) (10 * Style.dp(activity)), 0, 0);
        page.addView(t);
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

    /** Back: closes, or leaves a page */
    void back() {
        if (open && parent != null) parent.run();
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

    /** new settings: the game reads them only when it starts, so it starts again, through the setup process, which
     * first prepares the game when the code packs need it */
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
