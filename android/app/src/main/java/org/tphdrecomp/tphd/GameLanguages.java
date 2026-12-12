package org.tphdrecomp.tphd;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// The text languages the dump carries (one res/Msg* folder each) and the one chosen, as the game reads it:
// "language" and "language_region" in config/tphd/settings.ini (runtime/src/game_languages.cpp: the language code
// and region the console reports). The game reads them when it starts.
final class GameLanguages {
    private GameLanguages() {}

    static final class Language {
        final int code;
        final String region, folder;
        final int name;  // string resource
        Language(int code, String region, String folder, int name) {
            this.code = code; this.region = region; this.folder = folder; this.name = name;
        }
    }

    // game_languages.cpp variants(), with the message folder each one reads
    static final Language[] ALL = {
        new Language(1, "us", "Msgus", R.string.lang_en_us),
        new Language(1, "eu", "Msguk", R.string.lang_en_eu),
        new Language(2, "us", "Msgusfr", R.string.lang_fr_us),
        new Language(2, "eu", "Msgfr", R.string.lang_fr_eu),
        new Language(5, "us", "Msgussp", R.string.lang_es_us),
        new Language(5, "eu", "Msgsp", R.string.lang_es_eu),
        new Language(3, "eu", "Msgde", R.string.lang_de),
        new Language(4, "eu", "Msgit", R.string.lang_it),
        new Language(0, "jp", "Msgjp", R.string.lang_ja),
    };

    static File settings(Context c) { return new File(c.getExternalFilesDir(null), "config/tphd/settings.ini"); }

    /** the languages this dump has text for */
    static List<Language> available(Context c) {
        List<Language> out = new ArrayList<>();
        File res = new File(OnDeviceGame.gameDir(c), "content/res");
        for (Language l : ALL) if (new File(res, l.folder).isDirectory()) out.add(l);
        return out;
    }

    /** the chosen one (the game's default: English, North America) */
    static Language current(Context c) {
        Map<String, String> v = read(c);
        int code = 1;
        try { code = Integer.parseInt(v.getOrDefault("language", "1").trim()); } catch (NumberFormatException ignored) {}
        String region = v.getOrDefault("language_region", "").trim();
        Language first = null;
        for (Language l : ALL) {
            if (l.code != code) continue;
            if (l.region.equals(region)) return l;
            if (first == null) first = l;
        }
        return first != null ? first : ALL[0];
    }

    static void choose(Context c, Language l) throws IOException {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("language", String.valueOf(l.code));
        v.put("language_region", l.region);
        write(c, v);
    }

    /** a file pack that replaces this language's text (a translation), by name; null: none */
    static String translatedBy(Context c, Language l) {
        for (File pack : CemuPacks.filePacks(c))
            if (new File(pack, "content/res/" + l.folder).isDirectory()) return CemuPacks.title(pack);
        return null;
    }

    private static Map<String, String> read(Context c) {
        Map<String, String> v = new LinkedHashMap<>();
        try {
            for (String line : OnDeviceGame.readText(settings(c)).split("\n")) {
                int eq = line.indexOf('=');
                if (line.startsWith("#") || eq < 0) continue;
                v.put(line.substring(0, eq), line.substring(eq + 1));
            }
        } catch (IOException ignored) {
        }
        return v;
    }

    /** sets keys in settings.ini, keeping the other lines */
    private static void write(Context c, Map<String, String> keys) throws IOException {
        File f = settings(c);
        StringBuilder out = new StringBuilder();
        Map<String, String> left = new LinkedHashMap<>(keys);
        String text = f.isFile() ? OnDeviceGame.readText(f) : "# Twilight Princess HD settings (settings overlay, F1)\n";
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            String key = eq > 0 && !line.startsWith("#") ? line.substring(0, eq) : null;
            if (key != null && left.containsKey(key)) {
                out.append(key).append('=').append(left.remove(key)).append('\n');
            } else if (!line.isEmpty()) {
                out.append(line).append('\n');
            }
        }
        for (Map.Entry<String, String> e : left.entrySet()) out.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        f.getParentFile().mkdirs();
        OnDeviceGame.writeText(f, out.toString());
    }
}
