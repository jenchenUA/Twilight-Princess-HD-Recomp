package org.tphdrecomp.tphd;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Cemu graphic packs added on the setup screen.
//
// A pack with code patches (patches.txt or *.asm) is kept in no_backup/packs and built into the game's
// code when the game is prepared (tools/cemu_patches, docs/cemu-patches.md), with the presets chosen
// here. A pack that only replaces game files (a translation, textures in content/) goes to the mod
// manager's Import folder; the game installs and enables it at its next start (runtime/src/mods/packages.cpp).
final class CemuPacks {
    private CemuPacks() {}

    static File codeDir(Context c) { return new File(c.getNoBackupFilesDir(), "packs"); }
    static File importDir(Context c) {
        return new File(c.getExternalFilesDir(null), "config/tphd/ModManager/Import");
    }

    static File modsDir(Context c) {
        return new File(c.getExternalFilesDir(null), "config/tphd/ModManager/Mods");
    }

    /** the file packs (translations, textures): installed in the mod manager (with their rules.txt) or waiting
     * in Import for the game's next start, by name */
    static List<File> filePacks(Context c) {
        List<File> list = new ArrayList<>();
        for (File dir : new File[] {modsDir(c), importDir(c)}) {
            File[] all = dir.listFiles(f -> f.isDirectory() && new File(f, "rules.txt").isFile());
            if (all != null) list.addAll(Arrays.asList(all));
        }
        list.sort((a, b) -> title(a).compareToIgnoreCase(title(b)));
        return list;
    }

    static boolean pending(Context c, File pack) {
        return pack.getParentFile() != null && pack.getParentFile().equals(importDir(c));
    }

    /** removes a file pack; an installed one also leaves the mod manager's profiles (profiles.json) */
    static void removeFilePack(Context c, File pack) throws IOException {
        if (!pending(c, pack)) {
            File profiles = new File(modsDir(c).getParentFile(), "profiles.json");
            if (profiles.isFile()) {
                try {
                    org.json.JSONObject db = new org.json.JSONObject(OnDeviceGame.readText(profiles));
                    org.json.JSONObject all = db.optJSONObject("profiles");
                    if (all != null) {
                        java.util.Iterator<String> names = all.keys();
                        while (names.hasNext()) {
                            org.json.JSONObject p = all.optJSONObject(names.next());
                            if (p == null) continue;
                            for (String key : new String[] {"enabled", "config"})
                                if (p.optJSONObject(key) != null) p.optJSONObject(key).remove(pack.getName());
                        }
                    }
                    OnDeviceGame.writeText(profiles, db.toString());
                } catch (org.json.JSONException e) {
                    throw new IOException("profiles.json: " + e.getMessage());
                }
            }
        }
        OnDeviceGame.deleteTree(pack);
    }

    // The running game reads its file packs, so the drawer only asks for their removal; SetupActivity does it
    // before the game starts again.
    private static File removals(Context c) { return new File(c.getNoBackupFilesDir(), "remove-packs.json"); }

