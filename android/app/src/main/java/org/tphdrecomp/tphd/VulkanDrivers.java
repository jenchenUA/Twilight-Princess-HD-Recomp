package org.tphdrecomp.tphd;

import android.content.Context;
import android.net.Uri;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

// Vulkan drivers the player adds (the setup screen): Adreno driver packages such as Mesa Turnip, the same ZIPs
// Cemu and other emulators load (meta.json names the library). The chosen one is passed to the game as
// TPHD_VK_DRIVER (runtime/src/gfx/vulkan/backend.cpp loads it with libadrenotools); none: the system driver.
final class VulkanDrivers {
    private VulkanDrivers() {}

    static final class Driver {
        final File dir;
        final String name, version, library;
        Driver(File dir, String name, String version, String library) {
            this.dir = dir; this.name = name; this.version = version; this.library = library;
        }
        String label() { return version.isEmpty() ? name : name + " " + version; }
    }

    static File root(Context c) { return new File(c.getNoBackupFilesDir(), "drivers"); }

    static List<Driver> installed(Context c) {
        List<Driver> out = new ArrayList<>();
        File[] dirs = root(c).listFiles(File::isDirectory);
        if (dirs == null) return out;
        Arrays.sort(dirs);
        for (File d : dirs) {
            Driver driver = read(d);
            if (driver != null) out.add(driver);
        }
        return out;
    }

    private static Driver read(File dir) {
        try {
            JSONObject meta = new JSONObject(OnDeviceGame.readText(new File(dir, "meta.json")));
            String lib = meta.getString("libraryName");
            if (!new File(dir, lib).isFile()) return null;
            return new Driver(dir, meta.optString("name", dir.getName()), meta.optString("driverVersion", ""), lib);
        } catch (Exception e) {
            return null;
        }
    }

    /** the chosen driver, or null for the system driver */
    static Driver selected(Context c) {
        try {
            String name = OnDeviceGame.readText(new File(root(c), "selected.txt")).trim();
            return name.isEmpty() ? null : read(new File(root(c), name));
        } catch (IOException e) {
            return null;
        }
    }

    static void select(Context c, Driver d) throws IOException {
        root(c).mkdirs();
        OnDeviceGame.writeText(new File(root(c), "selected.txt"), d == null ? "" : d.dir.getName());
    }

    static void remove(Context c, Driver d) throws IOException {
        Driver s = selected(c);
        if (s != null && s.dir.equals(d.dir)) select(c, null);
        OnDeviceGame.deleteTree(d.dir);
    }

    /** installs a driver ZIP; returns it */
    static Driver install(Context c, Uri zip) throws IOException {
        File staging = new File(root(c), ".staging");
        OnDeviceGame.deleteTree(staging);
        staging.mkdirs();
        byte[] buf = new byte[1 << 16];
        try (InputStream raw = c.getContentResolver().openInputStream(zip); ZipInputStream z = new ZipInputStream(raw)) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                File f = new File(staging, e.getName());
                if (!f.getCanonicalPath().startsWith(staging.getCanonicalPath() + File.separator))
                    throw new IOException("bad entry " + e.getName());
                if (e.isDirectory()) { f.mkdirs(); continue; }
                f.getParentFile().mkdirs();
                try (OutputStream out = new FileOutputStream(f)) {
                    int n;
                    while ((n = z.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
        Driver d = read(staging);
        if (d == null) {
            OnDeviceGame.deleteTree(staging);
            throw new IOException(c.getString(R.string.driver_not_a_driver));
        }
        // a loaded library must not be writable (Android 14's rule for loaded code)
        new File(staging, d.library).setReadOnly();
        String id = (d.name + "-" + d.version).replaceAll("[^A-Za-z0-9._-]", "_");
        File target = new File(root(c), id);
        OnDeviceGame.deleteTree(target);
        if (!staging.renameTo(target)) throw new IOException("cannot install the driver");
        return read(target);
    }
}
