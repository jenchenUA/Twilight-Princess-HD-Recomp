package org.tphdrecomp.tphd;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

// The game's save folder (Android/data/<package>/files/save: user/ZTP00.dat to ZTP02.dat, one per Quest Log,
// and COMMON.dat) as a zip, the same layout as the save/ folder of the PC version.
final class SaveFiles {
    private SaveFiles() {}

    static File saveDir(Context c) {
        File files = c.getExternalFilesDir(null);
        return new File(files, "save");
    }

    static String stamp() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
    }

    static final String[] QUEST_LOGS = {"ZTP00.dat", "ZTP01.dat", "ZTP02.dat"};

    static boolean hasSave(Context c) {
        for (String q : QUEST_LOGS) if (new File(saveDir(c), "user/" + q).isFile()) return true;
        return false;
    }

    // the folder part of a zip entry that is a Quest Log file ("x/user/ZTP00.dat" -> "x/user/"), or null
    private static String questLogFolder(String n) {
        for (String q : QUEST_LOGS) {
            if (n.equals("user/" + q) || n.endsWith("/user/" + q)) return n.substring(0, n.length() - q.length());
        }
        return null;
    }

    static void zip(File dir, OutputStream out) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            add(zip, dir, "");
        }
    }

    private static void add(ZipOutputStream zip, File f, String path) throws IOException {
        File[] children = f.listFiles();
        if (children == null) return;
        for (File child : children) {
            String name = path.isEmpty() ? child.getName() : path + "/" + child.getName();
            if (child.isDirectory()) {
                add(zip, child, name);
            } else {
                zip.putNextEntry(new ZipEntry(name));
                try (InputStream in = new FileInputStream(child)) {
                    copy(in, zip);
                }
                zip.closeEntry();
            }
        }
    }

    // where the Twilight Princess HD save (user/ZTP0n.dat) is in the zip: "" at the top, "folder/" inside one
    // top folder (a zipped save/ folder), null when there is none
    static String saveRoot(InputStream in) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(in)) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                String user = questLogFolder(e.getName().replace('\\', '/'));
                if (user == null) continue;
                String root = user.substring(0, user.length() - "user/".length());
                if (root.isEmpty() || root.indexOf('/') == root.length() - 1) return root;
            }
        }
        return null;
    }

    // extracts the entries below root into dir; refuses names that leave dir
    static int unzip(InputStream in, String root, File dir) throws IOException {
        int count = 0;
        String base = dir.getCanonicalPath() + File.separator;
        try (ZipInputStream zip = new ZipInputStream(in)) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                String n = e.getName().replace('\\', '/');
                if (!n.startsWith(root) || e.isDirectory()) continue;
                File out = new File(dir, n.substring(root.length()));
                if (!out.getCanonicalPath().startsWith(base)) throw new IOException("bad entry " + n);
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
                try (OutputStream o = new FileOutputStream(out)) {
                    copy(zip, o);
                }
                count++;
            }
        }
        return count;
    }

    static void deleteTree(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteTree(c);
        f.delete();
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
    }

    // The game keeps its save in memory and writes it back when it saves: stop the game's process
    // before its files are replaced (the tools run in their own process).
    static void stopGame(Context c) {
        ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null || am.getRunningAppProcesses() == null) return;
        for (ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses())
            if (p.processName.equals(c.getPackageName()) && p.pid != Process.myPid()) Process.killProcess(p.pid);
    }
}
