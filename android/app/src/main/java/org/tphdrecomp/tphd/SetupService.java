package org.tphdrecomp.tphd;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

// Prepares the game on the device (OnDeviceGame): extracts the chosen dump, translates the game's
// code to C, compiles it and links it with the runtime. A foreground service, so it keeps going
// while the player leaves the app; SetupActivity shows its progress (Status).
public class SetupService extends Service {
    static final String EXTRA_KEYS = "keys";
    private static final String TAG = "tphd-setup";
    private static final String TITLE = "000500001019e500";  // Twilight Princess HD (USA)
    private static final int NOTIFICATION = 1;

    /** what the setup is doing; read by SetupActivity */
    static final class Status {
        boolean running;
        String step = "";      // the step's name, shown as it is
        String detail = "";    // the last line of the step's output
        int done, total;       // progress of the step (total 0: no bar)
        String error;          // why the last run stopped
    }
    private static final Status status = new Status();

    static Status status() {
        synchronized (status) {
            Status s = new Status();
            s.running = status.running; s.step = status.step; s.detail = status.detail;
            s.done = status.done; s.total = status.total; s.error = status.error;
            return s;
        }
    }

    private void set(String step, String detail, int done, int total) {
        synchronized (status) {
            status.step = step; status.detail = detail; status.done = done; status.total = total;
        }
        if (step != null && !step.isEmpty()) updateNotification(step, done, total);
    }

    private void detail(String line) {
        synchronized (status) { status.detail = line; }
    }

    private void progress(int done, int total) {
        String step;
        synchronized (status) { status.done = done; status.total = total; step = status.step; }
        updateNotification(step, done, total);
    }

    private final java.util.Set<Process> processes = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile boolean cancelled;
    private PowerManager.WakeLock wakeLock;

    @Override public IBinder onBind(Intent intent) { return null; }

    static void start(Context c, Uri dump, Uri keys) {
        Intent i = new Intent(c, SetupService.class);
        if (dump != null) i.setData(dump);
        if (keys != null) i.putExtra(EXTRA_KEYS, keys);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        c.startForegroundService(i);
    }

    /** copies a chosen Cemu pack folder (CemuPacks); code packs then need the game prepared again */
    static void addPack(Context c, Uri tree) {
        Intent i = new Intent(c, SetupService.class).setAction("addpack").setData(tree);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        c.startForegroundService(i);
    }

