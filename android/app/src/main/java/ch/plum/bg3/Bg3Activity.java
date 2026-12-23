package ch.plum.bg3;

import java.io.File;
import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

public class Bg3Activity extends Activity implements SurfaceHolder.Callback {
    static {
        System.loadLibrary("bg3port");
    }

    static native void nativeStart(String gameDir, String userDir, int maxW, int maxH, Surface surface);
    static native void nativeSetEnv(String key, String value);
    static native void nativeSurfaceChanged(Surface surface, int w, int h);
    static native void nativeSurfaceDestroyed();
    static native void nativeStop();
    /** 1 = the game outputs HDR, 0 = SDR, -1 = no swapchain yet. */
    static native int nativeHdrOutput();
    static native void nativeControllerButton(int button, boolean down);
    static native void nativeControllerAxis(int axis, int value16);
    static native void nativeMouseEvent(int x, int y, int button, boolean down, boolean isMotion);
    static native void nativeKeyEvent(int scancode, int keycode, boolean down);
    static native void nativeTrimMemory(int level);

    private SurfaceView surfaceView;
    private PadView padView;
    private int maxW = 1280;
    private int maxH = 720;
    private float targetRefreshHz = 60f;
    private boolean started = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        writeJavaCrashes(getApplicationContext());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        hideSystemUi();

        SharedPreferences prefs = getSharedPreferences(Launcher.PREFS, MODE_PRIVATE);
        CustomDriverManager drvMgr = new CustomDriverManager(this, prefs);
        String drvMode = drvMgr.getMode();
        nativeSetEnv("BG3_VK_DRIVER", drvMode);
        nativeSetEnv("BG3_CACHE_DIR", getCacheDir().getAbsolutePath());
        nativeSetEnv("BG3_USER_DIR", Launcher.userDir(this).getAbsolutePath());
        boolean debug = DebugBundle.isEnabled(this);
        nativeSetEnv("BG3_DEBUG", debug ? "1" : "0");
        if (debug) {
            DebugBundle.startLogcatCapture(this);
            File[] oldSpv = new File(Launcher.userDir(this), "debug_shaders").listFiles();
            if (oldSpv != null) for (File f : oldSpv) //noinspection ResultOfMethodCallIgnored
                f.delete();
        }
        int hdrMeta = prefs.getInt(Launcher.PREF_HDR_META, 0);
        nativeSetEnv("BG3_HDR_META", hdrMeta == 1 ? "game" : hdrMeta == 2 ? "off" : "auto");
        // Auto mode also fixes the HDR calibration screen (bright background limited to a box
        // around the logo so OLED brightness limiting does not falsify the result).
        nativeSetEnv("BG3_HDR_CALIB_FIX", hdrMeta == 0 ? "1" : "0");
        float hdrMax = 0f, hdrMin = 0f;
        try {
            android.view.Display.HdrCapabilities hc = getWindowManager().getDefaultDisplay().getHdrCapabilities();
            if (hc != null) {
                hdrMax = hc.getDesiredMaxLuminance();
                hdrMin = hc.getDesiredMinLuminance();
            }
        } catch (Throwable ignored) { }
        // Ask Android to show this window in HDR mode with the full HDR headroom. Without it some
        // devices keep the panel at SDR brightness and tone-map PQ content down to it, so every
        // highlight above SDR white looks the same (HDR calibration emblem vanishes at once).
        if (hdrMeta != 2 && hdrMax > 0f) {
            try {
                getWindow().setColorMode(android.content.pm.ActivityInfo.COLOR_MODE_HDR);
                if (Build.VERSION.SDK_INT >= 35) {
                    getWindow().setDesiredHdrHeadroom(10000f);
                }
                android.util.Log.i("BG3PORT", "HDR window: colorMode=HDR peak=" + hdrMax + " nits");
            } catch (Throwable t) {
                android.util.Log.w("BG3PORT", "HDR window request failed: " + t);
            }
        }
        nativeSetEnv("BG3_DISPLAY_MAX_NITS", hdrMax > 0f ? Float.toString(hdrMax) : "");
        nativeSetEnv("BG3_DISPLAY_MIN_NITS", hdrMin > 0f ? Float.toString(hdrMin) : "");
        if ("custom".equals(drvMode) && drvMgr.hasInstalled()) {
            nativeSetEnv("BG3_VK_DRIVER_DIR", drvMgr.getDir());
            nativeSetEnv("BG3_VK_DRIVER_LIB", drvMgr.getLib());
            nativeSetEnv("BG3_VK_DRIVER_NAME", drvMgr.getName());
        } else {
            nativeSetEnv("BG3_VK_DRIVER_DIR", "");
            nativeSetEnv("BG3_VK_DRIVER_LIB", "");
            nativeSetEnv("BG3_VK_DRIVER_NAME", "");
        }
        int preset = prefs.getInt(Launcher.PREF_PERF_PRESET, SaveManager.PRESET_PERF_60);
        int mode = prefs.getInt(Launcher.PREF_RES_MODE, 0);
        int aspectMode = prefs.getInt(Launcher.PREF_ASPECT_MODE, 0); // 0=native, 1=stretch 16:9, 2=fit 16:9
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int dispW = Math.max(dm.widthPixels, dm.heightPixels);
        int dispH = Math.max(1, Math.min(dm.widthPixels, dm.heightPixels));
        if (mode == 2) { maxH = 1080; }
        else if (mode == 1) { maxH = 900; }
        else { maxH = 720; }
        if (aspectMode == 0) {
            // Native screen aspect ratio (no black bars, no stretching; clamped safely to [5:4..21:9] & mult of 16)
            float ratio = Math.max(1.25f, Math.min(2.40f, (float) dispW / (float) dispH));
            maxW = Math.max(640, ((Math.round(maxH * ratio) + 8) / 16) * 16);
        } else {
            maxW = (mode == 2) ? 1920 : (mode == 1 ? 1600 : 1280);
        }

