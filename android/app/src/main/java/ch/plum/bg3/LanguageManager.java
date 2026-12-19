package ch.plum.bg3;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads and switches the game's text language.
 *
 * BG3 reads the language from {@code Data/Localization/language.lsx}
 * ({@code <attribute id="Value" ... value="English"/>}) and loads the text from
 * {@code Data/Localization/<Language>/<Language>.pak}. Steam only downloads the pak of the
 * language selected in Steam, so a copy installed in Russian has no Turkish.pak. Switching to
 * a language whose pak is missing makes the game fail at startup (black screen), so the
 * launcher only lets you pick installed languages.
 *
 * Every change is made in the game folder itself, after {@link GameFileBackup} has saved the
 * original file.
 */
public final class LanguageManager {
    public static final String LANG_FILE = "Data/Localization/language.lsx";
    private static final String LOC_DIR = "Data/Localization";

    /** Folder name used by Larian → display name. */
    private static final Map<String, String> KNOWN = new LinkedHashMap<>();
    static {
        KNOWN.put("English", "English");
        KNOWN.put("Turkish", "Türkçe");
        KNOWN.put("German", "Deutsch");
        KNOWN.put("French", "Français");
        KNOWN.put("Spanish", "Español");
        KNOWN.put("LatinSpanish", "Español (Latinoamérica)");
        KNOWN.put("Italian", "Italiano");
        KNOWN.put("Polish", "Polski");
        KNOWN.put("Russian", "Русский");
        KNOWN.put("Ukrainian", "Українська");
        KNOWN.put("BrazilianPortuguese", "Português (Brasil)");
        KNOWN.put("Korean", "한국어");
        KNOWN.put("Japanese", "日本語");
        KNOWN.put("Chinese", "简体中文");
        KNOWN.put("ChineseTraditional", "繁體中文");
    }

    private static final String[] NOT_LANGUAGES = { "Voice", "VoiceMeta", "Video", "Sound", "Audio" };

    private static final Pattern VALUE_ATTR = Pattern.compile(
            "(<attribute\\s[^>]*id=\"Value\"[^>]*value=\")([^\"]*)(\")");
    private static final Pattern VALUE_ATTR_REV = Pattern.compile(
            "(<attribute\\s[^>]*value=\")([^\"]*)(\"[^>]*id=\"Value\")");

    public static final class Language {
        public final String id;
        public final String displayName;
        public final boolean installed;
        Language(String id, String displayName, boolean installed) {
            this.id = id; this.displayName = displayName; this.installed = installed;
        }
    }

    private LanguageManager() {}

    public static String displayName(String id) {
        if (id == null) return "?";
        String d = KNOWN.get(id);
        return d != null ? d : id;
    }

    /** True if the text pak for this language is in the game folder. */
    public static boolean isInstalled(File gameDir, String id) {
        File loc = new File(gameDir, LOC_DIR);
        if (new File(loc, id + "/" + id + ".pak").isFile()) return true;
        if (new File(loc, id + ".pak").isFile()) return true;
        File sub = new File(loc, id);
        File[] kids = sub.listFiles();
        if (kids != null) {
            for (File k : kids) if (k.isFile() && k.getName().toLowerCase(Locale.ROOT).endsWith(".pak")) return true;
        }
        return false;
    }

    /** Every known language plus any unknown language folder found on disk; installed ones first. */
    public static List<Language> list(File gameDir) {
        Map<String, Boolean> ids = new LinkedHashMap<>();
        for (String id : KNOWN.keySet()) ids.put(id, isInstalled(gameDir, id));
        File[] kids = new File(gameDir, LOC_DIR).listFiles();
        if (kids != null) {
            for (File k : kids) {
                String n = k.getName();
                if (!k.isDirectory() || ids.containsKey(n) || isNotLanguage(n)) continue;
                if (isInstalled(gameDir, n)) ids.put(n, true);
            }
        }
        List<Language> installed = new ArrayList<>();
        List<Language> missing = new ArrayList<>();
        for (Map.Entry<String, Boolean> e : ids.entrySet()) {
            Language l = new Language(e.getKey(), displayName(e.getKey()), e.getValue());
            (l.installed ? installed : missing).add(l);
        }
        installed.addAll(missing);
        return installed;
    }

    private static boolean isNotLanguage(String n) {
        for (String s : NOT_LANGUAGES) if (s.equalsIgnoreCase(n)) return true;
        return false;
    }

    /** Current language from language.lsx, or "English" if the file is missing (the game's default). */
    public static String current(File gameDir) {
        File f = new File(gameDir, LANG_FILE);
        if (!f.isFile()) return "English";
        try {
            String s = read(f);
            Matcher m = VALUE_ATTR.matcher(s);
            if (m.find()) return m.group(2);
            m = VALUE_ATTR_REV.matcher(s);
            if (m.find()) return m.group(2);
        } catch (IOException ignored) {}
        return "?";
    }

    /** Writes the new language into language.lsx (original backed up first). */
    public static void setLanguage(File gameDir, String id) throws IOException {
        if (!id.matches("[A-Za-z_]+")) throw new IOException("Invalid language id: " + id);
        File f = new File(gameDir, LANG_FILE);
        String out;
        if (f.isFile()) {
            String s = read(f);
            Matcher m = VALUE_ATTR.matcher(s);
            if (!m.find()) {
                m = VALUE_ATTR_REV.matcher(s);
                if (!m.find()) throw new IOException("language.lsx has an unknown format");
            }
            out = s.substring(0, m.start(2)) + id + s.substring(m.end(2));
        } else {
            out = template(id);
        }
        GameFileBackup.beforeWrite(gameDir, LANG_FILE);
        File parent = f.getParentFile();
        if (parent != null) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        File tmp = new File(parent, "language.lsx.tmp");
        try (OutputStream os = new FileOutputStream(tmp)) {
            os.write(out.getBytes(StandardCharsets.UTF_8));
        }
        if (f.exists() && !f.delete()) throw new IOException("Cannot replace " + f);
        if (!tmp.renameTo(f)) throw new IOException("Cannot write " + f);
    }

    private static String template(String id) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<save>\n"
                + "    <version major=\"4\" minor=\"0\" revision=\"9\" build=\"0\" />\n"
                + "    <region id=\"Language\">\n"
                + "        <node id=\"root\">\n"
                + "            <attribute id=\"Value\" type=\"FixedString\" value=\"" + id + "\" />\n"
                + "        </node>\n"
                + "    </region>\n"
                + "</save>\n";
    }

    private static String read(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 1 << 20)];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            return new String(b, 0, off, StandardCharsets.UTF_8);
        }
    }
}
