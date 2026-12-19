package ch.plum.bg3;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Backs up original game files before the launcher changes them, so they can be restored.
 *
 * Every change goes through {@link #beforeWrite(File, String)}: the first time a file is
 * touched, its original is copied into {@code <game>/.bg3android_backup/files/<relPath>} and
 * the file is listed in {@code manifest.txt}. A file the launcher creates (that did not exist
 * before) is listed too, so a restore removes it again. Later changes to the same file keep
 * the first (true original) backup.
 *
 * {@link #restoreAll(File)} puts every original back, deletes created files and removes the
 * backup folder, so the game folder is exactly as it was before.
 */
public final class GameFileBackup {
    public static final String BACKUP_DIR = ".bg3android_backup";
    private static final String MANIFEST = "manifest.txt";
    private static final char MODIFIED = 'M';
    private static final char CREATED = 'C';

    public static final class Entry {
        public final String relPath;
        public final boolean created;
        Entry(String relPath, boolean created) { this.relPath = relPath; this.created = created; }
    }

    private GameFileBackup() {}

    private static File backupRoot(File gameDir) { return new File(gameDir, BACKUP_DIR); }

    private static File manifestFile(File gameDir) { return new File(backupRoot(gameDir), MANIFEST); }

    public static List<Entry> list(File gameDir) {
        return new ArrayList<>(readManifest(gameDir).values());
    }

    public static boolean hasBackups(File gameDir) {
        return !readManifest(gameDir).isEmpty();
    }

    /** Call before changing or creating {@code relPath} inside the game folder. */
    public static synchronized void beforeWrite(File gameDir, String relPath) throws IOException {
        Map<String, Entry> m = readManifest(gameDir);
        if (m.containsKey(relPath)) return; // original already saved
        File src = new File(gameDir, relPath);
        boolean created = !src.exists();
        if (!created) {
            File dst = new File(backupRoot(gameDir), "files/" + relPath);
            File parent = dst.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Cannot create " + parent);
            }
            copy(src, dst);
            if (dst.length() != src.length()) throw new IOException("Backup copy incomplete: " + relPath);
        }
        m.put(relPath, new Entry(relPath, created));
        writeManifest(gameDir, m);
    }

    /** Restores all originals. Returns the number of files restored or removed. */
    public static synchronized int restoreAll(File gameDir) throws IOException {
        Map<String, Entry> m = readManifest(gameDir);
        int n = 0;
        for (Entry e : m.values()) {
            File target = new File(gameDir, e.relPath);
            if (e.created) {
                if (target.exists() && !target.delete()) throw new IOException("Cannot delete " + target);
            } else {
                File src = new File(backupRoot(gameDir), "files/" + e.relPath);
                if (!src.isFile()) throw new IOException("Backup missing: " + e.relPath);
                File parent = target.getParentFile();
                if (parent != null) //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                copy(src, target);
            }
            n++;
        }
        deleteRec(backupRoot(gameDir));
        return n;
    }

    // ---------------------------------------------------------------------------------------

    private static Map<String, Entry> readManifest(File gameDir) {
        Map<String, Entry> m = new LinkedHashMap<>();
        File f = manifestFile(gameDir);
        if (!f.isFile()) return m;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.length() < 3 || line.charAt(1) != '\t') continue;
                String rel = line.substring(2);
                m.put(rel, new Entry(rel, line.charAt(0) == CREATED));
            }
        } catch (IOException ignored) {}
        return m;
    }

    private static void writeManifest(File gameDir, Map<String, Entry> m) throws IOException {
        File root = backupRoot(gameDir);
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Cannot create " + root);
        File tmp = new File(root, MANIFEST + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            for (Entry e : m.values()) {
                w.write(e.created ? CREATED : MODIFIED);
                w.write('\t');
                w.write(e.relPath);
                w.write('\n');
            }
        }
        File dst = manifestFile(gameDir);
        if (!tmp.renameTo(dst)) {
            copy(tmp, dst);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    static void copy(File src, File dst) throws IOException {
        File tmp = new File(dst.getParentFile(), dst.getName() + ".part");
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        if (dst.exists() && !dst.delete()) throw new IOException("Cannot replace " + dst);
        if (!tmp.renameTo(dst)) throw new IOException("Cannot write " + dst);
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