        SaveManager.cleanStaleLevelCache(this);
        SaveManager.applyPerformancePreset(this, preset, maxW, maxH);
        nativeSetEnv("BG3_PRESENT_MODE", "fifo");
        nativeSetEnv("BG3_CVRS", "0");
        nativeSetEnv("BG3_FAST_DITHER", "0");
        // Reusing a distant cascade with a new camera projection causes shimmer (#9).
        nativeSetEnv("BG3_SHAD", "0");
        nativeSetEnv("BG3_FPS_CAP", preset == SaveManager.PRESET_CUSTOM ? "0" : "60");
        nativeSetEnv("BG3_STEAMDECK", preset == SaveManager.PRESET_CUSTOM ? "1" : "0");
        nativeSetEnv("BG3_SWAP_RB", prefs.getBoolean(Launcher.PREF_SWAP_RB, false) ? "1" : "0");
        int padMode = prefs.getInt(Launcher.PREF_PAD_MODE, 0);
        boolean hwPad = hasPhysicalGamepad();
        targetRefreshHz = (preset == SaveManager.PRESET_CUSTOM) ? 120f : 60f;
        requestTargetRefreshRate(targetRefreshHz);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        // The game draws into the SurfaceView's own layer; the window's headroom does not cover it.
        if (hdrMeta != 2 && Build.VERSION.SDK_INT >= 35) surfaceView.setDesiredHdrHeadroom(10000f);
        surfaceView.getHolder().setFixedSize(maxW, maxH);
        surfaceView.getHolder().addCallback(this);
        surfaceView.setOnTouchListener((v, ev) -> handleTouchMouse(v, ev));
        FrameLayout.LayoutParams svLp;
        if (aspectMode == 2) {
            // 16:9 Fit (Letterbox / Pillarbox without distortion)
            float targetRatio = 16.0f / 9.0f;
            float dispRatio = (float) dispW / (float) dispH;
            int fitW = dispW;
            int fitH = dispH;
            if (dispRatio > targetRatio) {
                fitW = Math.round(dispH * targetRatio);
            } else {
                fitH = Math.round(dispW / targetRatio);
            }
            svLp = new FrameLayout.LayoutParams(fitW, fitH, Gravity.CENTER);
        } else {
            svLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        boolean hdrView = hdrMeta == 0 && hdrMax > 0f && Build.VERSION.SDK_INT >= 34
                && SaveManager.gameUsedHdr(this);
        if (hdrView && SaveManager.hdrWindowCrashed(this)) {
            android.util.Log.w("BG3PORT", "[HDR] window output crashed last time, using the SurfaceView");
            hdrView = false;
        }
        if (hdrView) {
            try {
                addHdrView(root, svLp);
            } catch (RuntimeException e) {
                android.util.Log.w("BG3PORT", "[HDR] window output unavailable: " + e);
                hdrView = false;
            }
        }
        if (!hdrView) root.addView(surfaceView, svLp);

        padView = new PadView(this);
        padView.setPadMode(padMode);
        if (padMode == 0 && hwPad) {
            padView.hideForHardwarePad();
        }
        root.addView(padView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    /** Keeps the stack trace of a Java crash in the user folder, which the debug package includes. */
    private static void writeJavaCrashes(android.content.Context ctx) {
        final Thread.UncaughtExceptionHandler next = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try (java.io.PrintWriter w = new java.io.PrintWriter(
                    new File(Launcher.userDir(ctx), "crash_java.log"), "UTF-8")) {
                w.println(new java.util.Date() + " thread " + t.getName());
                e.printStackTrace(w);
            } catch (Exception ignored) { }
            if (next != null) next.uncaughtException(t, e);
        });
    }