    private static java.util.Set<String> removalNames(Context c) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        try {
            org.json.JSONArray a = new org.json.JSONArray(OnDeviceGame.readText(removals(c)));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception ignored) {
        }
        return out;
    }

    static boolean removalAsked(Context c, File pack) { return removalNames(c).contains(pack.getName()); }

    static boolean removalsAsked(Context c) { return !removalNames(c).isEmpty(); }

    static void askRemoval(Context c, File pack, boolean remove) throws IOException {
        java.util.Set<String> names = removalNames(c);
        if (remove) names.add(pack.getName()); else names.remove(pack.getName());
        OnDeviceGame.writeText(removals(c), new org.json.JSONArray(names).toString());
    }

    /** does the removals asked for; only while the game is not running */
    static void removeAsked(Context c) throws IOException {
        java.util.Set<String> names = removalNames(c);
        if (names.isEmpty()) return;
        for (File pack : filePacks(c)) if (names.contains(pack.getName())) removeFilePack(c, pack);
        removals(c).delete();
    }

    /** the installed code packs, by name */
    static List<File> codePacks(Context c) {
        File[] all = codeDir(c).listFiles(File::isDirectory);
        List<File> list = new ArrayList<>();
        if (all != null) list.addAll(Arrays.asList(all));
        list.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return list;
    }

    static boolean hasCode(File pack) {
        String[] names = pack.list();
        if (names != null) for (String n : names) {
            String l = n.toLowerCase();
            if (l.equals("patches.txt") || l.endsWith(".asm")) return true;
        }
        return false;
    }

    // ---- rules.txt: the pack's name and its presets

    static final class Category {
        final String name;
        final List<String> presets = new ArrayList<>();
        int defaultIndex;
        boolean hasDefault;
        Category(String name) { this.name = name; }
    }

    static String title(File pack) {
        for (String[] kv : section(pack, "definition")) if (kv[0].equals("name")) return unquote(kv[1]);
        return pack.getName();
    }

    /** the preset categories in file order ("" for presets without a category) */
    static List<Category> categories(File pack) {
        Map<String, Category> map = new LinkedHashMap<>();
        List<List<String[]>> presets = sections(pack, "preset");
        for (List<String[]> p : presets) {
            String name = null, category = "";
            boolean isDefault = false;
            for (String[] kv : p) {
                if (kv[0].equals("name")) name = unquote(kv[1]);
                else if (kv[0].equals("category")) category = unquote(kv[1]);
                else if (kv[0].equals("default")) isDefault = !kv[1].trim().equals("0") && !kv[1].trim().isEmpty();
            }
            if (name == null) continue;
            Category cat = map.computeIfAbsent(category, Category::new);
            if (isDefault && !cat.hasDefault) {  // the first one, as cemu_patches.py picks it
                cat.hasDefault = true;
                cat.defaultIndex = cat.presets.size();
            }
            cat.presets.add(name);
        }
        return new ArrayList<>(map.values());
    }

    private static List<String[]> section(File pack, String wanted) {
        List<List<String[]>> all = sections(pack, wanted);
        return all.isEmpty() ? new ArrayList<>() : all.get(0);
    }

    private static List<List<String[]>> sections(File pack, String wanted) {
        List<List<String[]>> out = new ArrayList<>();
        List<String[]> current = null;
        String text;
        try {
            text = OnDeviceGame.readText(new File(pack, "rules.txt"));
        } catch (IOException e) {
            return out;
        }
        for (String raw : text.split("\n")) {
            String line = stripComment(raw).trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("[") && line.endsWith("]")) {
                current = line.substring(1, line.length() - 1).trim().equalsIgnoreCase(wanted) ? new ArrayList<>() : null;
                if (current != null) out.add(current);
                continue;
            }
            int eq = line.indexOf('=');
            if (current != null && eq > 0)
                current.add(new String[] {line.substring(0, eq).trim().toLowerCase(), line.substring(eq + 1).trim()});
        }
        return out;
    }

    private static String stripComment(String s) {
        boolean quoted = false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '"') quoted = !quoted;
            if (!quoted && s.charAt(i) == '#') return s.substring(0, i);
        }
        return s;
    }

    private static String unquote(String s) {
        s = s.trim();
        return s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }

    // ---- the chosen presets (.choices.json in the pack: {category: preset})

    static Map<String, String> choices(File pack) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            JSONObject o = new JSONObject(OnDeviceGame.readText(new File(pack, ".choices.json")));
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                out.put(k, o.getString(k));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static void choose(File pack, Map<String, String> choices) throws IOException {
        OnDeviceGame.writeText(new File(pack, ".choices.json"), new JSONObject(choices).toString());
    }

    /** cemu_patches.py's pack argument: DIR, DIR::Preset or DIR::Category=Preset,... */
    static String argument(File pack) {
        Map<String, String> chosen = choices(pack);
        if (chosen.isEmpty()) return pack.getPath();
        StringBuilder s = new StringBuilder(pack.getPath()).append("::");
        boolean first = true;
        for (Map.Entry<String, String> e : chosen.entrySet()) {
            if (!first) s.append(',');
            first = false;
            s.append(e.getKey().isEmpty() ? e.getValue() : e.getKey() + "=" + e.getValue());
        }
        return s.toString();
    }

    private static String stampSeen = "", stampValue = "";

    /** what the code packs build into the game: the contents of their files and the chosen presets, so a pack
     * added again or a preset chosen back gives the stamp it had (the screen asks twice a second: the files
     * are read only when their sizes or times change) */
    static synchronized String stamp(Context c) {
        List<File> packs = codePacks(c);
        if (packs.isEmpty()) return "";
        StringBuilder seen = new StringBuilder();
        for (File pack : packs) {
            seen.append(pack.getName()).append('|').append(choices(pack)).append('|');
            for (File f : sources(pack))
                seen.append(f.getName()).append(':').append(f.length()).append(':').append(f.lastModified()).append(';');
        }
        if (seen.toString().equals(stampSeen)) return stampValue;
        StringBuilder s = new StringBuilder();
        try {
            for (File pack : packs)
                s.append(OnDeviceGame.sha256(pack.getName() + "|" + changedChoices(pack), sources(pack)));
        } catch (IOException e) {  // being replaced right now: not a stamp to keep
            return OnDeviceGame.sha256(seen.toString());
        }
        stampSeen = seen.toString();
        return stampValue = OnDeviceGame.sha256(s.toString());
    }

    /** the choices that differ from the pack's defaults: choosing a default builds what choosing nothing does */
    private static Map<String, String> changedChoices(File pack) {
        Map<String, String> out = new java.util.TreeMap<>(choices(pack));
        for (Category cat : categories(pack)) out.remove(cat.name, cat.presets.get(cat.defaultIndex));
        return out;
    }

    /** the files cemu_patches.py reads */
    private static File[] sources(File pack) {
        File[] files = pack.listFiles(f -> {
            String n = f.getName().toLowerCase();
            return f.isFile() && (n.equals("rules.txt") || n.equals("patches.txt") || n.endsWith(".asm"));
        });
        if (files == null) return new File[0];
        Arrays.sort(files);
        return files;
    }

    // ---- import from a folder chosen with Android's picker

    private static void copyTree(File from, File to) throws IOException {
        if (from.isDirectory()) {
            if (!to.isDirectory() && !to.mkdirs()) throw new IOException("cannot create " + to);
            File[] list = from.listFiles();
            if (list != null) for (File f : list) copyTree(f, new File(to, f.getName()));
            return;
        }
        java.nio.file.Files.copy(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** copies the chosen folder; returns {code packs added, content packs queued} */
    static int[] importTree(Context c, Uri tree) throws IOException {
        ContentResolver cr = c.getContentResolver();
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        File staging = new File(c.getNoBackupFilesDir(), "packs.staging");
        OnDeviceGame.deleteTree(staging);
        File top = new File(staging, safe(name(cr, DocumentsContract.buildDocumentUriUsingTree(tree, rootId))));
        copy(cr, tree, rootId, top, 0);
        List<File> packs = new ArrayList<>();
        findPacks(top, packs, 0);
        if (packs.isEmpty()) {
            OnDeviceGame.deleteTree(staging);
            throw new IOException(c.getString(R.string.packs_none));
        }
        int code = 0, content = 0;
        for (File pack : packs) {
            String id = safe(pack == top ? pack.getName() : top.getName() + "_" + pack.getName());
            File target = new File(hasCode(pack) ? codeDir(c) : importDir(c), id);
            target.getParentFile().mkdirs();
            OnDeviceGame.deleteTree(target);
            // the file packs go to the game's folder on shared storage: another file system, so a copy
            if (!pack.renameTo(target)) {
                copyTree(pack, target);
                OnDeviceGame.deleteTree(pack);
            }
            if (hasCode(target)) code++; else content++;
        }
        OnDeviceGame.deleteTree(staging);
        return new int[] {code, content};
    }

    private static void findPacks(File dir, List<File> out, int depth) {
        if (new File(dir, "rules.txt").isFile()) { out.add(dir); return; }
        File[] children = dir.listFiles(File::isDirectory);
        if (children == null || depth > 4) return;
        for (File child : children) findPacks(child, out, depth + 1);
    }

    private static void copy(ContentResolver cr, Uri tree, String docId, File into, int depth) throws IOException {
        if (depth > 12) throw new IOException("folders nested too deep");
        into.mkdirs();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor cur = cr.query(children, cols, null, null, null)) {
            if (cur == null) return;
            byte[] buf = new byte[1 << 16];
            while (cur.moveToNext()) {
                String id = cur.getString(0), name = safe(cur.getString(1)), mime = cur.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    copy(cr, tree, id, new File(into, name), depth + 1);
                    continue;
                }
                try (InputStream in = cr.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id));
                     OutputStream out = new FileOutputStream(new File(into, name))) {
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
    }

    private static String name(ContentResolver cr, Uri doc) {
        try (Cursor cur = cr.query(doc, new String[] {DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) return cur.getString(0);
        } catch (Exception ignored) {
        }
        return "pack";
    }

    private static String safe(String s) {
        String r = s == null ? "" : s.replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        return r.isEmpty() || r.startsWith(".") ? "pack" + r : r;
    }
}
