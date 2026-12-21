package org.tphdrecomp.tphd;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// The app's first screen: choose your dump (from any folder), the app prepares the game on the
// device (SetupService), and Play starts it once it is ready. Also: Cemu packs (CemuPacks) and the
// Vulkan driver (VulkanDrivers). Once the game is ready the app icon starts it without this screen (skip);
// the drawer over the game (GameDrawer) has the same settings and opens this screen, as does the icon's
// "Settings" shortcut, for when the game does not start.
public class SetupActivity extends Activity {
    /** start the game as soon as the screen opens, prepared first if it has to be (GameDrawer: the game starts
     * again with other settings) */
    static final String EXTRA_PLAY = "play";
    private static final int PICK_DUMP = 1, PICK_KEYS = 2, PICK_PACK = 3, PICK_DRIVER = 4;
    private TextView state, detail, extras;
    private ProgressBar bar;
    private Button pick, prepare, cancel, play, packs, driver, language;
    private Uri pendingDump;  // a disc image waiting for its keys file
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); handler.postDelayed(this, 500); }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved == null && skip()) {
            startGame();
            finish();
            return;
        }
        if (saved != null) pendingDump = saved.getParcelable("dump", Uri.class);
        float dp = Style.dp(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = (int) (28 * dp);
        root.setPadding(pad, pad, pad, pad);

        root.addView(Style.title(this, getString(R.string.app_name), 34));
        root.addView(Style.ornament(this, 180));

        state = Style.text(this, "", 19, Style.CREAM);
        state.setGravity(Gravity.CENTER);
        state.setPadding(0, (int) (20 * dp), 0, (int) (8 * dp));
        root.addView(state);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setProgressDrawable(Style.bar(dp));
        bar.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Style.GOLD));
        root.addView(bar, new LinearLayout.LayoutParams((int) (480 * dp), (int) (14 * dp)));

        detail = Style.text(this, "", 13, Style.MUTED);
        detail.setGravity(Gravity.CENTER);
        detail.setPadding(0, (int) (8 * dp), 0, (int) (14 * dp));
        root.addView(detail);

        LinearLayout main = row();
        pick = add(main, Style.button(this, getString(R.string.setup_pick), v -> pickDump()));
        prepare = add(main, Style.button(this, getString(R.string.setup_prepare), v -> start(null, null)));
        cancel = add(main, Style.button(this, getString(R.string.setup_cancel), v -> {
            playWhenReady = false;
            SetupService.cancel(this);
        }));
        play = add(main, Style.button(this, getString(R.string.setup_play), v -> play()));
        root.addView(main);

        root.addView(Style.ornament(this, 180));
        LinearLayout more = row();
        packs = add(more, Style.button(this, getString(R.string.packs_button), v -> packsDialog()));
        driver = add(more, Style.button(this, getString(R.string.driver_button), v -> driverDialog()));
        language = add(more, Style.button(this, getString(R.string.language_button), v -> languageDialog()));
        add(more, Style.button(this, getString(R.string.app_language), v -> appLanguageDialog()));
        root.addView(more);
        LinearLayout help = row();
        add(help, Style.button(this, getString(R.string.share_log), v -> LogShare.share(this)));
        root.addView(help);
        extras = Style.text(this, "", 13, Style.MUTED);
        extras.setGravity(Gravity.CENTER);
        extras.setPadding(0, (int) (8 * dp), 0, 0);
        root.addView(extras);

        TextView note = Style.text(this, getString(R.string.setup_note), 12, android.graphics.Color.rgb(125, 135, 128));
        note.setTypeface(android.graphics.Typeface.SERIF, android.graphics.Typeface.ITALIC);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, (int) (18 * dp), 0, 0);
        root.addView(note);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackground(Style.sky());
        scroll.addView(root);
        setContentView(scroll);
        play.requestFocus();  // a controller can press it
        playIfAsked(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {  // singleTask: the screen was open already
        super.onNewIntent(intent);
        playIfAsked(intent);
    }

    /** opened by the app icon with the game ready, and nothing to tell the player */
    private boolean skip() {
        return Intent.ACTION_MAIN.equals(getIntent().getAction()) && !getIntent().getBooleanExtra(EXTRA_PLAY, false)
            && !SetupService.status().running && OnDeviceGame.isReady(this) && LogShare.unseenCrash(this) == null;
    }

    private boolean playWhenReady;  // EXTRA_PLAY, and the game is being prepared for it

    private void playIfAsked(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(EXTRA_PLAY, false)) return;
        intent.removeExtra(EXTRA_PLAY);
        handler.postDelayed(() -> {  // after the old game process has ended
            if (OnDeviceGame.isReady(this)) play();
            else if (OnDeviceGame.hasGameFiles(this)) {
                playWhenReady = true;  // refresh() starts it
                start(null, null);
            }
        }, 1200);
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER);
        return r;
    }

    private Button add(LinearLayout parent, Button b) {
        float dp = Style.dp(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins((int) (8 * dp), (int) (4 * dp), (int) (8 * dp), (int) (4 * dp));
        parent.addView(b, lp);
        return b;
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(tick);
        crashNote();
    }

    /** Once after the game ended abnormally (crash, not responding, killed for memory): offer the problem report. */
    private void crashNote() {
        android.app.ApplicationExitInfo e = LogShare.unseenCrash(this);
        if (e == null) return;
        LogShare.markSeen(this, e);
        LinearLayout body = column();
        String when = new java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault())
            .format(new java.util.Date(e.getTimestamp()));
        TextView text = Style.text(this, getString(R.string.crash_note, when, LogShare.reasonName(e.getReason())), 15, Style.CREAM);
        text.setGravity(Gravity.CENTER);
        text.setPadding(0, 0, 0, (int) (12 * Style.dp(this)));
        body.addView(text);
        AlertDialog[] dialog = new AlertDialog[1];
        LinearLayout buttons = row();
        Button share = add(buttons, Style.button(this, getString(R.string.share_log), v -> {
            dialog[0].dismiss();
            LogShare.share(this);
        }));
        add(buttons, Style.button(this, getString(R.string.dialog_close), v -> dialog[0].dismiss()));
        body.addView(buttons);
        dialog[0] = Style.dialog(this, getString(R.string.crash_title), body);
        dialog[0].show();
        share.requestFocus();
    }
    @Override protected void onPause() { handler.removeCallbacks(tick); super.onPause(); }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putParcelable("dump", pendingDump);
    }

    private void refresh() {
        SetupService.Status s = SetupService.status();
        boolean ready = !s.running && OnDeviceGame.isReady(this);
        if (ready && playWhenReady) {
            playWhenReady = false;
            play();
            return;
        }
        boolean files = OnDeviceGame.hasGameFiles(this);
        String text, more = "";
        if (s.running) {
            text = s.step;
            if (s.total > 0) text += String.format(" — %d%%", (int) (100L * s.done / s.total));
            more = s.detail;
        } else if (ready) {
            text = getString(R.string.setup_ready);
            more = getString(R.string.setup_ready_hint);  // from now on the icon skips this screen
        } else if (s.error != null) {
            text = getString(R.string.setup_failed);
            more = s.error;
        } else if (files) {
            text = getString(files && OnDeviceGame.hasOtherBuild(this)
                ? R.string.setup_needs_update : R.string.setup_files_found);
        } else {
            text = getString(R.string.setup_choose);
        }
        if (!s.running && s.step != null && s.step.startsWith(getString(R.string.packs_added_prefix))) more = s.step;
        state.setText(text);
        detail.setText(more);
        bar.setVisibility(s.running ? View.VISIBLE : View.INVISIBLE);
        // the screen stays on while the game is prepared here (the work goes on with it off too)
        if (s.running) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        bar.setIndeterminate(s.total == 0);
        if (s.total > 0) { bar.setMax(s.total); bar.setProgress(s.done); }
        pick.setEnabled(!s.running);
        packs.setEnabled(!s.running);
        prepare.setVisibility(!s.running && !ready && files ? View.VISIBLE : View.GONE);
        cancel.setVisibility(s.running ? View.VISIBLE : View.GONE);
        boolean wasEnabled = play.isEnabled();
        play.setEnabled(ready);
        if (ready && !wasEnabled) play.requestFocus();
        language.setVisibility(GameLanguages.available(this).size() > 1 ? View.VISIBLE : View.GONE);
        VulkanDrivers.Driver d = VulkanDrivers.selected(this);
        int codePacks = CemuPacks.codePacks(this).size();
        String extra = getString(R.string.setup_extras, d == null ? getString(R.string.driver_system) : d.label(), codePacks);
        if (GameLanguages.available(this).size() > 1)
            extra += " · " + getString(GameLanguages.current(this).name);
        extras.setText(extra);
    }

    // ---- dump

    private void pickDump() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        startActivityForResult(i, PICK_DUMP);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (request == PICK_DUMP) {
            String name = name(uri).toLowerCase();
            if (name.endsWith(".wud") || name.endsWith(".wux")) {
                // a disc image needs the disc key and the common key: Cemu's keys.txt has both
                pendingDump = uri;
                state.setText(R.string.setup_pick_keys);
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                startActivityForResult(i, PICK_KEYS);
                return;
            }
            start(uri, null);
        } else if (request == PICK_KEYS && pendingDump != null) {
            start(pendingDump, uri);
            pendingDump = null;
        } else if (request == PICK_PACK) {
            SetupService.addPack(this, uri);
        } else if (request == PICK_DRIVER) {
            try {
                VulkanDrivers.Driver d = VulkanDrivers.install(this, uri);
                VulkanDrivers.select(this, d);
                Toast.makeText(this, getString(R.string.driver_installed, d.label()), Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
            }
            driverDialog();
        }
        refresh();
    }

    private void start(Uri dump, Uri keys) {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 0);  // the progress notification
        SetupService.start(this, dump, keys);
        refresh();
    }

    private String name(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) {
        }
        return "";
    }

    private void play() {
        if (!OnDeviceGame.isReady(this)) return;
        startGame();
        finish();
    }

    private void startGame() {
        if (!gameRunning()) {
            try {
                CemuPacks.removeAsked(this);
            } catch (Exception e) {
                Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
            }
        }
        File built = OnDeviceGame.builtLibrary(this);
        if (built != null) built.setLastModified(System.currentTimeMillis());  // SetupService keeps the builds used last
        startActivity(new Intent(this, TphdActivity.class));
    }

    /** the game's process (the app's main one) is there, perhaps in the background */
    private boolean gameRunning() {
        List<android.app.ActivityManager.RunningAppProcessInfo> all =
            getSystemService(android.app.ActivityManager.class).getRunningAppProcesses();
        if (all != null) for (android.app.ActivityManager.RunningAppProcessInfo p : all)
            if (p.processName.equals(getPackageName())) return true;
        return false;
    }

    // ---- Cemu packs

    private LinearLayout column() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        return c;
    }

    private void packsDialog() {
        LinearLayout body = column();
        float dp = Style.dp(this);
        AlertDialog[] dialog = new AlertDialog[1];
        List<File> list = CemuPacks.codePacks(this);
        TextView codeHeading = Style.text(this, getString(R.string.packs_code), 15, Style.GOLD);
        codeHeading.setGravity(Gravity.CENTER);
        codeHeading.setPadding(0, 0, 0, (int) (4 * dp));
        body.addView(codeHeading);
        if (list.isEmpty()) {
            TextView none = Style.text(this, getString(R.string.packs_empty), 14, Style.MUTED);
            none.setGravity(Gravity.CENTER);
            body.addView(none);
        }
        for (File pack : list) {
            LinearLayout r = row();
            TextView label = Style.text(this, CemuPacks.title(pack), 16, Style.CREAM);
            label.setPadding(0, 0, (int) (12 * dp), 0);
            r.addView(label);
            if (!CemuPacks.categories(pack).isEmpty())
                add(r, Style.button(this, getString(R.string.packs_presets), v -> { dialog[0].dismiss(); presetsDialog(pack); }));
            add(r, Style.button(this, getString(R.string.packs_remove), v -> {
                OnDeviceGame.deleteTree(pack);
                dialog[0].dismiss();
                packsDialog();
            }));
            body.addView(r);
        }
        List<File> files = CemuPacks.filePacks(this);
        if (!files.isEmpty()) {
            TextView heading = Style.text(this, getString(R.string.packs_files), 15, Style.GOLD);
            heading.setGravity(Gravity.CENTER);
            heading.setPadding(0, (int) (12 * dp), 0, (int) (4 * dp));
            body.addView(heading);
        }
        for (File pack : files) {
            LinearLayout r = row();
            String label = CemuPacks.title(pack)
                + (CemuPacks.pending(this, pack) ? " — " + getString(R.string.packs_next_start) : "");
            TextView text = Style.text(this, label, 16, Style.CREAM);
            text.setPadding(0, 0, (int) (12 * dp), 0);
            r.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));  // long names wrap
            add(r, Style.button(this, getString(R.string.packs_remove), v -> {
                try {
                    CemuPacks.removeFilePack(this, pack);
                } catch (Exception e) {
                    Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
                }
                dialog[0].dismiss();
                packsDialog();
            }));
            body.addView(r);
        }
        ScrollView scroll = new ScrollView(this);  // many packs: the list scrolls, the note and the buttons stay
        scroll.addView(body, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout outer = column();
        outer.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        TextView note = Style.text(this, getString(R.string.packs_note), 12, Style.MUTED);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, (int) (12 * dp), 0, (int) (8 * dp));
        outer.addView(note);
        LinearLayout buttons = row();
        Button addButton = add(buttons, Style.button(this, getString(R.string.packs_add), v -> {
            dialog[0].dismiss();
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_PACK);
        }));
        add(buttons, Style.button(this, getString(R.string.dialog_close), v -> dialog[0].dismiss()));
        outer.addView(buttons);
        dialog[0] = Style.dialog(this, getString(R.string.packs_button), outer);
        dialog[0].show();
        addButton.requestFocus();
    }

    private void presetsDialog(File pack) {
        LinearLayout body = column();
        float dp = Style.dp(this);
        List<CemuPacks.Category> cats = CemuPacks.categories(pack);
        Map<String, String> chosen = new LinkedHashMap<>(CemuPacks.choices(pack));
        for (CemuPacks.Category cat : cats) {
            if (!chosen.containsKey(cat.name) || !cat.presets.contains(chosen.get(cat.name)))
                chosen.put(cat.name, cat.presets.get(cat.defaultIndex));
            LinearLayout r = row();
            TextView label = Style.text(this, cat.name.isEmpty() ? getString(R.string.packs_preset) : cat.name, 15, Style.CREAM);
            label.setPadding(0, 0, (int) (12 * dp), 0);
            r.addView(label);
            Button value = Style.button(this, chosen.get(cat.name), null);
            value.setOnClickListener(v -> {  // each press: the next preset (a controller needs no list)
                int i = (cat.presets.indexOf(chosen.get(cat.name)) + 1) % cat.presets.size();
                chosen.put(cat.name, cat.presets.get(i));
                value.setText(cat.presets.get(i));
            });
            add(r, value);
            body.addView(r);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        LinearLayout outer = column();
        outer.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        AlertDialog[] dialog = new AlertDialog[1];
        LinearLayout buttons = row();
        add(buttons, Style.button(this, getString(R.string.packs_save), v -> {
            try {
                CemuPacks.choose(pack, chosen);
            } catch (Exception e) {
                Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
            }
            dialog[0].dismiss();
            refresh();
        }));
        add(buttons, Style.button(this, getString(R.string.dialog_close), v -> dialog[0].dismiss()));
        outer.addView(buttons);
        dialog[0] = Style.dialog(this, CemuPacks.title(pack), outer);
        dialog[0].show();
    }

    // ---- the app's own language (Android's per-app language, res/xml/locales_config.xml)

    private void appLanguageDialog() {
        android.app.LocaleManager lm = getSystemService(android.app.LocaleManager.class);
        String now = lm.getApplicationLocales().isEmpty() ? "" : lm.getApplicationLocales().get(0).getLanguage();
        String[][] choices = {{"", getString(R.string.app_language_system)}, {"en", "English"}, {"uk", "Українська"}};
        LinearLayout body = column();
        AlertDialog[] dialog = new AlertDialog[1];
        Button chosen = null;
        for (String[] c : choices) {
            Button b = Style.button(this, (c[0].equals(now) ? "\u25C6 " : "") + c[1], v -> {
                dialog[0].dismiss();
                // Android saves it, applies it to every process of the app and recreates the open screens
                lm.setApplicationLocales(c[0].isEmpty() ? android.os.LocaleList.getEmptyLocaleList()
                                                        : android.os.LocaleList.forLanguageTags(c[0]));
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, (int) (4 * Style.dp(this)), 0, (int) (4 * Style.dp(this)));
            body.addView(b, lp);
            if (chosen == null || c[0].equals(now)) chosen = b;
        }
        TextView note = Style.text(this, getString(R.string.app_language_note), 12, Style.MUTED);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, (int) (12 * Style.dp(this)), 0, (int) (8 * Style.dp(this)));
        body.addView(note);
        LinearLayout buttons = row();
        add(buttons, Style.button(this, getString(R.string.dialog_close), v -> dialog[0].dismiss()));
        body.addView(buttons);
        dialog[0] = Style.dialog(this, getString(R.string.app_language), body);
        dialog[0].show();
        chosen.requestFocus();
    }

    // ---- text language (the dump's languages: GameLanguages)

    private void languageDialog() {
        LinearLayout body = column();
        AlertDialog[] dialog = new AlertDialog[1];
        GameLanguages.Language now = GameLanguages.current(this);
        Button first = null;
        for (GameLanguages.Language l : GameLanguages.available(this)) {
            String by = GameLanguages.translatedBy(this, l);
            String label = (l == now ? "\u25C6 " : "") + getString(l.name)
                + (by != null ? "\n" + getString(R.string.drawer_language_pack, by) : "");
            Button b = Style.button(this, label, v -> {
                try {
                    GameLanguages.choose(this, l);
                } catch (Exception e) {
                    Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_LONG).show();
                }
                dialog[0].dismiss();
                refresh();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, (int) (4 * Style.dp(this)), 0, (int) (4 * Style.dp(this)));
            body.addView(b, lp);
            if (first == null || l == now) first = b;
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout outer = column();
        outer.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout buttons = row();
        add(buttons, Style.button(this, getString(R.string.dialog_close), v -> dialog[0].dismiss()));
        outer.addView(buttons);
        dialog[0] = Style.dialog(this, getString(R.string.language_button), outer);
        dialog[0].show();
        if (first != null) first.requestFocus();
    }

    // ---- Vulkan driver

    private void driverDialog() {
        float dp = Style.dp(this);
        LinearLayout body = column();
        AlertDialog[] dialog = new AlertDialog[1];
        VulkanDrivers.Driver current = VulkanDrivers.selected(this);
        String mark = "\u25C6 ";
        View.OnClickListener useSystem = v -> {
            try { VulkanDrivers.select(this, null); } catch (Exception ignored) {}
            dialog[0].dismiss();
            refresh();
        };
        Button system = Style.button(this, (current == null ? mark : "") + getString(R.string.driver_system), useSystem);
        body.addView(system, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        Button chosen = system;
        for (VulkanDrivers.Driver d : VulkanDrivers.installed(this)) {
            // a row: the driver (takes the width, its name wraps) and Remove
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(0, (int) (8 * dp), 0, 0);
            boolean on = current != null && current.dir.equals(d.dir);
            Button use = Style.button(this, (on ? mark : "") + d.label(), v -> {
                try { VulkanDrivers.select(this, d); } catch (Exception ignored) {}
                dialog[0].dismiss();
                refresh();
            });
            r.addView(use, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            Button remove = Style.button(this, getString(R.string.packs_remove), v -> {
                try { VulkanDrivers.remove(this, d); } catch (Exception ignored) {}
                dialog[0].dismiss();
                driverDialog();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins((int) (10 * dp), 0, 0, 0);
            r.addView(remove, lp);
            body.addView(r, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
            if (on) chosen = use;
        }
        // the list scrolls; the note and the buttons always show
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout outer = column();
        outer.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        TextView note = Style.text(this, getString(R.string.driver_note), 12, Style.MUTED);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, (int) (12 * dp), 0, (int) (8 * dp));
        outer.addView(note);
        LinearLayout buttons = row();
        add(buttons, Style.button(this, getString(R.string.driver_add), v -> {
            dialog[0].dismiss();
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            startActivityForResult(i, PICK_DRIVER);
        }));
        add(buttons, Style.button(this, getString(R.string.dialog_close), v -> dialog[0].dismiss()));
        outer.addView(buttons);
        dialog[0] = Style.dialog(this, getString(R.string.driver_button), outer);
        dialog[0].show();
        chosen.requestFocus();
    }
}