    /** HDR output through the window; falls back to the SurfaceView if a frame cannot be shown. */
    @android.annotation.TargetApi(34)
    private void addHdrView(FrameLayout root, FrameLayout.LayoutParams lp) {
        final HdrGameView[] view = new HdrGameView[1];
        view[0] = new HdrGameView(this, maxW, maxH, new HdrGameView.Listener() {
            @Override public void onGameSurface(Surface s) { gameSurface(s); }
            @Override public void onGameSurfaceDestroyed() { nativeSurfaceDestroyed(); }
            @Override public void onHdrViewFailed(Throwable t) {
                root.removeView(view[0]);
                root.addView(surfaceView, 0, lp);
            }
        });
        view[0].setOnTouchListener((v, ev) -> handleTouchMouse(v, ev));
        root.addView(view[0], 0, lp);
    }

    private static boolean hasPhysicalGamepad() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice dev = InputDevice.getDevice(id);
            if (dev == null) continue;
            int src = dev.getSources();
            if ((src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                return true;
            }
        }
        return false;
    }

    private void requestTargetRefreshRate(float targetHz) {
        try {
            Display disp = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    ? getDisplay()
                    : getWindowManager().getDefaultDisplay();
            if (disp == null) return;
            Display.Mode best = null;
            float bestDiff = Float.MAX_VALUE;
            for (Display.Mode m : disp.getSupportedModes()) {
                float diff = Math.abs(m.getRefreshRate() - targetHz);
                if (best == null || diff < bestDiff) {
                    best = m;
                    bestDiff = diff;
                }
            }
            if (best != null) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.preferredDisplayModeId = best.getModeId();
                getWindow().setAttributes(lp);
            }
        } catch (Throwable ignored) {}
    }

    private void applySurfaceFrameRate(Surface surf) {
        if (surf == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surf.setFrameRate(targetRefreshHz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                        Surface.CHANGE_FRAME_RATE_ALWAYS);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                surf.setFrameRate(targetRefreshHz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            }
        } catch (Throwable ignored) {}
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        requestTargetRefreshRate(targetRefreshHz);
        hdrHandler.removeCallbacks(hdrMonitor);
        if (Build.VERSION.SDK_INT >= 34 || DebugBundle.isEnabled(this)) hdrHandler.post(hdrMonitor);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        holder.setFixedSize(maxW, maxH);
        applySurfaceFrameRate(holder.getSurface());
        gameSurface(holder.getSurface());
    }

    private void gameSurface(Surface surface) {
        if (!started) {
            started = true;
            nativeStart(Launcher.gameDir(this).getAbsolutePath(),
                    Launcher.userDir(this).getAbsolutePath(),
                    maxW, maxH, surface);
        } else {
            nativeSurfaceChanged(surface, maxW, maxH);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        nativeSurfaceChanged(holder.getSurface(), width, height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        nativeSurfaceDestroyed();
    }

    @Override
    protected void onDestroy() {
        nativeStop();
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (started) {
            nativeTrimMemory(level);
        }
    }

    private boolean handleTouchMouse(View v, MotionEvent ev) {
        if (padView != null && !padView.isTouchMouseEnabled()) {
            return false;
        }
        int vw = Math.max(1, v.getWidth());
        int vh = Math.max(1, v.getHeight());
        int mx = Math.round(ev.getX() * maxW / vw);
        int my = Math.round(ev.getY() * maxH / vh);
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            nativeMouseEvent(mx, my, 1, true, true);
            nativeMouseEvent(mx, my, 1, true, false);
            return true;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN && ev.getPointerCount() == 2) {
            nativeMouseEvent(mx, my, 3, true, false);
            return true;
        } else if (action == MotionEvent.ACTION_MOVE) {
            nativeMouseEvent(mx, my, 1, true, true);
            return true;
        } else if (action == MotionEvent.ACTION_UP) {
            nativeMouseEvent(mx, my, 1, false, false);
            return true;
        } else if (action == MotionEvent.ACTION_POINTER_UP && ev.getPointerCount() == 2) {
            nativeMouseEvent(mx, my, 3, false, false);
            return true;
        }
        return false;
    }

    /* Map Android Gamepad KeyCodes -> SDL2 SDL_GameControllerButton enum */
    private static int mapGamepadButton(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A: return 0;      // SDL_CONTROLLER_BUTTON_A
            case KeyEvent.KEYCODE_BUTTON_B: return 1;      // B
            case KeyEvent.KEYCODE_BUTTON_X: return 2;      // X
            case KeyEvent.KEYCODE_BUTTON_Y: return 3;      // Y
            case KeyEvent.KEYCODE_BUTTON_SELECT: return 4; // BACK
            case KeyEvent.KEYCODE_BUTTON_MODE: return 5;   // GUIDE
            case KeyEvent.KEYCODE_BUTTON_START: return 6;  // START
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 7; // LEFTSTICK
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 8; // RIGHTSTICK
            case KeyEvent.KEYCODE_BUTTON_L1: return 9;     // LEFTSHOULDER
            case KeyEvent.KEYCODE_BUTTON_R1: return 10;    // RIGHTSHOULDER
            case KeyEvent.KEYCODE_DPAD_UP: return 11;      // DPAD_UP
            case KeyEvent.KEYCODE_DPAD_DOWN: return 12;    // DPAD_DOWN
            case KeyEvent.KEYCODE_DPAD_LEFT: return 13;    // DPAD_LEFT
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 14;   // DPAD_RIGHT
            default: return -1;
        }
    }

    private static int axis16(float v) {
        if (Math.abs(v) < 0.08f) return 0;
        return Math.max(-32767, Math.min(32767, Math.round(v * 32767f)));
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int src = event.getSource();
        boolean isPad = (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (src & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
                || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        int btn = mapGamepadButton(event.getKeyCode());
        if (btn >= 0 && (isPad || event.getKeyCode() >= KeyEvent.KEYCODE_BUTTON_A)) {
            if (padView != null) padView.hideForHardwarePad();
            if (event.getRepeatCount() == 0) {
                nativeControllerButton(btn, event.getAction() == KeyEvent.ACTION_DOWN);
            }
            return true;
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_L2) {
            if (padView != null) padView.hideForHardwarePad();
            nativeControllerAxis(4, event.getAction() == KeyEvent.ACTION_DOWN ? 32767 : 0);
            return true;
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_R2) {
            if (padView != null) padView.hideForHardwarePad();
            nativeControllerAxis(5, event.getAction() == KeyEvent.ACTION_DOWN ? 32767 : 0);
            return true;
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_ESCAPE || event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() == 0) {
                nativeKeyEvent(41, 27, event.getAction() == KeyEvent.ACTION_DOWN);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private final boolean[] hatDown = new boolean[4];

    /** Send a d-pad (hat) button only when it changes: every stick movement reports the hat too. */
    private void hatButton(int i, int button, boolean down) {
        if (hatDown[i] == down) return;
        hatDown[i] = down;
        nativeControllerButton(button, down);
    }

    // ---- HDR monitor (debug mode): what the display really does while the game runs ----
    private final android.os.Handler hdrHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private String lastHdrState = "";
    private final Runnable hdrMonitor = new Runnable() {
        @Override public void run() {
            measureHeadroom();
            int hdr = started ? nativeHdrOutput() : -1;
            if (hdr >= 0 && hdr != savedHdrOutput) {
                savedHdrOutput = hdr;
                SaveManager.saveGameUsedHdr(Bg3Activity.this, hdr == 1);
            }
            if (DebugBundle.isEnabled(Bg3Activity.this)) logHdrState();
            hdrHandler.postDelayed(this, 500);
        }
    };

    private int savedHdrOutput = -1;
    private float ratioCandidate = -1f;
    private int ratioSamples = 0;

    /** Saves the HDR/SDR ratio once it has been stable for 6 s, for the launcher's HDR card. */
    private void measureHeadroom() {
        if (Build.VERSION.SDK_INT < 34) return;
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            if (!d.isHdrSdrRatioAvailable()) return;
            float r = d.getHdrSdrRatio();
            if (Math.abs(r - ratioCandidate) > 0.02f) {
                ratioCandidate = r;
                ratioSamples = 0;
            } else if (++ratioSamples == 12) {
                int b = android.provider.Settings.System.getInt(getContentResolver(),
                        android.provider.Settings.System.SCREEN_BRIGHTNESS, -1);
                SaveManager.saveHdrRatio(this, r, b);
            }
        } catch (Throwable ignored) { }
    }

    /** Logs (on change) the live HDR/SDR ratio, brightness setting, auto-brightness and thermal status. */
    private void logHdrState() {
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            StringBuilder sb = new StringBuilder();
            if (Build.VERSION.SDK_INT >= 34) {
                sb.append("ratioAvailable=").append(d.isHdrSdrRatioAvailable());
                if (d.isHdrSdrRatioAvailable()) {
                    sb.append(String.format(java.util.Locale.US, " hdrSdrRatio=%.2f", d.getHdrSdrRatio()));
                }
            } else {
                sb.append("ratioAvailable=n/a");
            }
            android.content.ContentResolver cr = getContentResolver();
            sb.append(" brightness=").append(android.provider.Settings.System.getInt(
                    cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, -1));
            sb.append(" auto=").append(android.provider.Settings.System.getInt(
                    cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, -1));
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                sb.append(" thermal=").append(pm.getCurrentThermalStatus());
                sb.append(" powerSave=").append(pm.isPowerSaveMode());
            }
            String s = sb.toString();
            if (!s.equals(lastHdrState)) {
                lastHdrState = s;
                android.util.Log.i("BG3PORT", "[HDR] display " + s);
            }
        } catch (Throwable t) {
            if (!"error".equals(lastHdrState)) {
                lastHdrState = "error";
                android.util.Log.w("BG3PORT", "[HDR] display state unavailable: " + t);
            }
        }
    }

    @Override
    protected void onPause() {
        hdrHandler.removeCallbacks(hdrMonitor);
        super.onPause();
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if ((ev.getSource() & InputDevice.SOURCE_JOYSTICK) != 0 && ev.getAction() == MotionEvent.ACTION_MOVE) {
            if (padView != null) padView.hideForHardwarePad();
            nativeControllerAxis(0, axis16(ev.getAxisValue(MotionEvent.AXIS_X)));
            nativeControllerAxis(1, axis16(ev.getAxisValue(MotionEvent.AXIS_Y)));
            nativeControllerAxis(2, axis16(ev.getAxisValue(MotionEvent.AXIS_Z)));
            nativeControllerAxis(3, axis16(ev.getAxisValue(MotionEvent.AXIS_RZ)));
            float lt = Math.max(ev.getAxisValue(MotionEvent.AXIS_LTRIGGER), ev.getAxisValue(MotionEvent.AXIS_BRAKE));
            float rt = Math.max(ev.getAxisValue(MotionEvent.AXIS_RTRIGGER), ev.getAxisValue(MotionEvent.AXIS_GAS));
            nativeControllerAxis(4, Math.round(Math.max(0f, Math.min(1f, lt)) * 32767f));
            nativeControllerAxis(5, Math.round(Math.max(0f, Math.min(1f, rt)) * 32767f));
            float hx = ev.getAxisValue(MotionEvent.AXIS_HAT_X);
            float hy = ev.getAxisValue(MotionEvent.AXIS_HAT_Y);
            hatButton(0, 13, hx < -0.5f);
            hatButton(1, 14, hx > 0.5f);
            hatButton(2, 11, hy < -0.5f);
            hatButton(3, 12, hy > 0.5f);
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }
}