    static void cancel(Context c) {
        c.startService(new Intent(c, SetupService.class).setAction("cancel"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "cancel".equals(intent.getAction())) {
            cancelled = true;
            for (Process p : processes) p.destroy();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION, notification(getString(R.string.setup_preparing), 0, 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        synchronized (status) {
            if (status.running) return START_NOT_STICKY;
            status.running = true;
            status.error = null;
        }
        cancelled = false;
        boolean addPack = intent != null && "addpack".equals(intent.getAction());
        Uri dump = intent != null ? intent.getData() : null;
        Uri keys = intent != null ? intent.getParcelableExtra(EXTRA_KEYS, Uri.class) : null;
        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tphd:setup");
        wakeLock.acquire(4 * 60 * 60 * 1000L);
        new Thread(() -> {
            String error = null;
            try {
                if (addPack) addPack(dump);
                else run(dump, keys);
            } catch (Throwable t) {
                Log.e(TAG, "setup failed", t);
                error = cancelled ? getString(R.string.setup_cancelled) : String.valueOf(t.getMessage());
            }
            synchronized (status) {
                status.running = false;
                status.error = error;
                status.total = 0;
            }
            if (wakeLock.isHeld()) wakeLock.release();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }, "tphd-setup").start();
        return START_NOT_STICKY;
    }

    // ---- the steps

    private void run(Uri dump, Uri keys) throws Exception {
        File storage = OnDeviceGame.storage(this);
        if (!storage.isDirectory() && !storage.mkdirs()) throw new IOException("cannot create " + storage);
        if (dump != null) extract(dump, keys);
        if (!OnDeviceGame.hasGameFiles(this)) throw new IOException(getString(R.string.setup_no_game));
        if (OnDeviceGame.isReady(this)) return;
        set(getString(R.string.setup_preparing), "", 0, 0);
        File python = asset("python-home.zip");
        File sources = asset("python-src.zip");
        File toolchain = asset("toolchain-data.zip");
        File sdk = asset("runtime-sdk.zip");
        JSONObject manifest = new JSONObject(OnDeviceGame.readText(new File(sdk, "manifest.json")));

        // 1. translate the game's code (tools/recomp/recomp.py) to C in gen/, with the chosen Cemu code packs
        String rpxStamp = OnDeviceGame.rpxStamp(this);
        String packsStamp = CemuPacks.stamp(this);
        String genStamp = OnDeviceGame.sha256(rpxStamp + "|" + OnDeviceGame.assetStamp(this, "python-src.zip") + "|" + packsStamp);
        File gen = new File(storage, "gen");
        File obj = new File(storage, "obj");
        String objStamp = OnDeviceGame.sha256(genStamp + "|" + manifest.getJSONArray("cflags"));
        if (!stampIs(obj, objStamp) && !stampIs(gen, genStamp)) {
            set(getString(R.string.setup_translating), "", 0, 0);
            OnDeviceGame.deleteTree(gen);
            OnDeviceGame.deleteTree(obj);
            String[] env = {"WWHD_PYTHON_HOME=" + python.getPath()};
            List<String> cmd = new ArrayList<>(Arrays.asList(lib("libtphd-python-driver.so"), "-u",
                new File(sources, "tools/recomp/recomp.py").getPath(), OnDeviceGame.rpx(this).getPath(), gen.getPath()));
            List<File> packs = CemuPacks.codePacks(this);
            if (!packs.isEmpty()) {
                set(getString(R.string.setup_patching), "", 0, 0);
                File json = new File(storage, "cemu_patches.json");
                List<String> resolve = new ArrayList<>(Arrays.asList(lib("libtphd-python-driver.so"), "-u",
                    new File(sources, "tools/cemu_patches/cemu_patches.py").getPath(), "resolve",
                    OnDeviceGame.rpx(this).getPath(), "-o", json.getPath()));
                for (File pack : packs) resolve.add(CemuPacks.argument(pack));
                exec(resolve, storage, env, line -> detail(line));
                cmd.addAll(Arrays.asList("--cemu-patches", json.getPath()));
                set(getString(R.string.setup_translating), "", 0, 0);
            }
            exec(cmd, storage, env, line -> detail(line));
            stamp(gen, genStamp);
        }

        // 2. compile it, the biggest files first; objects that are already there stay
        if (!stampIs(obj, objStamp)) {
            obj.mkdirs();
            File[] all = gen.listFiles((d, n) -> n.endsWith(".c"));
            if (all == null || all.length == 0) throw new IOException("the translation made no code");
            Arrays.sort(all, (a, b) -> Long.compare(b.length(), a.length()));
            List<String> cc = compiler(toolchain, "gcc");
            JSONArray cflags = manifest.getJSONArray("cflags");
            for (int i = 0; i < cflags.length(); i++)
                cc.add(cflags.getString(i).replace("{sdk}", sdk.getPath()).replace("{gen}", gen.getPath()));
            int jobs = jobs();
            String step = getString(R.string.setup_compiling);
            AtomicInteger finished = new AtomicInteger();
            set(step, getString(R.string.setup_compiling_jobs, jobs), 0, all.length);
            ExecutorService pool = Executors.newFixedThreadPool(jobs);
            try {
                List<Future<?>> work = new ArrayList<>();
                for (File source : all) {
                    File o = new File(obj, source.getName() + ".o");
                    if (o.isFile()) { progress(finished.incrementAndGet(), all.length); continue; }
                    work.add(pool.submit(() -> {
                        File tmp = new File(o.getPath() + ".tmp");
                        List<String> cmd = new ArrayList<>(cc);
                        cmd.addAll(Arrays.asList("-c", source.getPath(), "-o", tmp.getPath()));
                        exec(cmd, gen, null, null);
                        if (!tmp.renameTo(o)) throw new IOException("cannot write " + o);
                        progress(finished.incrementAndGet(), all.length);
                        return null;
                    }));
                }
                for (Future<?> f : work) f.get();
            } catch (java.util.concurrent.ExecutionException e) {
                for (Process p : processes) p.destroy();  // one failed: the others' work is lost anyway
                throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
            } finally {
                pool.shutdownNow();
            }
            stamp(obj, objStamp);
            OnDeviceGame.deleteTree(gen);  // 230 MB of C; the objects are enough from here
        }

        // 3. link the objects with the runtime into the game library
        set(getString(R.string.setup_linking), "", 0, 0);
        File out = OnDeviceGame.builtLibrary(this);
        File tmp = new File(storage, "libtphdgame.so.tmp");
        tmp.delete();
        List<String> cmd = compiler(toolchain, "g++");
        cmd.add("-fuse-ld=lld");
        cmd.add("--ld-path=" + lib("libtphd-ld.lld-driver.so"));
        JSONArray link = manifest.getJSONArray("link");
        File[] objects = obj.listFiles((d, n) -> n.endsWith(".o"));
        Arrays.sort(objects);
        for (int i = 0; i < link.length(); i++) {
            String a = link.getString(i);
            if (a.equals("{gamecode}")) for (File o : objects) cmd.add(o.getPath());
            else cmd.add(a.replace("{sdk}", sdk.getPath()).replace("{out}", tmp.getPath()));
        }
        exec(cmd, storage, null, null);
        // a library the app loads must not be writable (Android 14's rule for loaded code)
        if (!tmp.setReadOnly()) throw new IOException("cannot finish " + tmp);
        out.delete();
        if (!tmp.renameTo(out)) throw new IOException("cannot write " + out);
        OnDeviceGame.writeText(OnDeviceGame.readyRecord(this), new JSONObject()
            .put("sdk", OnDeviceGame.assetStamp(this, "runtime-sdk.zip")).put("rpx", rpxStamp)
            .put("packs", packsStamp).toString());
        set(getString(R.string.setup_done), "", 0, 0);
    }

    private void addPack(Uri tree) throws Exception {
        set(getString(R.string.packs_copying), "", 0, 0);
        int[] added = CemuPacks.importTree(this, tree);
        set(getString(R.string.packs_added, added[0], added[1]), "", 0, 0);
    }

    /** the clang command for the APK's compiler and its sysroot */
    private List<String> compiler(File toolchain, String mode) {
        return new ArrayList<>(Arrays.asList(lib("libtphd-clang-driver.so"), "--driver-mode=" + mode,
            "--target=aarch64-linux-android33", "--sysroot=" + new File(toolchain, "sysroot").getPath(),
            "-resource-dir=" + new File(toolchain, "lib/clang/20").getPath()));
    }

    /** one compiler per core, as far as memory allows (a big source takes up to about 1.5 GB) */
    private int jobs() {
        android.app.ActivityManager.MemoryInfo m = new android.app.ActivityManager.MemoryInfo();
        getSystemService(android.app.ActivityManager.class).getMemoryInfo(m);
        long byMemory = Math.max(1, (m.availMem - 1_000_000_000L) / 1_500_000_000L);
        return (int) Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), byMemory));
    }

