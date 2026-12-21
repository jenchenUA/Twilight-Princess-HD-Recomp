package org.tphdrecomp.tphd;

import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import org.libsdl.app.SDLActivity;

import java.io.File;

// The game: SDL loads the game library (OnDeviceGame: built on the device, or libmain.so from a PC
// build) and runs its SDL_main (runtime/src/main.cpp).
public class TphdActivity extends SDLActivity {
    /** the game library of this process: with other packs chosen meanwhile, OnDeviceGame.library is another one */
    private static String loaded;
    /** the driver this process started with (null: the system's) */
    private static String driverUsed;

    /** packs or the driver differ from what the running game started with */
    static boolean settingsChanged(android.content.Context c) {
        File lib = OnDeviceGame.isReady(c) ? OnDeviceGame.library(c) : null;  // null: new packs, not built yet
        if (lib == null || !lib.getAbsolutePath().equals(loaded)) return true;
        VulkanDrivers.Driver d = VulkanDrivers.selected(c);
        if (!java.util.Objects.equals(driverUsed, d == null ? null : d.dir.getName())) return true;
        if (CemuPacks.removalsAsked(c)) return true;
        for (File pack : CemuPacks.filePacks(c)) if (CemuPacks.pending(c, pack)) return true;
        return false;
    }

    static boolean usesDriver(VulkanDrivers.Driver d) { return d.dir.getName().equals(driverUsed); }

    private GamePadDisplay gamePadDisplay;  // the GamePad picture on a second display (AYN Thor)
    @Override
    protected String[] getLibraries() {
        return new String[] { "SDL3", "main" };
    }

    @Override
    public void loadLibraries() {
        System.loadLibrary("SDL3");
        // its JNI functions (GamePadDisplay) too; without a game, onCreate goes to the setup screen
        if (OnDeviceGame.isReady(this)) {
            loaded = OnDeviceGame.library(this).getAbsolutePath();
            System.load(loaded);
        }
    }

    @Override
    protected String getMainSharedObject() {
        return loaded;
    }

    /**
     * One screen (AYN Odin 3, a phone): the game plays with the Pro Controller, which shows the map, the items and
     * the rest of the GamePad's screen on the TV picture, so nothing needs a second screen. The game's start-up
     * prompt then takes the controller as the Pro Controller (TPHD_PRO_CONTROLLER, hle/padscore.cpp). With a
     * second display (the Thor's lower screen) the GamePad picture goes there, as on the Wii U.
     * The view button (GamePad-only view) is hidden too. files/env.txt can still set TPHD_PRO_CONTROLLER on a device
     * with two screens, or TPHD_VIEW_BUTTON=1.
     */
    /**
     * The heat guard's kind of device (runtime/src/platform/heat_guard.h): actively cooled Android handhelds
     * (AYN Odin / Thor, AYANEO, KONKR, Retroid) pause 60 fps later than phones and also check real
     * temperatures. files/env.txt can still set TPHD_HEAT_DEVICE.
     */
    private void heatDevice() {
        String maker = norm(android.os.Build.MANUFACTURER), brand = norm(android.os.Build.BRAND),
               model = norm(android.os.Build.MODEL);
        boolean fan = maker.equals("ayn") || brand.equals("ayn") || model.startsWith("odin") || model.startsWith("ayn")
            || maker.equals("ayaneo") || brand.equals("ayaneo") || maker.equals("aya") || model.startsWith("ayaneo")
            || maker.equals("konkr") || brand.equals("konkr") || model.startsWith("konkr")
            || maker.contains("retroid") || brand.contains("retroid") || model.startsWith("retroid");
        try {
            android.system.Os.setenv("TPHD_HEAT_DEVICE", fan ? "fan" : "phone", false);
        } catch (android.system.ErrnoException e) {
            Log.w("tphd", "heat guard device: " + e);
        }
    }

    private static String norm(String s) { return s == null ? "" : s.trim().toLowerCase(java.util.Locale.ROOT); }

