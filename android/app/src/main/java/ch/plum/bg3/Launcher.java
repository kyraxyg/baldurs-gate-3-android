package ch.plum.bg3;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.util.List;
import java.util.Locale;

/**
 * Launcher: game folder, language (with backup / restore), graphics, controls and tools.
 *
 * Layout (landscape): a left "hero" panel with the game status and a large Play button, and a
 * right panel with tabs (Game · Graphics · Controls · Advanced) made of cards.
 */
public class Launcher extends Activity {
    public static final String PREFS = "bg3_prefs";
    public static final String PREF_RES_MODE = "res_mode"; // 0=720p, 1=900p, 2=1080p
    public static final String PREF_ASPECT_MODE = "aspect_mode"; // 0=native_fullscreen, 1=stretch_16_9, 2=fit_16_9
    public static final String PREF_PERF_PRESET = "perf_preset"; // 0=60fps, 1=balanced, 2=custom, 3=native_no_fsr
    public static final String PREF_HDR_META = "hdr_meta"; // int: 0=auto (fix units, use panel peak), 1=game values, 2=off
    public static final String PREF_SWAP_RB = "swap_rb"; // boolean: fix blue tint (R<->B channel swap on Turnip/Android 13)
    public static final String PREF_PAD_MODE = "pad_mode"; // 0=Auto, 1=Always On, 2=Off
    public static final String PREF_TOUCH_MOUSE = "touch_mouse"; // boolean: screen taps send mouse events (default true)
    private static final String PREF_TAB = "launcher_tab";

    private static final int REQ_FOLDER = 1001;
    private static final int REQ_ZIP = 1002;
    private static final int REQ_DRIVER = 1003;
    private static final int REQ_IMPORT_SAVE = 1004;
    private static final int REQ_EXPORT_SAVE = 1005;
    private static final int REQ_EXPORT_LOG = 1006;
    private static final int REQ_PERMISSION = 1007;
    private static final int REQ_COPY_FOLDER = 1008;
    private static final int REQ_EXPORT_BUNDLE = 1009;

    // Palette
    private static final int C_BG = 0xFF0D0C11;
    private static final int C_PANEL = 0xFF15131B;
    private static final int C_CARD = 0xFF1C1924;
    private static final int C_CARD_STROKE = 0xFF2C2836;
    private static final int C_GOLD = 0xFFE2BC6E;
    private static final int C_GOLD_DARK = 0xFF9C7A35;
    private static final int C_TEXT = 0xFFF1ECE4;
    private static final int C_MUTED = 0xFFA39C92;
    private static final int C_OK = 0xFF6FCF8E;
    private static final int C_WARN = 0xFFF0B455;
    private static final int C_ERR = 0xFFEF6B6B;
    private static final int C_CHIP = 0xFF26222F;

    private CustomDriverManager customDrivers;
    private SharedPreferences prefs;

    private TextView heroPath;
    private TextView heroState;
    private TextView heroLang;
    private TextView heroSize;
    private TextView statusView;
    private ProgressBar progressBar;
    private TextView playBtn;
    private LinearLayout tabBar;
    private LinearLayout tabContent;
    private ScrollView tabScroll;
    private int currentTab;
    private volatile boolean busy = false;
    private Runnable afterPermission;

    // ---------------------------------------------------------------------------------------
    // Static paths (used by the game activity and helpers)
    // ---------------------------------------------------------------------------------------

    public static File gameDir(Context ctx) {
        return GameLocation.resolve(ctx);
    }

    public static File userDir(Context ctx) {
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        return new File(base, "user");
    }

    public static File jitCacheDir(Context ctx) {
        return new File(userDir(ctx), "jit_cache");
    }

    public static File obbDir(Context ctx) {
        File d = ctx.getObbDir();
        return d != null ? d : new File(userDir(ctx), "obb");
    }

    public static boolean hasGameData(Context ctx) {
        return GameLocation.hasGameData(ctx);
    }