    // ---- extraction

    private static final Pattern PROGRESS = Pattern.compile("progress (\\d+) (\\d+)");

    private void extract(Uri dump, Uri keys) throws Exception {
        String name = displayName(dump).toLowerCase();
        boolean disc = name.endsWith(".wud") || name.endsWith(".wux");
        if (!disc && !name.endsWith(".wua")) throw new IOException(getString(R.string.setup_unknown_dump));
        if (disc && keys == null) throw new IOException(getString(R.string.setup_need_keys));
        File storage = OnDeviceGame.storage(this);
        // Android lets other programs open the chosen file only through this app, so the
        // extractor reads a private copy, removed afterwards
        File copy = new File(storage, disc ? (name.endsWith(".wux") ? "dump.wux" : "dump.wud") : "dump.wua");
        set(getString(R.string.setup_copying), displayName(dump), 0, 0);
        long size = -1;
        try (Cursor cur = getContentResolver().query(dump, new String[] {OpenableColumns.SIZE}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) size = cur.getLong(0);
        }
        try (InputStream in = getContentResolver().openInputStream(dump);
             OutputStream out = new FileOutputStream(copy)) {
            byte[] buf = new byte[4 << 20];
            long copied = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled) throw new IOException("cancelled");
                out.write(buf, 0, n);
                copied += n;
                if (size > 0) progress((int) (copied >> 20), (int) (size >> 20));
            }
        }
        try {
            List<String> args = new ArrayList<>();
            if (disc) args.addAll(discKeys(copy, keys));
            else args.addAll(Arrays.asList("--title", TITLE));
            File game = OnDeviceGame.gameDir(this);
            File fresh = new File(game.getParentFile(), "game.new");
            OnDeviceGame.deleteTree(fresh);
            List<String> cmd = new ArrayList<>();
            cmd.add(lib("libtphd-extract-driver.so"));
            cmd.addAll(args);
            cmd.addAll(Arrays.asList("--progress", "extract", copy.getPath(), fresh.getPath()));
            String verify = getString(R.string.setup_verifying), unpack = getString(R.string.setup_extracting);
            set(verify, "", 0, 0);
            exec(cmd, storage, null, line -> {
                Matcher m = PROGRESS.matcher(line);
                if (line.startsWith("phase verify")) set(verify, "", 0, 0);
                else if (line.startsWith("phase extract")) set(unpack, "", 0, 0);
                else if (m.matches()) {
                    long done = Long.parseLong(m.group(1)), total = Long.parseLong(m.group(2));
                    int shift = total > Integer.MAX_VALUE ? 20 : 0;
                    progress((int) (done >> shift), (int) (total >> shift));
                } else detail(line);
            });
            if (!new File(fresh, "code/Zelda.rpx").isFile()) throw new IOException(getString(R.string.setup_not_tphd));
            // the new game replaces the old one; saves are in files/save and stay
            File old = new File(game.getParentFile(), "game.old");
            OnDeviceGame.deleteTree(old);
            if (game.exists() && !game.renameTo(old)) throw new IOException("cannot replace " + game);
            if (!fresh.renameTo(game)) throw new IOException("cannot write " + game);
            OnDeviceGame.deleteTree(old);
            OnDeviceGame.readyRecord(this).delete();
        } finally {
            copy.delete();
        }
    }

    /** --disc-key / --common-key: the pair among the keys file's 32-hex-digit keys that opens the image */
    private List<String> discKeys(File image, Uri keys) throws Exception {
        String text;
        try (InputStream in = getContentResolver().openInputStream(keys)) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<String> found = new ArrayList<>();
        Matcher m = Pattern.compile("(?<![0-9A-Fa-f])[0-9A-Fa-f]{32}(?![0-9A-Fa-f])").matcher(text);
        while (m.find()) if (!found.contains(m.group())) found.add(m.group());
        if (found.isEmpty()) throw new IOException(getString(R.string.setup_bad_keys));
        File storage = OnDeviceGame.storage(this);
        File disc = new File(storage, "disc.key"), common = new File(storage, "common.key");
        set(getString(R.string.setup_checking_keys), "", 0, 0);
        for (String c : found) {
            OnDeviceGame.writeText(common, c);
            for (String d : found) {
                if (d.equals(c)) continue;
                OnDeviceGame.writeText(disc, d);
                List<String> args = Arrays.asList("--disc-key", disc.getPath(), "--common-key", common.getPath());
                List<String> cmd = new ArrayList<>();
                cmd.add(lib("libtphd-extract-driver.so"));
                cmd.addAll(args);
                cmd.addAll(Arrays.asList("info", image.getPath()));
                Process p = withLibs(new ProcessBuilder(cmd)).redirectErrorStream(true).start();
                p.getInputStream().readAllBytes();
                int code = p.waitFor();
                if (code == 0) return args;
                if (code == 6) break;  // the common key is wrong: the next candidate
            }
        }
        throw new IOException(getString(R.string.setup_bad_keys));
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : "";
    }

    // ---- helpers

    private String lib(String name) {
        return new File(getApplicationInfo().nativeLibraryDir, name).getPath();
    }

    /** programs run from the APK's library folder find its shared libraries (libc++_shared.so) only through
     *  LD_LIBRARY_PATH: the dynamic linker does not search a program's own folder */
    private ProcessBuilder withLibs(ProcessBuilder pb) {
        String dir = getApplicationInfo().nativeLibraryDir, old = pb.environment().get("LD_LIBRARY_PATH");
        pb.environment().put("LD_LIBRARY_PATH", old == null || old.isEmpty() ? dir : dir + ":" + old);
        return pb;
    }

    interface Lines { void line(String line) throws Exception; }

    /** runs a program; a failure throws with the end of its output */
    private void exec(List<String> cmd, File dir, String[] env, Lines lines) throws Exception {
        if (cancelled) throw new IOException("cancelled");
        // through libtphd-notag-driver.so: tagged heap pointers off (lld aborts with them, tools/android/notag.c)
        List<String> full = new ArrayList<>(cmd);
        full.add(0, lib("libtphd-notag-driver.so"));
        ProcessBuilder pb = withLibs(new ProcessBuilder(full)).directory(dir).redirectErrorStream(true);
        if (env != null) for (String e : env) {
            int eq = e.indexOf('=');
            pb.environment().put(e.substring(0, eq), e.substring(eq + 1));
        }
        Process p = pb.start();
        processes.add(p);
        StringBuilder tail = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (tail.length() > 8000) tail.delete(0, tail.length() - 4000);
                tail.append(line).append('\n');
                if (lines != null && !line.isEmpty()) lines.line(line);
            }
        }
        int code = p.waitFor();
        processes.remove(p);
        if (cancelled) throw new IOException("cancelled");
        if (code != 0) {
            Log.e(TAG, "failed (" + code + "): " + String.join(" ", cmd) + "\n" + tail);
            String[] last = tail.toString().trim().split("\n");
            throw new IOException(new File(cmd.get(0)).getName() + " (" + code + "): " + last[last.length - 1]);
        }
    }

    /** an APK asset archive extracted under no_backup/tools, again when the APK brings a different one */
    private File asset(String archive) throws Exception {
        String stamp = OnDeviceGame.assetStamp(this, archive);
        File dir = new File(new File(getNoBackupFilesDir(), "tools"), archive.replace(".zip", ""));
        if (stampIs(dir, stamp)) return dir;
        OnDeviceGame.deleteTree(dir);
        set(getString(R.string.setup_unpacking_tools), archive, 0, 0);
        byte[] buf = new byte[1 << 16];
        try (ZipInputStream z = new ZipInputStream(getAssets().open(archive))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                File f = new File(dir, e.getName());
                if (!f.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator))
                    throw new IOException("bad entry " + e.getName());
                if (e.isDirectory()) { f.mkdirs(); continue; }
                f.getParentFile().mkdirs();
                try (OutputStream out = new FileOutputStream(f)) {
                    int n;
                    while ((n = z.read(buf)) > 0) out.write(buf, 0, n);
                }
                if (f.getName().endsWith(".so")) f.setReadOnly();  // Python's modules: loaded code
            }
        }
        stamp(dir, stamp);
        return dir;
    }

    private static boolean stampIs(File dir, String stamp) {
        try {
            return OnDeviceGame.readText(new File(dir, ".stamp")).equals(stamp);
        } catch (IOException e) {
            return false;
        }
    }

    private static void stamp(File dir, String stamp) throws IOException {
        dir.mkdirs();
        OnDeviceGame.writeText(new File(dir, ".stamp"), stamp);
    }

    // ---- notification

    private Notification notification(String text, int done, int total) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("setup", getString(R.string.setup_channel),
            NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, SetupActivity.class),
            PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "setup")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build();
    }

    private long lastNotification;

    private void updateNotification(String text, int done, int total) {
        long now = System.currentTimeMillis();
        if (now - lastNotification < 1000 && done != total) return;
        lastNotification = now;
        getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(text, done, total));
    }
}
