package ch.plum.bg3;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Where the game lives.
 *
 * The game is run in place from a folder the user picks (e.g. /sdcard/Games/BG3): nothing is
 * copied into the app's private directory, so the APK can be updated or reinstalled without
 * touching the 150 GB of game data. Reading a folder outside Android/data needs the
 * "All files access" permission (MANAGE_EXTERNAL_STORAGE) on Android 11+.
 *
 * The legacy location (Android/data/ch.plum.bg3/files/game) is still used as a fallback, so
 * installations imported with older versions keep working.
 */
public final class GameLocation {
    public static final String PREF_GAME_PATH = "game_path";

    private GameLocation() {}

    /** A folder is a valid game root if it holds bin/bg3 and Data/Engine.pak. */
    public static boolean isGameRoot(File dir) {
        return dir != null
                && new File(dir, "bin/bg3").isFile()
                && new File(dir, "Data/Engine.pak").isFile();
    }

    /**
     * Returns dir itself if it is a game root, otherwise looks one or two levels down
     * (users often pick the parent folder, e.g. "Games" instead of "Games/BG3").
     */
    public static File findGameRoot(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        if (isGameRoot(dir)) return dir;
        File[] kids = dir.listFiles();
        if (kids == null) return null;
        for (File k : kids) {
            if (k.isDirectory() && isGameRoot(k)) return k;
        }
        for (File k : kids) {
            if (!k.isDirectory() || k.getName().startsWith(".")) continue;
            File[] gk = k.listFiles();
            if (gk == null) continue;
            for (File g : gk) {
                if (g.isDirectory() && isGameRoot(g)) return g;
            }
        }
        return null;
    }

    /** Legacy, app-private game directory (data copied in by the old importer). */
    public static File legacyDir(Context ctx) {
        File[] dirs = ctx.getExternalFilesDirs(null);
        File bestEmpty = null;
        long bestFree = -1;
        if (dirs != null) {
            for (File d : dirs) {
                if (d == null) continue;
                File g = new File(d, "game");
                if (isGameRoot(g)) return g;
                if (d.isDirectory() || d.mkdirs()) {
                    long free = d.getUsableSpace();
                    if (free > bestFree) {
                        bestFree = free;
                        bestEmpty = g;
                    }
                }
            }
        }
        if (bestEmpty != null) return bestEmpty;
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        return new File(base, "game");
    }

    public static String savedPath(Context ctx) {
        return prefs(ctx).getString(PREF_GAME_PATH, "");
    }

    public static void savePath(Context ctx, File dir) {
        prefs(ctx).edit().putString(PREF_GAME_PATH, dir == null ? "" : dir.getAbsolutePath()).apply();
    }

    /** True if the user picked an external folder (in-place mode). */
    public static boolean isExternal(Context ctx) {
        return !savedPath(ctx).isEmpty();
    }

    /** The folder the game will run from. */
    public static File resolve(Context ctx) {
        String p = savedPath(ctx);
        if (!p.isEmpty()) return new File(p);
        return legacyDir(ctx);
    }

    public static boolean hasGameData(Context ctx) {
        return isGameRoot(resolve(ctx));
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Launcher.PREFS, Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------------------------------
    // Storage permission
    // ---------------------------------------------------------------------------------------

    public static boolean hasStorageAccess(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                && ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    public static void requestStorageAccess(Activity act, int requestCode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + act.getPackageName()));
                act.startActivityForResult(i, requestCode);
            } catch (Exception e) {
                act.startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), requestCode);
            }
        } else {
            act.requestPermissions(new String[] {
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE }, requestCode);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Folder picking helpers
    // ---------------------------------------------------------------------------------------

    /**
     * Converts a SAF tree URI from ACTION_OPEN_DOCUMENT_TREE into a real filesystem path
     * (only works for the built-in external storage provider, which covers internal storage
     * and SD cards). Returns null for other providers (cloud drives etc.).
     */
    public static File treeUriToFile(Uri treeUri) {
        if (treeUri == null) return null;
        if (!"com.android.externalstorage.documents".equals(treeUri.getAuthority())) return null;
        String docId;
        try {
            docId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (Exception e) {
            return null;
        }
        int colon = docId.indexOf(':');
        String volume = colon >= 0 ? docId.substring(0, colon) : docId;
        String rel = colon >= 0 ? docId.substring(colon + 1) : "";
        File base;
        if ("primary".equalsIgnoreCase(volume)) {
            base = Environment.getExternalStorageDirectory();
        } else if ("home".equalsIgnoreCase(volume)) {
            base = new File(Environment.getExternalStorageDirectory(), "Documents");
        } else {
            base = new File("/storage/" + volume);
        }
        return rel.isEmpty() ? base : new File(base, rel);
    }

    /** All mounted storage roots: internal shared storage + SD cards / USB drives. */
    public static List<File> storageRoots(Context ctx) {
        Set<String> seen = new LinkedHashSet<>();
        List<File> out = new ArrayList<>();
        File primary = Environment.getExternalStorageDirectory();
        if (primary != null && seen.add(primary.getAbsolutePath())) out.add(primary);
        File[] app = ctx.getExternalFilesDirs(null);
        if (app != null) {
            for (File d : app) {
                if (d == null) continue;
                String p = d.getAbsolutePath();
                int idx = p.indexOf("/Android/data/");
                if (idx > 0) {
                    String root = p.substring(0, idx);
                    if (seen.add(root)) out.add(new File(root));
                }
            }
        }
        File storage = new File("/storage");
        File[] vols = storage.listFiles();
        if (vols != null) {
            for (File v : vols) {
                String n = v.getName();
                if (n.equals("self") || n.equals("emulated")) continue;
                if (v.isDirectory() && seen.add(v.getAbsolutePath())) out.add(v);
            }
        }
        return out;
    }

    /**
     * Searches every storage root two levels deep for a game installation.
     * Returns all hits (usually one).
     */
    public static List<File> autoDetect(Context ctx) {
        List<File> hits = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (File root : storageRoots(ctx)) {
            File[] l1 = root.listFiles();
            if (l1 == null) continue;
            for (File a : l1) {
                if (!a.isDirectory() || a.getName().startsWith(".") || a.getName().equals("Android")) continue;
                if (isGameRoot(a)) { if (seen.add(a.getAbsolutePath())) hits.add(a); continue; }
                File[] l2 = a.listFiles();
                if (l2 == null) continue;
                for (File b : l2) {
                    if (b.isDirectory() && isGameRoot(b) && seen.add(b.getAbsolutePath())) hits.add(b);
                }
            }
        }
        File legacy = legacyDir(ctx);
        if (isGameRoot(legacy) && seen.add(legacy.getAbsolutePath())) hits.add(legacy);
        return hits;
    }
}