    // ---------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        customDrivers = new CustomDriverManager(this, prefs);
        currentTab = prefs.getInt(PREF_TAB, 0);
        getWindow().setStatusBarColor(C_BG);
        getWindow().setNavigationBarColor(C_BG);
        setContentView(buildRoot());
        refreshState();
        checkAutoObbUnpack();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Returning from the "All files access" settings page, or the files changed meanwhile.
        if (!busy) refreshState();
    }

    // ---------------------------------------------------------------------------------------
    // Layout
    // ---------------------------------------------------------------------------------------

    private View buildRoot() {
        FrameLayout frame = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] { 0xFF1A1420, C_BG, 0xFF0A0A0E });
        frame.setBackground(bg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setPadding(dp(20), dp(16), dp(20), dp(16));
        frame.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(buildHero(), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 4f));
        View gap = new View(this);
        root.addView(gap, new LinearLayout.LayoutParams(dp(16), 1));
        root.addView(buildSettingsPanel(), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 6f));
        return frame;
    }

    private View buildHero() {
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(20), dp(18), dp(20), dp(18));
        hero.setBackground(round(C_PANEL, 18, C_CARD_STROKE));

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        sc.addView(inner);
        hero.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView title = text(getString(R.string.app_name), 26, C_GOLD);
        title.setTypeface(Typeface.SERIF, Typeface.BOLD);
        inner.addView(title);

        TextView sub = text(getString(BuildConfig.LAZY_JIT ? R.string.subtitle_lazy : R.string.subtitle_aot,
                BuildConfig.VERSION_NAME), 12, C_MUTED);
        sub.setPadding(0, dp(2), 0, dp(14));
        inner.addView(sub);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(dp(14), dp(12), dp(14), dp(12));
        info.setBackground(round(C_CARD, 14, C_CARD_STROKE));
        inner.addView(info, matchWrap());

        heroState = text("", 15, C_TEXT);
        heroState.setTypeface(Typeface.DEFAULT_BOLD);
        info.addView(heroState);
        heroPath = text("", 12, C_MUTED);
        heroPath.setPadding(0, dp(4), 0, dp(8));
        info.addView(heroPath);
        heroLang = text("", 13, C_TEXT);
        info.addView(heroLang);
        heroSize = text("", 13, C_MUTED);
        heroSize.setPadding(0, dp(2), 0, 0);
        info.addView(heroSize);

        statusView = text("", 13, C_TEXT);
        statusView.setPadding(dp(2), dp(12), dp(2), dp(4));
        inner.addView(statusView);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setVisibility(View.GONE);
        inner.addView(progressBar, matchWrap());

        playBtn = new TextView(this);
        playBtn.setText(getString(R.string.btn_play).toUpperCase(Locale.getDefault()));
        playBtn.setTextSize(20);
        playBtn.setTypeface(Typeface.SERIF, Typeface.BOLD);
        playBtn.setLetterSpacing(0.12f);
        playBtn.setTextColor(0xFF1A1206);
        playBtn.setGravity(Gravity.CENTER);
        GradientDrawable pbg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { 0xFFF0CF85, C_GOLD, C_GOLD_DARK });
        pbg.setCornerRadius(dp(14));
        playBtn.setBackground(pbg);
        playBtn.setOnClickListener(v -> launchGame());
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64));
        plp.topMargin = dp(12);
        hero.addView(playBtn, plp);
        return hero;
    }

    private View buildSettingsPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabBar.setBackground(round(C_PANEL, 14, C_CARD_STROKE));
        panel.addView(tabBar, matchWrap());

        int[] tabs = { R.string.tab_game, R.string.tab_graphics, R.string.tab_controls, R.string.tab_advanced };
        for (int i = 0; i < tabs.length; i++) {
            final int idx = i;
            TextView t = text(getString(tabs[i]), 14, C_MUTED);
            t.setGravity(Gravity.CENTER);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setPadding(dp(6), dp(10), dp(6), dp(10));
            t.setOnClickListener(v -> selectTab(idx));
            tabBar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        tabScroll = new ScrollView(this);
        tabScroll.setFillViewport(true);
        tabScroll.setVerticalScrollBarEnabled(false);
        tabContent = new LinearLayout(this);
        tabContent.setOrientation(LinearLayout.VERTICAL);
        tabContent.setPadding(0, dp(10), 0, dp(10));
        tabScroll.addView(tabContent);
        panel.addView(tabScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return panel;
    }

    private void selectTab(int idx) {
        currentTab = idx;
        prefs.edit().putInt(PREF_TAB, idx).apply();
        tabScroll.scrollTo(0, 0);
        rebuildTab();
    }

    private void rebuildTab() {
        for (int i = 0; i < tabBar.getChildCount(); i++) {
            TextView t = (TextView) tabBar.getChildAt(i);
            boolean sel = i == currentTab;
            t.setTextColor(sel ? 0xFF1A1206 : C_MUTED);
            t.setBackground(sel ? round(C_GOLD, 10, 0) : null);
        }
        tabContent.removeAllViews();
        switch (currentTab) {
            case 1: buildGraphicsTab(); break;
            case 2: buildControlsTab(); break;
            case 3: buildAdvancedTab(); break;
            default: buildGameTab(); break;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Tab: Game (folder, language, backups, saves)
    // ---------------------------------------------------------------------------------------

    private void buildGameTab() {
        File gd = gameDir(this);
        boolean external = GameLocation.isExternal(this);
        boolean ready = GameLocation.isGameRoot(gd);

        // Game folder
        LinearLayout c = card(R.string.card_folder, R.string.card_folder_hint);
        TextView path = text(gd.getAbsolutePath(), 13, ready ? C_TEXT : C_WARN);
        path.setTypeface(Typeface.MONOSPACE);
        path.setPadding(0, 0, 0, dp(8));
        c.addView(path);
        if (!external && ready) c.addView(note(getString(R.string.folder_legacy_note), C_MUTED));
        boolean perm = GameLocation.hasStorageAccess(this);
        if (!perm) {
            c.addView(note(getString(R.string.perm_missing), C_WARN));
            c.addView(buttonRow(button(getString(R.string.btn_grant_perm), true,
                    v -> GameLocation.requestStorageAccess(this, REQ_PERMISSION))));
        }
        c.addView(buttonRow(
                button(getString(R.string.btn_pick_folder), !ready, v -> withStorage(this::pickGameFolder)),
                button(getString(R.string.btn_auto_detect), false, v -> withStorage(this::autoDetect)),
                button(getString(R.string.btn_type_path), false, v -> withStorage(this::typePath))));

        // Language
        LinearLayout l = card(R.string.card_language, R.string.card_language_hint);
        if (ready) {
            String cur = LanguageManager.current(gd);
            boolean curOk = LanguageManager.isInstalled(gd, cur);
            l.addView(kv(getString(R.string.lang_current), LanguageManager.displayName(cur)
                    + (curOk ? "  ✓" : "  ⚠"), curOk ? C_OK : C_ERR));
            if (!curOk) l.addView(note(getString(R.string.lang_current_missing, cur), C_ERR));
            l.addView(buttonRow(button(getString(R.string.btn_change_language), false,
                    v -> withStorage(this::showLanguageDialog))));
        } else {
            l.addView(note(getString(R.string.need_game_first), C_MUTED));
        }

        // Backups
        LinearLayout b = card(R.string.card_backup, R.string.card_backup_hint);
        List<GameFileBackup.Entry> entries = ready ? GameFileBackup.list(gd) : java.util.Collections.emptyList();
        if (entries.isEmpty()) {
            b.addView(note(getString(R.string.backup_none), C_MUTED));
        } else {
            StringBuilder sb = new StringBuilder();
            for (GameFileBackup.Entry e : entries) {
                sb.append(e.created ? "＋ " : "✎ ").append(e.relPath).append('\n');
            }
            TextView list = text(sb.toString().trim(), 12, C_TEXT);
            list.setTypeface(Typeface.MONOSPACE);
            list.setPadding(0, 0, 0, dp(6));
            b.addView(list);
            b.addView(buttonRow(button(getString(R.string.btn_restore_originals), false,
                    v -> withStorage(this::confirmRestore))));
        }

        // Saves & mods
        LinearLayout s = card(R.string.card_saves, R.string.card_saves_hint);
        s.addView(buttonRow(
                button(getString(R.string.btn_import_save), false, v -> {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_IMPORT_SAVE);
                }),
                button(getString(R.string.btn_export_saves), false, v -> {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/zip");
                    i.putExtra(Intent.EXTRA_TITLE, "bg3-saves.zip");
                    startActivityForResult(i, REQ_EXPORT_SAVE);
                })));
        s.addView(note(getString(R.string.saves_location, userDir(this).getAbsolutePath()), C_MUTED));
    }

    // ---------------------------------------------------------------------------------------
    // Tab: Graphics
    // ---------------------------------------------------------------------------------------

    private void buildGraphicsTab() {
        LinearLayout r = card(R.string.card_resolution, R.string.card_resolution_hint);
        r.addView(segmented(new String[] {
                        getString(R.string.res_720p), getString(R.string.res_900p), getString(R.string.res_1080p) },
                Math.max(0, Math.min(2, prefs.getInt(PREF_RES_MODE, 0))),
                i -> prefs.edit().putInt(PREF_RES_MODE, i).apply()));

        final int[] presetOrder = { SaveManager.PRESET_PERF_60, SaveManager.PRESET_NATIVE_NO_FSR,
                SaveManager.PRESET_BALANCED, SaveManager.PRESET_CUSTOM };
        int curPreset = prefs.getInt(PREF_PERF_PRESET, SaveManager.PRESET_PERF_60);
        int presetIdx = 0;
        for (int i = 0; i < presetOrder.length; i++) if (presetOrder[i] == curPreset) presetIdx = i;
        LinearLayout p = card(R.string.card_preset, R.string.card_preset_hint);
        p.addView(segmented(new String[] {
                        getString(R.string.preset_perf_60), getString(R.string.preset_native_no_fsr),
                        getString(R.string.preset_balanced), getString(R.string.preset_custom) },
                presetIdx, i -> prefs.edit().putInt(PREF_PERF_PRESET, presetOrder[i]).apply()));

        LinearLayout a = card(R.string.card_aspect, R.string.card_aspect_hint);
        a.addView(segmented(new String[] {
                        getString(R.string.aspect_native), getString(R.string.aspect_stretch), getString(R.string.aspect_fit) },
                Math.max(0, Math.min(2, prefs.getInt(PREF_ASPECT_MODE, 0))),
                i -> prefs.edit().putInt(PREF_ASPECT_MODE, i).apply()));

        LinearLayout t = card(R.string.card_color_fix, R.string.card_color_fix_hint);
        t.addView(switchRow(getString(R.string.swap_rb_label), prefs.getBoolean(PREF_SWAP_RB, false),
                on -> prefs.edit().putBoolean(PREF_SWAP_RB, on).apply()));

        LinearLayout h = card(R.string.card_hdr, R.string.card_hdr_hint);
        h.addView(segmented(new String[] {
                        getString(R.string.hdr_auto), getString(R.string.hdr_game), getString(R.string.hdr_off) },
                Math.max(0, Math.min(2, prefs.getInt(PREF_HDR_META, 0))),
                i -> prefs.edit().putInt(PREF_HDR_META, i).apply()));
        float panelPeak = displayHdrPeak();
        float[] measured = SaveManager.measuredHdrRatio(this);
        TextView info = text(hdrInfo(panelPeak, measured), 13, C_TEXT);
        info.setPadding(0, dp(6), 0, dp(4));
        h.addView(info);
        if (panelPeak > 0f && measured != null) {
            float peak = SaveManager.usableHdrPeak(measured[0], panelPeak);
            h.addView(buttonRow(button(getString(R.string.hdr_apply_peak, String.valueOf(Math.round(peak))), false, v -> {
                boolean ok = SaveManager.applyHdrPeak(this, peak);
                info.setText(hdrInfo(panelPeak, measured));
                setStatus(getString(ok ? R.string.hdr_peak_applied : R.string.hdr_peak_no_settings));
            })));
        }
    }

    private String hdrInfo(float panelPeak, float[] measured) {
        float now = SaveManager.currentHdrPeak(this);
        String s = getString(R.string.hdr_peak_info,
                panelPeak > 0f ? String.valueOf(Math.round(panelPeak)) : "?",
                now > 0f ? String.valueOf(Math.round(now)) : "?");
        if (measured == null) return s + "\n" + getString(R.string.hdr_not_measured);
        return s + "\n" + getString(R.string.hdr_measured,
                String.format(java.util.Locale.US, "%.2f", measured[0]),
                String.valueOf(Math.round(measured[1])))
                + (measured[0] < 2f ? "\n" + getString(R.string.hdr_low_headroom) : "");
    }

    /** The panel's HDR peak brightness in nits as Android reports it, or 0. */
    private float displayHdrPeak() {
        try {
            android.view.Display.HdrCapabilities hc = getWindowManager().getDefaultDisplay().getHdrCapabilities();
            if (hc != null && hc.getSupportedHdrTypes().length > 0) return hc.getDesiredMaxLuminance();
        } catch (Throwable ignored) { }
        return 0f;
    }

    // ---------------------------------------------------------------------------------------
    // Tab: Controls
    // ---------------------------------------------------------------------------------------

    private void buildControlsTab() {
        LinearLayout c = card(R.string.card_touch_pad, R.string.card_touch_pad_hint);
        c.addView(segmented(new String[] {
                        getString(R.string.pad_mode_auto), getString(R.string.pad_mode_on), getString(R.string.pad_mode_off) },
                Math.max(0, Math.min(2, prefs.getInt(PREF_PAD_MODE, 0))),
                i -> prefs.edit().putInt(PREF_PAD_MODE, i).apply()));

        LinearLayout m = card(R.string.card_touch_mouse, R.string.card_touch_mouse_hint);
        m.addView(switchRow(getString(R.string.touch_mouse_label), prefs.getBoolean(PREF_TOUCH_MOUSE, true),
                on -> prefs.edit().putBoolean(PREF_TOUCH_MOUSE, on).apply()));
    }

    // ---------------------------------------------------------------------------------------
    // Tab: Advanced (driver, JIT cache, logs, legacy import)
    // ---------------------------------------------------------------------------------------

    private void buildAdvancedTab() {
        LinearLayout dbg = card(R.string.card_debug, R.string.card_debug_hint);
        dbg.addView(switchRow(getString(R.string.debug_mode_label), DebugBundle.isEnabled(this),
                on -> prefs.edit().putBoolean(DebugBundle.PREF_DEBUG, on).apply()));
        dbg.addView(buttonRow(button(getString(R.string.btn_export_bundle), true, v -> {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/zip");
            i.putExtra(Intent.EXTRA_TITLE, "bg3-debug-"
                    + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new java.util.Date()) + ".zip");
            try {
                startActivityForResult(i, REQ_EXPORT_BUNDLE);
            } catch (Exception e) {
                setStatus(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage())));
            }
        })));

        LinearLayout d = card(R.string.card_driver, R.string.card_driver_hint);
        final String[] modes = customDrivers.hasBundledTurnip()
                ? new String[] { "auto", "turnip", "system", "custom" }
                : new String[] { "auto", "system", "custom" };
        String[] labels = new String[modes.length];
        int sel = 0;
        for (int i = 0; i < modes.length; i++) {
            labels[i] = driverLabel(modes[i]);
            if (modes[i].equals(customDrivers.getMode())) sel = i;
        }
        d.addView(segmented(labels, sel, i -> customDrivers.setMode(modes[i])));
        if (customDrivers.hasInstalled()) {
            d.addView(note(getString(R.string.drv_installed, customDrivers.getName()), C_MUTED));
        }
        d.addView(buttonRow(
                button(getString(R.string.btn_import_driver), false, v -> pickCustomDriver()),
                customDrivers.hasInstalled()
                        ? button(getString(R.string.btn_remove_driver, customDrivers.getName()), false, v -> {
                            customDrivers.remove();
                            setStatus(getString(R.string.drv_removed));
                            rebuildTab();
                        })
                        : null));

        LinearLayout j = card(R.string.card_jit, R.string.card_jit_hint);
        long cacheBytes = dirSize(jitCacheDir(this));
        String cacheStr = cacheBytes == 0 ? getString(R.string.status_jit_cache_empty)
                : String.format(Locale.US, "%.1f MB", cacheBytes / (1024.0 * 1024.0));
        j.addView(buttonRow(button(getString(R.string.btn_clear_jit_cache, cacheStr), false, v -> {
            deleteRecursive(jitCacheDir(this));
            setStatus(getString(R.string.status_jit_cache_cleared));
            rebuildTab();
        })));

        LinearLayout lg = card(R.string.card_logs, R.string.card_logs_hint);
        lg.addView(buttonRow(
                button(getString(R.string.btn_copy_log), false, v -> copyDiagnosticLog()),
                button(getString(R.string.btn_export_log), false, v -> exportDiagnosticLog())));

        LinearLayout imp = card(R.string.card_legacy_import, R.string.card_legacy_import_hint);
        imp.addView(buttonRow(
                button(getString(R.string.btn_import_folder), false, v -> {
                    if (busy) return;
                    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_COPY_FOLDER);
                }),
                button(getString(R.string.btn_import_pack), false, v -> {
                    if (busy) return;
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, REQ_ZIP);
                })));
        imp.addView(note(getString(R.string.legacy_target, GameLocation.legacyDir(this).getAbsolutePath()), C_MUTED));
    }

    private String driverLabel(String mode) {
        switch (mode) {
            case "system": return getString(R.string.drv_mode_system);
            case "turnip": return getString(R.string.drv_mode_turnip);
            case "custom": return customDrivers.hasInstalled()
                    ? getString(R.string.drv_mode_custom, customDrivers.getName())
                    : getString(R.string.drv_mode_custom_none);
            default: return getString(R.string.drv_mode_auto);
        }
    }

    // ---------------------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------------------

    private void refreshState() {
        File gd = gameDir(this);
        boolean ready = GameLocation.isGameRoot(gd);
        boolean external = GameLocation.isExternal(this);
        boolean permOk = !external || GameLocation.hasStorageAccess(this);

        playBtn.setEnabled(ready && !busy);
        playBtn.setAlpha(ready && !busy ? 1f : 0.4f);

        if (ready) {
            heroState.setText(getString(R.string.hero_ready));
            heroState.setTextColor(C_OK);
        } else if (external && !permOk) {
            heroState.setText(getString(R.string.hero_need_perm));
            heroState.setTextColor(C_WARN);
        } else {
            heroState.setText(getString(R.string.hero_no_game));
            heroState.setTextColor(C_WARN);
        }
        heroPath.setText(gd.getAbsolutePath());
        if (ready) {
            String cur = LanguageManager.current(gd);
            boolean ok = LanguageManager.isInstalled(gd, cur);
            heroLang.setText(getString(R.string.hero_language, LanguageManager.displayName(cur)) + (ok ? "" : "  ⚠"));
            heroLang.setTextColor(ok ? C_TEXT : C_ERR);
            heroLang.setVisibility(View.VISIBLE);
            heroSize.setVisibility(View.VISIBLE);
            heroSize.setText(getString(R.string.hero_scanning));
            final File data = new File(gd, "Data");
            new Thread(() -> {
                long[] sz = { 0 };
                int paks = countPaksAndSize(data, sz);
                runOnUiThread(() -> heroSize.setText(getString(R.string.status_data_found, paks, sz[0] / 1e9)));
            }, "size-scan").start();
        } else {
            heroLang.setVisibility(View.GONE);
            heroSize.setVisibility(View.GONE);
        }
        if (!busy && TextUtils.isEmpty(statusView.getText())) {
            statusView.setText(ready ? getString(R.string.status_ready) : getString(R.string.status_no_data));
        }
        rebuildTab();
    }

    private void setStatus(String s) {
        statusView.setText(s);
    }

    // ---------------------------------------------------------------------------------------
    // Actions: game folder
    // ---------------------------------------------------------------------------------------

    /** Runs the action now if we can read external storage, otherwise asks for the permission first. */
    private void withStorage(Runnable action) {
        if (busy) return;
        if (GameLocation.hasStorageAccess(this)) {
            action.run();
            return;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.perm_title)
                .setMessage(R.string.perm_explain)
                .setPositiveButton(R.string.btn_grant_perm, (dlg, w) -> {
                    afterPermission = action;
                    GameLocation.requestStorageAccess(this, REQ_PERMISSION);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void pickGameFolder() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER);
        } catch (Exception e) {
            setStatus(String.valueOf(e.getMessage()));
        }
    }

    private void useFolder(File picked) {
        File root = GameLocation.findGameRoot(picked);
        if (root == null) {
            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(R.string.folder_invalid_title)
                    .setMessage(getString(R.string.folder_invalid, picked.getAbsolutePath()))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return;
        }
        GameLocation.savePath(this, root);
        setStatus(getString(R.string.folder_set, root.getAbsolutePath()));
        refreshState();
    }

    private void autoDetect() {
        setStatus(getString(R.string.auto_detect_running));
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        new Thread(() -> {
            List<File> hits = GameLocation.autoDetect(this);
            runOnUiThread(() -> {
                progressBar.setVisibility(View.GONE);
                if (hits.isEmpty()) {
                    setStatus(getString(R.string.auto_detect_none));
                } else if (hits.size() == 1) {
                    useFolder(hits.get(0));
                } else {
                    String[] items = new String[hits.size()];
                    for (int i = 0; i < items.length; i++) items[i] = hits.get(i).getAbsolutePath();
                    new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle(R.string.auto_detect_pick)
                            .setItems(items, (d, w) -> useFolder(hits.get(w)))
                            .show();
                }
            });
        }, "auto-detect").start();
    }

    private void typePath() {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.setSingleLine(true);
        String cur = GameLocation.savedPath(this);
        et.setText(cur.isEmpty() ? "/storage/emulated/0/Games/BG3" : cur);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(et);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.btn_type_path)
                .setMessage(R.string.type_path_hint)
                .setView(wrap)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String p = et.getText().toString().trim();
                    if (!p.isEmpty()) useFolder(new File(p));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------------------------------
    // Actions: language & backups
    // ---------------------------------------------------------------------------------------

    private void showLanguageDialog() {
        final File gd = gameDir(this);
        if (!GameLocation.isGameRoot(gd)) return;
        final List<LanguageManager.Language> langs = LanguageManager.list(gd);
        final String cur = LanguageManager.current(gd);
        String[] items = new String[langs.size()];
        int checked = -1;
        for (int i = 0; i < items.length; i++) {
            LanguageManager.Language l = langs.get(i);
            items[i] = l.displayName + (l.installed ? "" : "  — " + getString(R.string.lang_not_installed));
            if (l.id.equals(cur)) checked = i;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.btn_change_language)
                .setSingleChoiceItems(items, checked, (dlg, which) -> {
                    dlg.dismiss();
                    LanguageManager.Language l = langs.get(which);
                    if (l.id.equals(cur)) return;
                    if (!l.installed) {
                        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle(getString(R.string.lang_missing_title, l.displayName))
                                .setMessage(getString(R.string.lang_missing_body, l.id))
                                .setPositiveButton(android.R.string.ok, null)
                                .show();
                        return;
                    }
                    applyLanguage(gd, l);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void applyLanguage(File gd, LanguageManager.Language l) {
        try {
            LanguageManager.setLanguage(gd, l.id);
            setStatus(getString(R.string.lang_changed, l.displayName));
        } catch (Exception e) {
            setStatus(getString(R.string.lang_change_failed, String.valueOf(e.getMessage())));
        }
        refreshState();
    }

    private void confirmRestore() {
        final File gd = gameDir(this);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.btn_restore_originals)
                .setMessage(R.string.restore_confirm)
                .setPositiveButton(R.string.btn_restore, (d, w) -> {
                    try {
                        int n = GameFileBackup.restoreAll(gd);
                        setStatus(getString(R.string.restore_done, n));
                    } catch (Exception e) {
                        setStatus(getString(R.string.restore_failed, String.valueOf(e.getMessage())));
                    }
                    refreshState();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------------------------------
    // Actions: launch
    // ---------------------------------------------------------------------------------------

    private void launchGame() {
        final File gd = gameDir(this);
        if (!GameLocation.isGameRoot(gd)) {
            if (GameLocation.isExternal(this) && !GameLocation.hasStorageAccess(this)) {
                withStorage(this::refreshState);
            }
            return;
        }
        String cur = LanguageManager.current(gd);
        if (!LanguageManager.isInstalled(gd, cur)) {
            AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(R.string.launch_lang_missing_title)
                    .setMessage(getString(R.string.launch_lang_missing_body, cur))
                    .setNeutralButton(R.string.btn_play_anyway, (d, w) -> startGameActivity())
                    .setNegativeButton(android.R.string.cancel, null);
            if (LanguageManager.isInstalled(gd, "English")) {
                b.setPositiveButton(R.string.btn_switch_to_english, (d, w) -> {
                    applyLanguage(gd, new LanguageManager.Language("English", "English", true));
                    startGameActivity();
                });
            }
            b.show();
            return;
        }
        startGameActivity();
    }

    private void startGameActivity() {
        startActivity(new Intent(this, Bg3Activity.class));
    }

    // ---------------------------------------------------------------------------------------
    // Actions: driver, logs
    // ---------------------------------------------------------------------------------------

    private void pickCustomDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_DRIVER);
        } catch (Exception e) {
            setStatus(getString(R.string.drv_err_read, String.valueOf(e.getMessage())));
        }
    }

    private String buildDiagnosticHeader() {
        String abi = android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "?";
        String customInfo = customDrivers.hasInstalled()
                ? (customDrivers.getName() + " (" + customDrivers.getPath() + ")")
                : "none";
        String lastNative = readSmallFile(new File(userDir(this), "vk_driver_last.txt"), "(not started yet)").trim();
        String crash = readSmallFile(new File(userDir(this), "last_crash.log"), "").trim();
        int resMode = prefs.getInt(PREF_RES_MODE, 0);
        String resStr = resMode == 2 ? "1080p" : (resMode == 1 ? "900p" : "720p");
        int aspectMode = prefs.getInt(PREF_ASPECT_MODE, 0);
        String aspectStr = aspectMode == 1 ? "16:9 Stretch" : (aspectMode == 2 ? "16:9 Fit" : "Native Screen");
        int preset = prefs.getInt(PREF_PERF_PRESET, SaveManager.PRESET_PERF_60);
        String presetStr = preset == SaveManager.PRESET_NATIVE_NO_FSR ? "Native (No FSR)"
                : (preset == SaveManager.PRESET_BALANCED ? "Balanced"
                : (preset == SaveManager.PRESET_CUSTOM ? "Custom" : "60 FPS Perf"));
        File gd = gameDir(this);
        String lang = GameLocation.isGameRoot(gd) ? LanguageManager.current(gd) : "-";
        StringBuilder sb = new StringBuilder();
        sb.append("=== BG3 Android Diagnostics ===\n");
        sb.append("App: ").append(BuildConfig.VERSION_NAME)
                .append(" (versionCode=").append(BuildConfig.VERSION_CODE)
                .append(", mode=").append(BuildConfig.LAZY_JIT ? "Lazy JIT" : "AOT + Lazy JIT").append(")\n");
        sb.append("Device: ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
                .append(" (Android ").append(android.os.Build.VERSION.RELEASE)
                .append(", SDK ").append(android.os.Build.VERSION.SDK_INT)
                .append(", ABI ").append(abi).append(")\n");
        boolean swapRb = prefs.getBoolean(PREF_SWAP_RB, false);
        boolean touchMouse = prefs.getBoolean(PREF_TOUCH_MOUSE, true);
        sb.append("Settings: res=").append(resStr).append(" | aspect=").append(aspectStr)
                .append(" | preset=").append(presetStr)
                .append(" | swap_rb=").append(swapRb ? "on" : "off")
                .append(" | hdr_meta=").append(new String[] {"auto", "game", "off"}[Math.max(0, Math.min(2, prefs.getInt(PREF_HDR_META, 0)))])
                .append(" | fast_shadows=off")
                .append(" | touch_mouse=").append(touchMouse ? "on" : "off")
                .append(" | debug=").append(DebugBundle.isEnabled(this) ? "on" : "off").append('\n');
        sb.append("Game: ").append(GameLocation.isExternal(this) ? "in-place" : "app-storage")
                .append(" | language=").append(lang)
                .append(" (pak ").append(GameLocation.isGameRoot(gd) && LanguageManager.isInstalled(gd, lang) ? "found" : "MISSING")
                .append(") | backups=").append(GameLocation.isGameRoot(gd) ? GameFileBackup.list(gd).size() : 0).append('\n');
        sb.append("Vulkan Driver Config: ").append(customDrivers.getMode()).append(" | Custom: ").append(customInfo).append('\n');
        sb.append("Vulkan Driver Last Active: ").append(lastNative).append('\n');
        if (!crash.isEmpty()) sb.append("Last Crash: ").append(crash).append('\n');
        sb.append("===============================\n");
        return sb.toString();
    }

    private void copyDiagnosticLog() {
        String header = buildDiagnosticHeader();
        String body = LogExporter.readFilteredTail(new File(userDir(this), "runtime.log"), 100);
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("BG3 Android log", header + body));
        }
        setStatus(getString(R.string.status_log_copied));
    }

    private void exportDiagnosticLog() {
        Intent i = LogExporter.createExportIntent("bg3");
        try {
            startActivityForResult(i, REQ_EXPORT_LOG);
        } catch (Exception e) {
            setStatus(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage())));
        }
    }

    // ---------------------------------------------------------------------------------------
    // Results
    // ---------------------------------------------------------------------------------------

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSION) onPermissionResult();
    }

    private void onPermissionResult() {
        Runnable r = afterPermission;
        afterPermission = null;
        if (GameLocation.hasStorageAccess(this)) {
            setStatus(getString(R.string.perm_granted));
            if (r != null) r.run();
        } else {
            setStatus(getString(R.string.perm_denied));
        }
        refreshState();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PERMISSION) {
            onPermissionResult();
            return;
        }
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        switch (req) {
            case REQ_FOLDER: {
                File f = GameLocation.treeUriToFile(uri);
                if (f == null) setStatus(getString(R.string.folder_not_local));
                else useFolder(f);
                return;
            }
            case REQ_EXPORT_LOG: {
                final String hdr = buildDiagnosticHeader();
                final File udir = userDir(this);
                setStatus(getString(R.string.status_log_exporting));
                new Thread(() -> {
                    try {
                        String content = LogExporter.buildFullExport(hdr, udir, "runtime.log");
                        long n = LogExporter.writeToUri(getContentResolver(), uri, content);
                        runOnUiThread(() -> setStatus(getString(R.string.status_log_exported, Math.max(1L, (n + 1023L) / 1024L))));
                    } catch (Exception e) {
                        runOnUiThread(() -> setStatus(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage()))));
                    }
                }, "log-export").start();
                return;
            }
            case REQ_EXPORT_BUNDLE: {
                final String hdr = buildDiagnosticHeader();
                setStatus(getString(R.string.status_log_exporting));
                progressBar.setVisibility(View.VISIBLE);
                progressBar.setIndeterminate(true);
                new Thread(() -> {
                    String msg;
                    try {
                        long n = DebugBundle.export(this, getContentResolver(), uri, hdr);
                        msg = getString(R.string.bundle_exported, Math.max(1L, (n + 1023L) / 1024L));
                    } catch (Exception e) {
                        msg = getString(R.string.status_log_export_failed, String.valueOf(e.getMessage()));
                    }
                    final String m = msg;
                    runOnUiThread(() -> {
                        progressBar.setVisibility(View.GONE);
                        setStatus(m);
                    });
                }, "bundle-export").start();
                return;
            }
            case REQ_DRIVER:
                setStatus(getString(R.string.drv_importing));
                new Thread(() -> {
                    CustomDriverManager.Result r = customDrivers.importUri(uri);
                    runOnUiThread(() -> {
                        setStatus(r.message);
                        rebuildTab();
                    });
                }, "drv-import").start();
                return;
            case REQ_IMPORT_SAVE:
                setStatus(getString(R.string.save_importing));
                new Thread(() -> {
                    String msg = SaveManager.importSaveUri(this, uri);
                    runOnUiThread(() -> setStatus(msg));
                }, "save-import").start();
                return;
            case REQ_EXPORT_SAVE:
                setStatus(getString(R.string.save_exporting));
                new Thread(() -> {
                    String msg = SaveManager.exportSavesToUri(this, uri);
                    runOnUiThread(() -> setStatus(msg));
                }, "save-export").start();
                return;
            case REQ_COPY_FOLDER:
                startLegacyImport(uri, false);
                return;
            case REQ_ZIP:
                startLegacyImport(uri, true);
                return;
            default:
        }
    }

    private void checkAutoObbUnpack() {
        if (hasGameData(this) || busy) return;
        File[] list = obbDir(this).listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isFile() && (f.getName().endsWith(".zip") || f.getName().endsWith(".obb"))) {
                startLegacyImport(Uri.fromFile(f), true);
                break;
            }
        }
    }

    /** Old behaviour: copy/extract the game into the app's own storage. */
    private void startLegacyImport(Uri uri, boolean zip) {
        busy = true;
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        refreshState();
        final File dst = GameLocation.legacyDir(this);
        new Thread(() -> {
            GameImporter.ProgressCb cb = (text, permille) -> runOnUiThread(() -> {
                setStatus(text);
                if (permille >= 0) {
                    progressBar.setIndeterminate(false);
                    progressBar.setProgress(permille);
                }
            });
            String msg = zip ? GameImporter.importZip(this, uri, dst, cb)
                    : GameImporter.importFolder(this, uri, dst, cb);
            runOnUiThread(() -> {
                busy = false;
                progressBar.setVisibility(View.GONE);
                if (GameLocation.isGameRoot(dst)) GameLocation.savePath(this, null);
                if (msg != null) setStatus(msg);
                refreshState();
            });
        }, "legacy-import").start();
    }

    // ---------------------------------------------------------------------------------------
    // UI helpers
    // ---------------------------------------------------------------------------------------

    private interface IntCb { void on(int i); }

    private interface BoolCb { void on(boolean b); }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable round(int color, int radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private TextView note(String s, int color) {
        TextView t = text(s, 12, color);
        t.setPadding(0, dp(2), 0, dp(8));
        return t;
    }

    /** Adds a card to the current tab and returns its body container. */
    private LinearLayout card(int titleRes, int hintRes) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(12));
        c.setBackground(round(C_CARD, 14, C_CARD_STROKE));
        LinearLayout.LayoutParams lp = matchWrap();
        lp.bottomMargin = dp(10);
        tabContent.addView(c, lp);

        TextView t = text(getString(titleRes), 16, C_GOLD);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        c.addView(t);
        if (hintRes != 0) {
            TextView h = text(getString(hintRes), 12, C_MUTED);
            h.setPadding(0, dp(2), 0, dp(10));
            c.addView(h);
        }
        return c;
    }

    private View kv(String key, String value, int valueColor) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, 0, 0, dp(6));
        TextView k = text(key, 14, C_MUTED);
        row.addView(k);
        TextView v = text("  " + value, 14, valueColor);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(v);
        return row;
    }

    private TextView button(String label, boolean primary, View.OnClickListener l) {
        TextView b = text(label, 14, primary ? 0xFF1A1206 : C_TEXT);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setBackground(primary ? round(C_GOLD, 10, 0) : round(C_CHIP, 10, 0xFF3A3546));
        b.setOnClickListener(l);
        return b;
    }

    /** A wrapping row of buttons (null entries are skipped). */
    private View buttonRow(TextView... buttons) {
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(2), 0, dp(4));
        for (TextView b : buttons) {
            if (b == null) continue;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            row.addView(b, lp);
        }
        hs.addView(row);
        return hs;
    }

    private View segmented(String[] labels, int selected, IntCb cb) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(3), dp(3), dp(3), dp(3));
        row.setBackground(round(0xFF121017, 12, 0xFF2E2A38));
        final TextView[] items = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView t = text(labels[i], 13, C_MUTED);
            t.setGravity(Gravity.CENTER);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setPadding(dp(6), dp(10), dp(6), dp(10));
            t.setMaxLines(2);
            items[i] = t;
            t.setOnClickListener(v -> {
                for (int k = 0; k < items.length; k++) styleSegment(items[k], k == idx);
                cb.on(idx);
            });
            styleSegment(t, i == selected);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        }
        LinearLayout.LayoutParams lp = matchWrap();
        lp.bottomMargin = dp(4);
        row.setLayoutParams(lp);
        return row;
    }

    private void styleSegment(TextView t, boolean sel) {
        t.setTextColor(sel ? 0xFF1A1206 : C_MUTED);
        t.setBackground(sel ? round(C_GOLD, 9, 0) : null);
    }

    private View switchRow(String label, boolean on, BoolCb cb) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = text(label, 14, C_TEXT);
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(on);
        sw.setOnCheckedChangeListener((b, checked) -> cb.on(checked));
        row.addView(sw);
        row.setOnClickListener(v -> sw.toggle());
        return row;
    }

    // ---------------------------------------------------------------------------------------
    // File helpers
    // ---------------------------------------------------------------------------------------

    private static int countPaksAndSize(File dir, long[] bytesOut) {
        if (dir == null || !dir.isDirectory()) return 0;
        int n = 0;
        File[] list = dir.listFiles();
        if (list == null) return 0;
        for (File f : list) {
            if (f.isDirectory()) {
                n += countPaksAndSize(f, bytesOut);
            } else {
                bytesOut[0] += f.length();
                if (f.getName().endsWith(".pak")) n++;
            }
        }
        return n;
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long s = 0;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) s += dirSize(c);
        return s;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] list = f.listFiles();
            if (list != null) for (File c : list) deleteRecursive(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String readSmallFile(File f, String fallback) {
        if (!f.isFile()) return fallback;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 4096L)];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8) : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }
}
