package org.tphdrecomp.tphd;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

// Where the game built on the device lives, and whether it is ready to play.
//
// The APK carries no game code: SetupService extracts the player's own dump into
// Android/data/org.tphdrecomp.tphd/files/game, translates its code/Zelda.rpx to C (tools/recomp,
// Python), compiles that with the APK's clang and links it with the runtime package into
// no_backup/ondevice/libtphdgame.so, which TphdActivity loads. A build from the PC (the game in
// the APK as libmain.so, android/build_native.sh) is used instead when the APK has one.
final class OnDeviceGame {
    private OnDeviceGame() {}

    static File storage(Context c) { return new File(c.getNoBackupFilesDir(), "ondevice"); }
    static File gameDir(Context c) { return new File(c.getExternalFilesDir(null), "game"); }
    static File rpx(Context c) { return new File(gameDir(c), "code/Zelda.rpx"); }
    static File builtLibrary(Context c) { return new File(storage(c), "libtphdgame.so"); }
    static File readyRecord(Context c) { return new File(storage(c), "ready.json"); }

    static File apkLibrary(Context c) { return new File(c.getApplicationInfo().nativeLibraryDir, "libmain.so"); }

    /** the game library to load: the APK's own (a build from the PC), else the one built here */
    static File library(Context c) {
        File apk = apkLibrary(c);
        return apk.isFile() ? apk : builtLibrary(c);
    }

    static boolean hasGameFiles(Context c) {
        return rpx(c).isFile() && new File(gameDir(c), "content").isDirectory();
    }

    /** a game library that matches this APK's runtime and the game files present */
    static boolean isReady(Context c) {
        if (apkLibrary(c).isFile()) return true;
        try {
            if (!builtLibrary(c).isFile() || !hasGameFiles(c)) return false;
            JSONObject r = new JSONObject(readText(readyRecord(c)));
            return r.getString("sdk").equals(assetStamp(c, "runtime-sdk.zip")) && r.getString("rpx").equals(rpxStamp(c))
                && r.optString("packs").equals(CemuPacks.stamp(c));
        } catch (Exception e) {
            return false;
        }
    }

    /** the game's executable as size and time: cheap, and changes when other game files are extracted */
    static String rpxStamp(Context c) {
        File f = rpx(c);
        return f.length() + ":" + f.lastModified();
    }

    /** the SHA-256 the packager recorded for an asset archive (tools/android/package_ondevice.py) */
    static String assetStamp(Context c, String name) throws IOException {
        try (InputStream in = c.getAssets().open("ondevice.json")) {
            return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getString(name);
        } catch (org.json.JSONException e) {
            throw new IOException("ondevice.json has no " + name);
        }
    }

    static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static void writeText(File f, String text) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) throw new IOException("cannot write " + f);
    }

    static String sha256(String text) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            StringBuilder s = new StringBuilder();
            for (byte b : d.digest(text.getBytes(StandardCharsets.UTF_8))) s.append(String.format("%02x", b & 255));
            return s.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static void deleteTree(File f) {
        File[] children = f.isDirectory() ? f.listFiles() : null;
        if (children != null) for (File child : children) deleteTree(child);
        f.delete();
    }
}