    private void singleScreen() {
        android.hardware.display.DisplayManager dm = getSystemService(android.hardware.display.DisplayManager.class);
        boolean second = false;
        for (android.view.Display d : dm.getDisplays(android.hardware.display.DisplayManager.DISPLAY_CATEGORY_PRESENTATION))
            if (d.getDisplayId() != android.view.Display.DEFAULT_DISPLAY && d.isValid()) second = true;
        try {
            if (!second) {
                android.system.Os.setenv("TPHD_PRO_CONTROLLER", "1", true);
                // nothing to switch to: the GamePad-only view would show the Pro Controller game's empty GamePad
                android.system.Os.setenv("TPHD_VIEW_BUTTON", "0", false);
            }
        } catch (android.system.ErrnoException e) {
            Log.w("tphd", "single screen: " + e);
        }
        Log.i("tphd", second ? "second display found: the GamePad picture goes there"
                             : "one screen: the game plays with the Pro Controller (everything on this screen)");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // the Vulkan driver chosen on the setup screen (VulkanDrivers), read by the renderer at its start
        try {
            VulkanDrivers.Driver driver = VulkanDrivers.selected(this);
            driverUsed = driver == null ? null : driver.dir.getName();
            if (driver != null) {
                android.system.Os.setenv("TPHD_VK_DRIVER", new File(driver.dir, driver.library).getPath(), true);
                android.system.Os.setenv("TPHD_VK_DRIVER_HOOKS", getApplicationInfo().nativeLibraryDir, true);
            } else {
                android.system.Os.unsetenv("TPHD_VK_DRIVER");
            }
        } catch (android.system.ErrnoException e) {
            Log.w("tphd", "driver choice: " + e);
        }
        singleScreen();
        heatDevice();
        if (!OnDeviceGame.isReady(this)) {  // no game yet (a shortcut, a controller plugged in): the setup screen
            super.onCreate(savedInstanceState);
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        // The game files go to Android/data/org.tphdrecomp.tphd/files/game (code, content, meta):
        // create the folders so they show up for copying over USB.
        File files = getExternalFilesDir(null);
        if (files != null) {
            new File(files, "game").mkdirs();
            new File(files, "save").mkdirs();
            Log.i("tphd", "game folder: " + new File(files, "game"));
        }
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // the game's picture fills the whole screen: under the camera cutout too, with no system bars
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        getWindow().setAttributes(lp);
        getWindow().setDecorFitsSystemWindows(false);
        hideSystemBars(getWindow());
        gamePadDisplay = new GamePadDisplay(this);
        settingsHint();
    }

    /** once, at the first start: where the settings are, as the icon opens the game without the setup screen */
    private void settingsHint() {
        android.content.SharedPreferences p = getSharedPreferences("hints", MODE_PRIVATE);
        if (p.getBoolean("drawer", false)) return;
        p.edit().putBoolean("drawer", true).apply();
        android.widget.Toast.makeText(this, R.string.drawer_hint, android.widget.Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars(getWindow());
        if (gamePadDisplay != null) gamePadDisplay.start();
        if (drawer != null) drawer.resumed();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars(getWindow());  // the bars come back after a dialog or a swipe
    }

    @Override
    protected void onPause() {
        if (gamePadDisplay != null) gamePadDisplay.stop();
        super.onPause();
    }

    // ---- Back: a drawer with "continue", "settings" and "quit" (GameDrawer)

    private GameDrawer drawer;
    private android.os.LocaleList drawerLocales;

    private GameDrawer drawer() {
        if (drawer == null) {
            drawer = new GameDrawer(this);
            drawerLocales = getResources().getConfiguration().getLocales();
        }
        return drawer;
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        if (drawer == null || c.getLocales().equals(drawerLocales)) return;
        GameDrawer old = drawer;  // its texts are in the old language
        drawer = null;
        drawer().replace(old);
    }

    @Override
    public void onBackPressed() {
        drawer().back();
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (event.getKeyCode() == android.view.KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == android.view.KeyEvent.ACTION_UP) drawer().back();
            return true;
        }
        if (drawer != null && drawer.isOpen()) return drawer.key(event);  // the game gets nothing meanwhile
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(android.view.MotionEvent event) {
        // drawer open: the sticks and the D-pad hat move its cursor, the game gets nothing
        if (drawer != null && drawer.isOpen()) return drawer.motion(event);
        return super.dispatchGenericMotionEvent(event);
    }

    // full screen without the status and navigation bars (swipe to show them for a moment)
    static void hideSystemBars(Window w) {
        if (w == null) return;
        WindowInsetsController c = w.getInsetsController();
        if (c == null) return;
        c.hide(WindowInsets.Type.systemBars());
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    // Frame interpolation at 120/240 fps (runtime/src/platform/display_rate.cpp, called from native
    // code on any thread). Phones with 90/120 Hz screens often run apps at 60 Hz unless the app asks
    // for more, so the game asks for a display mode of the same resolution with at least the
    // frame rate it draws, and reads back the rate the display actually runs at.

    // the display's current refresh rate (Hz; 0: no display)
    public static float displayRefreshRate() {
        Display d = mSingleton != null ? mSingleton.getDisplay() : null;
        return d != null ? d.getRefreshRate() : 0;
    }

    // the highest refresh rate the display offers at its current resolution
    public static float maxRefreshRate() {
        Display d = mSingleton != null ? mSingleton.getDisplay() : null;
        if (d == null) return 0;
        Display.Mode cur = d.getMode();
        float best = d.getRefreshRate();
        for (Display.Mode m : d.getSupportedModes())
            if (m.getPhysicalWidth() == cur.getPhysicalWidth() && m.getPhysicalHeight() == cur.getPhysicalHeight())
                best = Math.max(best, m.getRefreshRate());
        return best;
    }

    // ask for the display mode (same resolution) with the lowest refresh rate of at least hz, or the
    // highest one if none reaches it; hz <= 0 leaves the choice to the system again
    public static void requestRefreshRate(final float hz) {
        final SDLActivity a = mSingleton;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Window w = a.getWindow();
                Display d = a.getDisplay();
                if (w == null || d == null) return;
                int id = 0;
                if (hz > 0) {
                    Display.Mode cur = d.getMode(), pick = null, highest = null;
                    for (Display.Mode m : d.getSupportedModes()) {
                        if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                        if (highest == null || m.getRefreshRate() > highest.getRefreshRate()) highest = m;
                        if (m.getRefreshRate() >= hz - 1 && (pick == null || m.getRefreshRate() < pick.getRefreshRate())) pick = m;
                    }
                    if (pick == null) pick = highest;
                    if (pick != null) id = pick.getModeId();
                }
                WindowManager.LayoutParams lp = w.getAttributes();
                if (lp.preferredDisplayModeId == id) return;
                lp.preferredDisplayModeId = id;
                w.setAttributes(lp);
                Log.i("tphd", "display mode " + id + " requested for " + hz + " fps");
            }
        });
    }
}
