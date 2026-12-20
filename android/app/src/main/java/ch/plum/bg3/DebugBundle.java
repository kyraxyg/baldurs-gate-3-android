package ch.plum.bg3;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Debug mode: live logcat capture while the game runs, and a one-tap ZIP with every log.
 */
public final class DebugBundle {
    public static final String PREF_DEBUG = "debug_mode";
    static final String LOGCAT_FILE = "debug_logcat.txt";
    private static final long LOGCAT_CAP = 64L * 1024 * 1024;
    private static final long PER_FILE_CAP = 64L * 1024 * 1024;

    private DebugBundle() {}

    public static boolean isEnabled(Context ctx) {
        return ctx.getSharedPreferences(Launcher.PREFS, Context.MODE_PRIVATE).getBoolean(PREF_DEBUG, false);
    }

    /**
     * Streams this app's logcat into user/debug_logcat.txt until the game process exits.
     * The logcat child is fed through a pipe, so it ends on its own when our process dies.
     */
    static void startLogcatCapture(Context ctx) {
        final File out = new File(Launcher.userDir(ctx), LOGCAT_FILE);
        Thread t = new Thread(() -> {
            Process p = null;
            try {
                p = new ProcessBuilder("logcat", "-v", "threadtime", "*:V")
                        .redirectErrorStream(true).start();
                try (InputStream in = p.getInputStream(); OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    long total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (total < LOGCAT_CAP) {
                            os.write(buf, 0, n);
                            os.flush();
                        }
                        total += n;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (p != null) p.destroy();
            }
        }, "debug-logcat");
        t.setDaemon(true);
        t.start();
    }

    /** Writes a ZIP with every diagnostic file + a game-folder report to the SAF uri. Returns bytes written. */
    static long export(Context ctx, ContentResolver cr, Uri uri, String header) throws IOException {
        File user = Launcher.userDir(ctx);
        long written = 0;
        try (OutputStream raw = cr.openOutputStream(uri, "w")) {
            if (raw == null) throw new IOException("cannot open destination");
            try (ZipOutputStream zos = new ZipOutputStream(raw)) {
                putText(zos, "00_summary.txt", header + "\n" + gameReport(ctx));
                File[] files = user.listFiles();
                if (files != null) {
                    Arrays.sort(files);
                    for (File f : files) {
                        if (!f.isFile() || f.length() == 0) continue;
                        String n = f.getName().toLowerCase(Locale.ROOT);
                        if (n.endsWith(".log") || n.endsWith(".txt")) {
                            written += putFile(zos, "logs/" + f.getName(), f);
                        }
                    }
                }
                // SPIR-V of HDR (PQ) / calibration shaders saved by the Vulkan bridge in debug mode.
                File[] spv = new File(user, "debug_shaders").listFiles();
                if (spv != null) {
                    Arrays.sort(spv);
                    for (File f : spv) {
                        if (f.isFile() && f.getName().endsWith(".spv")) written += putFile(zos, "shaders/" + f.getName(), f);
                    }
                }
                File gs = SaveManager.graphicSettingsFile(ctx);
                if (gs.isFile()) written += putFile(zos, "config/graphicSettings.lsx", gs);
                File gd = Launcher.gameDir(ctx);
                File lang = new File(gd, LanguageManager.LANG_FILE);
                if (lang.isFile()) written += putFile(zos, "config/language.lsx", lang);
                // Recent logcat snapshot as well (covers the launcher process).
                putText(zos, "logs/logcat_snapshot.txt", snapshotLogcat());
            }
        }
        return written;
    }

    private static String gameReport(Context ctx) {
        StringBuilder sb = new StringBuilder();
        File gd = Launcher.gameDir(ctx);
        sb.append("Exported: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        sb.append("Game dir: ").append(gd.getAbsolutePath())
                .append(" (in-place=").append(GameLocation.isExternal(ctx))
                .append(", valid=").append(GameLocation.isGameRoot(gd))
                .append(", storage-access=").append(GameLocation.hasStorageAccess(ctx)).append(")\n");
        sb.append("Debug mode: ").append(isEnabled(ctx)).append('\n');
        if (GameLocation.isGameRoot(gd)) {
            String cur = LanguageManager.current(gd);
            sb.append("Language: ").append(cur).append(" (installed=").append(LanguageManager.isInstalled(gd, cur)).append(")\n");
            sb.append("Backups: ");
            for (GameFileBackup.Entry e : GameFileBackup.list(gd)) sb.append(e.created ? "+" : "~").append(e.relPath).append(' ');
            sb.append('\n');
        }
        sb.append("\n--- bin/ ---\n");
        listDir(sb, new File(gd, "bin"), "", 1);
        sb.append("\n--- Data/Localization/ ---\n");
        listDir(sb, new File(gd, "Data/Localization"), "", 3);
        sb.append("\n--- Data/ (top level) ---\n");
        listDir(sb, new File(gd, "Data"), "", 1);
        return sb.toString();
    }

    private static void listDir(StringBuilder sb, File dir, String indent, int depth) {
        File[] kids = dir.listFiles();
        if (kids == null) { sb.append(indent).append("(unreadable or missing: ").append(dir).append(")\n"); return; }
        Arrays.sort(kids);
        for (File k : kids) {
            if (k.isDirectory()) {
                sb.append(indent).append(k.getName()).append("/\n");
                if (depth > 1) listDir(sb, k, indent + "  ", depth - 1);
            } else {
                sb.append(indent).append(k.getName()).append("  ").append(k.length()).append(" B\n");
            }
        }
    }

    private static String snapshotLogcat() {
        Process p = null;
        try {
            p = new ProcessBuilder("logcat", "-d", "-v", "threadtime").redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null && sb.length() < 8 * 1024 * 1024) sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            return "logcat unavailable: " + t;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static void putText(ZipOutputStream zos, String name, String text) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(text.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    /** Adds the file (its last PER_FILE_CAP bytes if larger). */
    private static long putFile(ZipOutputStream zos, String name, File f) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        long n = 0;
        try (FileInputStream in = new FileInputStream(f)) {
            long skip = Math.max(0, f.length() - PER_FILE_CAP);
            while (skip > 0) {
                long s = in.skip(skip);
                if (s <= 0) break;
                skip -= s;
            }
            byte[] buf = new byte[256 * 1024];
            int r;
            while ((r = in.read(buf)) > 0) { zos.write(buf, 0, r); n += r; }
        }
        zos.closeEntry();
        return n;
    }
}
