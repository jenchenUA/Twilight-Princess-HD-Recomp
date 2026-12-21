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
// no_backup/ondevice/libs/<name>.so, which TphdActivity loads. A build from the PC (the game in
// the APK as libmain.so, android/build_native.sh) is used instead when the APK has one.
//
// Builds are kept so that changing Cemu code packs costs little:
//   objects/<hash>.o   one compiled source, named by its contents, the flags and the headers: a pack changes
//                      only a few of the ~110 sources, the rest are found here
//   configs/<key>.txt  for one executable, recompiler and set of packs and presets: the compiler setup's
//                      hash, then the objects of that game code, one per line
//   libs/<hash>.so     those objects linked with one runtime. Going back to packs that were built before
//                      finds its library here, so a restart is enough
final class OnDeviceGame {
    private OnDeviceGame() {}

    static File storage(Context c) { return new File(c.getNoBackupFilesDir(), "ondevice"); }
    static File gameDir(Context c) { return new File(c.getExternalFilesDir(null), "game"); }
    static File rpx(Context c) { return new File(gameDir(c), "code/Zelda.rpx"); }
    static File objects(Context c) { return new File(storage(c), "objects"); }
    static File configs(Context c) { return new File(storage(c), "configs"); }
    static File libraries(Context c) { return new File(storage(c), "libs"); }

    /** the game code of the executable, recompiler and code packs that are here now (it may not be built yet) */
    static File config(Context c) throws IOException {
        return new File(configs(c), sha256(rpxStamp(c) + "|" + assetStamp(c, "python-src.zip") + "|" + CemuPacks.stamp(c)) + ".txt");
    }

    /** the library a config's objects make with this APK's runtime (it may not be linked yet) */
    static File libraryOf(Context c, String config) throws IOException {
        return new File(libraries(c), sha256(assetStamp(c, "runtime-sdk.zip") + "\n" + config) + ".so");
    }

    /** the library built here for the present game files and packs, or null */
    static File builtLibrary(Context c) {
        try {
            File config = config(c);
            if (!config.isFile()) return null;
            File lib = libraryOf(c, readText(config));
            return lib.isFile() ? lib : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** the game was built here before, perhaps by another version of the app or with other packs */
    static boolean hasOtherBuild(Context c) {
        String[] libs = libraries(c).list();
        return libs != null && libs.length > 0 || new File(storage(c), "libtphdgame.so").isFile();
    }

    static File apkLibrary(Context c) { return new File(c.getApplicationInfo().nativeLibraryDir, "libmain.so"); }

    /** the game library to load: the APK's own (a build from the PC), else the one built here (null: none) */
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
        return hasGameFiles(c) && builtLibrary(c) != null;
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
        return hex(digest().digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    /** of a text followed by the files' contents */
    static String sha256(String text, File... files) throws IOException {
        MessageDigest d = digest();
        d.update(text.getBytes(StandardCharsets.UTF_8));
        byte[] buf = new byte[1 << 16];
        for (File f : files) {
            d.update(("\n" + f.getName() + ":" + f.length() + "\n").getBytes(StandardCharsets.UTF_8));
            try (InputStream in = new FileInputStream(f)) {
                int n;
                while ((n = in.read(buf)) > 0) d.update(buf, 0, n);
            }
        }
        return hex(d.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder s = new StringBuilder();
        for (byte b : bytes) s.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        return s.toString();
    }

    static void deleteTree(File f) {
        File[] children = f.isDirectory() ? f.listFiles() : null;
        if (children != null) for (File child : children) deleteTree(child);
        f.delete();
    }
}
