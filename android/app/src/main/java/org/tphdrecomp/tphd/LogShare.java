package org.tphdrecomp.tphd;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The problem report the player shares (setup screen > Share log, and the note after a crash): a zip of the game's
 * logs (logs/game.log and the previous session's, runtime/src/core.cpp log_file_open), the newest crash logs
 * (captures/crash-*.log, runtime/src/main.cpp), settings.ini and report.txt (app version, device, Android, the
 * Vulkan driver, and how the game's last processes ended, from Android's exit history). Never the game, the
 * saves or the dump. Nothing is sent by itself: the player picks where it goes in Android's share sheet.
 * Idea from the Wind Waker HD recomp's LogShare / CrashReports (MPL-2.0); the code is this port's own.
 */
final class LogShare {
    private LogShare() {}

    private static final String PREFS = "log_share", SEEN = "seen_exit";

    /** The game process's last abnormal end that the player has not been told about yet, or null. */
    static ApplicationExitInfo unseenCrash(Context c) {
        ApplicationExitInfo last = lastGameExit(c);
        if (last == null || !abnormal(last.getReason())) return null;
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return last.getTimestamp() > p.getLong(SEEN, 0) ? last : null;
    }

    static void markSeen(Context c, ApplicationExitInfo e) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(SEEN, e.getTimestamp()).apply();
    }

    static boolean abnormal(int reason) {
        return reason == ApplicationExitInfo.REASON_CRASH || reason == ApplicationExitInfo.REASON_CRASH_NATIVE
            || reason == ApplicationExitInfo.REASON_ANR || reason == ApplicationExitInfo.REASON_LOW_MEMORY
            || reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE;
    }

    /** The newest exit of the game's process (the app's main process; the setup runs in ":setup"). */
    private static ApplicationExitInfo lastGameExit(Context c) {
        for (ApplicationExitInfo e : exits(c))
            if (c.getPackageName().equals(e.getProcessName())) return e;
        return null;
    }

    private static List<ApplicationExitInfo> exits(Context c) {
        try {
            ActivityManager am = c.getSystemService(ActivityManager.class);
            return am.getHistoricalProcessExitReasons(c.getPackageName(), 0, 10);
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
    }

    static String reasonName(int r) {
        switch (r) {
            case ApplicationExitInfo.REASON_CRASH: return "crash (Java)";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "crash (native)";
            case ApplicationExitInfo.REASON_ANR: return "not responding (ANR)";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "killed for low memory";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "failed to start";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "exited by itself";
            case ApplicationExitInfo.REASON_SIGNALED: return "killed by a signal";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "stopped by the user";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "force-stopped by the user";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "excessive resource use";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "permission change";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "dependency died";
            case ApplicationExitInfo.REASON_OTHER: return "other (system)";
            default: return "unknown (" + r + ")";
        }
    }

    /** Builds the report zip and opens the share sheet. */
    static void share(Activity a) {
        File zip;
        try {
            zip = build(a);
        } catch (IOException e) {
            Log.w("tphd", "share log: " + e);
            android.widget.Toast.makeText(a, a.getString(R.string.share_log_failed, e.getMessage()), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("application/zip");
        android.net.Uri uri = ShareProvider.uri(zip);
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_SUBJECT, a.getString(R.string.share_log_subject));
        send.setClipData(ClipData.newRawUri(zip.getName(), uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        a.startActivity(Intent.createChooser(send, a.getString(R.string.share_log)));
    }

    static File build(Context c) throws IOException {
        File out = ShareProvider.dir(c);
        File[] old = out.listFiles();
        if (old != null) for (File f : old) f.delete();
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("cannot create " + out);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File zip = new File(out, "tphd-report-" + stamp + ".zip");
        File files = c.getExternalFilesDir(null);
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(zip))) {
            put(z, "report.txt", report(c).getBytes(StandardCharsets.UTF_8));
            if (files != null) {
                add(z, new File(files, "logs/game.log"), "game.log");
                add(z, new File(files, "logs/game-previous.log"), "game-previous.log");
                add(z, new File(files, "config/tphd/settings.ini"), "settings.ini");
                File[] crashes = new File(files, "captures").listFiles((d, n) -> n.startsWith("crash-") && n.endsWith(".log"));
                if (crashes != null) {
                    Arrays.sort(crashes, (x, y) -> y.getName().compareTo(x.getName()));  // newest first
                    for (int i = 0; i < Math.min(3, crashes.length); i++) add(z, crashes[i], "crashes/" + crashes[i].getName());
                }
            }
        }
        return zip;
    }

    private static String report(Context c) {
        StringBuilder s = new StringBuilder();
        String version = "?";
        try {
            version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        s.append("Twilight Princess HD Recomp ").append(version).append('\n');
        s.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" (").append(Build.SOC_MODEL).append(")\n");
        s.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        VulkanDrivers.Driver d = VulkanDrivers.selected(c);
        s.append("Vulkan driver: ").append(d != null ? d.name : "system").append("\n\n");
        s.append("How the app's processes ended (newest first):\n");
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        for (ApplicationExitInfo e : exits(c)) {
            s.append("  ").append(f.format(new Date(e.getTimestamp()))).append("  ").append(e.getProcessName())
                .append(": ").append(reasonName(e.getReason()));
            if (e.getStatus() != 0) s.append(", status ").append(e.getStatus());
            if (e.getDescription() != null) s.append(" - ").append(e.getDescription());
            s.append(", memory ").append(e.getPss() / 1024).append(" MB\n");
        }
        return s.toString();
    }

    private static void add(ZipOutputStream z, File f, String name) throws IOException {
        if (!f.isFile()) return;
        long size = f.length();
        try (InputStream in = new FileInputStream(f)) {
            // a very long log: its end, where the problem is
            if (size > 8L << 20) in.skip(size - (8L << 20));
            z.putNextEntry(new ZipEntry(name));
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
            z.closeEntry();
        }
    }

    private static void put(ZipOutputStream z, String name, byte[] data) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(data);
        z.closeEntry();
    }
}
