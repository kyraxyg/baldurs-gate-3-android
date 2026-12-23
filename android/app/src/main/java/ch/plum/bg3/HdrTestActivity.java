package ch.plum.bg3;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Rect;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.Gravity;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * HDR test independent of the game and of the Vulkan bridge: boxes at known brightness on 4000-nit
 * patches (the same principle as BG3's calibration), drawn with the system's OpenGL driver. The
 * brightest box that is still visible is the usable HDR peak; tapping it stores it as HDRMaxNits.
 * The modes separate the ways an app can hand HDR to Android:
 *   PQ            HDR10 in a SurfaceView, as the game did before 0.3.14
 *   PQ_HEADROOM   the same, with HDR headroom requested for that layer (API 35)
 *   SCRGB         extended-range linear in a SurfaceView, layer told its brightness range (API 34)
 *   WINDOW        extended-range bitmaps in the normal window, as the game does now
 */
public class HdrTestActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "BG3PORT";
    private static final int[] LEVELS = { 100, 150, 200, 250, 300, 400, 500, 600, 700, 800, 1000, 1500 };
    private static final int COLS = 4, ROWS = 3;
    private static final float BACKGROUND_NITS = 4000f;
    private static final float REFERENCE_WHITE = 203f;

    // EGL extension tokens (not in EGL14)
    private static final int EGL_GL_COLORSPACE = 0x309D;
    private static final int EGL_GL_COLORSPACE_BT2020_PQ = 0x3340;
    private static final int EGL_GL_COLORSPACE_SCRGB_LINEAR = 0x3350;
    private static final int EGL_COLOR_COMPONENT_TYPE = 0x3339;
    private static final int EGL_COLOR_COMPONENT_TYPE_FLOAT = 0x333B;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout labels;
    private TextView status;
    private SurfaceHolder holder;
    private int width, height;
    private enum Mode { PQ, PQ_HEADROOM, SCRGB, WINDOW }
    private Mode mode = Mode.WINDOW; // how the game shows HDR since 0.3.14
    private SurfaceView surfaceView;
    private WindowView windowView;
    private float drawnRatio = 1f;
    private String result = "";

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            updateStatus();
            if (mode == Mode.WINDOW) windowView.invalidate();
            else if (mode == Mode.SCRGB && Math.abs(ratio() - drawnRatio) > 0.02f) draw();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        getWindow().setColorMode(ActivityInfo.COLOR_MODE_HDR);
        FrameLayout root = new FrameLayout(this);
        if (Build.VERSION.SDK_INT >= 35) getWindow().setDesiredHdrHeadroom(10000f);
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView);
        windowView = new WindowView(this);
        root.addView(windowView);
        labels = new FrameLayout(this);
        root.addView(labels);
        status = new TextView(this);
        status.setTextColor(Color.LTGRAY);
        status.setTextSize(13);
        status.setPadding(24, 12, 24, 0);
        root.addView(status, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        setContentView(root);
    }

    @Override protected void onResume() { super.onResume(); handler.post(tick); }

    @Override protected void onPause() { handler.removeCallbacks(tick); super.onPause(); }

    @Override public void surfaceCreated(SurfaceHolder h) { }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int w, int hgt) {
        holder = h;
        width = w;
        height = hgt;
        layoutLabels();
        draw();
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) { holder = null; }

    private int patch() { return Math.round(height * 0.15f); }
    private int cx(int i) { return width * (2 * (i % COLS) + 1) / (2 * COLS); }
    private int cy(int i) { return Math.round(height * (0.24f + 0.25f * (i / COLS))); }

    private void layoutLabels() {
        labels.removeAllViews();
        int s = patch();
        for (int i = 0; i < LEVELS.length; i++) {
            final int nits = LEVELS[i];
            TextView t = new TextView(this);
            t.setText(String.valueOf(nits));
            t.setTextColor(Color.GRAY);
            t.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
            t.setFocusable(true);
            t.setOnClickListener(v -> choose(nits));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(s * 2, Math.round(s * 1.5f));
            lp.leftMargin = cx(i) - s;
            lp.topMargin = cy(i) - s / 2;
            labels.addView(t, lp);
        }
        TextView next = new TextView(this);
        next.setText(R.string.hdr_test_switch);
        next.setTextColor(Color.LTGRAY);
        next.setGravity(Gravity.CENTER);
        next.setPadding(24, 24, 24, 24);
        next.setFocusable(true);
        next.setOnClickListener(v -> {
            mode = Mode.values()[(mode.ordinal() + 1) % Mode.values().length];
            result = "";
            applyMode();
        });
        labels.addView(next, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
    }

    private boolean pq() { return mode == Mode.PQ || mode == Mode.PQ_HEADROOM; }

    private void applyMode() {
        boolean window = mode == Mode.WINDOW;
        windowView.setVisibility(window ? View.VISIBLE : View.GONE);
        if (Build.VERSION.SDK_INT >= 35) {
            surfaceView.setDesiredHdrHeadroom(mode == Mode.PQ_HEADROOM ? 10000f : 0f);
        }
        if (window) record("drawn"); else draw();
        updateStatus();
    }

    private float ratio() {
        try {
            Display d = getWindowManager().getDefaultDisplay();
            if (Build.VERSION.SDK_INT >= 34 && d.isHdrSdrRatioAvailable()) return Math.max(1f, d.getHdrSdrRatio());
        } catch (Throwable ignored) { }
        return 1f;
    }

    /** Draws the boxes as extended-range bitmaps, composed as part of the normal window. */
    private final class WindowView extends View {
        private final ColorSpace cs = ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB);
        private final Rect dst = new Rect();
        private final SparseArray<Bitmap> cache = new SparseArray<>();

        WindowView(Context c) { super(c); }

        private void box(Canvas c, int x, int y, int size, float nits) {
            float v = Math.min(7.49f, nits / REFERENCE_WHITE); // renderer limit for extended bitmaps
            int key = Math.round(v * 1000);
            Bitmap b = cache.get(key);
            if (b == null) {
                b = Bitmap.createBitmap(1, 1, Bitmap.Config.RGBA_F16, false, cs);
                b.eraseColor(Color.pack(v, v, v, 1f, cs));
                cache.put(key, b);
            }
            dst.set(x - size / 2, y - size / 2, x + size / 2, y + size / 2);
            c.drawBitmap(b, null, dst, null);
        }

        @Override
        protected void onDraw(Canvas c) {
            c.drawColor(Color.BLACK);
            int s = patch();
            for (int i = 0; i < LEVELS.length; i++) {
                box(c, cx(i), cy(i), s, BACKGROUND_NITS);
                box(c, cx(i), cy(i), s / 2, LEVELS[i]);
            }
        }
    }

    private void choose(int nits) {
        // Only the window path is what the game uses; the other modes are comparisons.
        boolean ok = mode == Mode.WINDOW && SaveManager.applyHdrPeak(this, nits);
        result = mode == Mode.WINDOW ? getString(ok ? R.string.hdr_test_saved : R.string.hdr_peak_no_settings, String.valueOf(nits))
                : getString(R.string.hdr_test_noted, String.valueOf(nits));
        record("chosen=" + nits + " saved=" + ok);
        updateStatus();
    }

    private String displayState() {
        String r = String.format(Locale.US, "%.2f", ratio());
        return r + "x, " + Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, -1) + "/255";
    }

    private void updateStatus() {
        status.setText(getString(R.string.hdr_test_help, (mode.ordinal() + 1) + "/4 " + mode, displayState())
                + (result.isEmpty() ? "" : "\n" + result));
    }

    /** Appends to user/hdr_test.txt, which the debug package includes. */
    private void record(String what) {
        String line = "[HDR] test mode=" + mode + " display=" + displayState() + " " + what;
        Log.i(TAG, line);
        try (FileOutputStream out = new FileOutputStream(new File(Launcher.userDir(this), "hdr_test.txt"), true)) {
            out.write((new java.util.Date() + " " + line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    /** SMPTE ST 2084 encoding. */
    static float pqEncode(float nits) {
        double y = Math.pow(nits / 10000.0, 0.1593017578125);
        return (float) Math.pow((0.8359375 + 18.8515625 * y) / (1.0 + 18.6875 * y), 78.84375);
    }

    private float value(float nits) { return pq() ? pqEncode(nits) : Math.min(nits / REFERENCE_WHITE, drawnRatio); }

    private void fill(int cx, int cy, int size, float nits) {
        float v = value(nits);
        GLES20.glScissor(cx - size / 2, height - cy - size / 2, size, size);
        GLES20.glClearColor(v, v, v, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    }

    private void draw() {
        if (holder == null || width <= 0 || mode == Mode.WINDOW) return;
        final boolean pq = pq();
        drawnRatio = ratio();
        EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        EGL14.eglInitialize(dpy, v, 0, v, 1);
        EGLSurface surf = EGL14.EGL_NO_SURFACE;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        try {
            int[] attrs = pq
                    ? new int[] { EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RED_SIZE, 10,
                            EGL14.EGL_GREEN_SIZE, 10, EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2, EGL14.EGL_NONE }
                    : new int[] { EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RED_SIZE, 16,
                            EGL14.EGL_GREEN_SIZE, 16, EGL14.EGL_BLUE_SIZE, 16, EGL14.EGL_ALPHA_SIZE, 16,
                            EGL_COLOR_COMPONENT_TYPE, EGL_COLOR_COMPONENT_TYPE_FLOAT, EGL14.EGL_NONE };
            EGLConfig[] cfgs = new EGLConfig[64];
            int[] n = new int[1];
            if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, cfgs.length, n, 0) || n[0] == 0) {
                throw new IllegalStateException("no EGL config");
            }
            EGLConfig cfg = null;
            int[] red = new int[1];
            for (int i = 0; i < n[0] && cfg == null; i++) { // eglChooseConfig sorts deeper formats first
                EGL14.eglGetConfigAttrib(dpy, cfgs[i], EGL14.EGL_RED_SIZE, red, 0);
                if (red[0] == (pq ? 10 : 16)) cfg = cfgs[i];
            }
            if (cfg == null) throw new IllegalStateException("no matching EGL config");
            surf = EGL14.eglCreateWindowSurface(dpy, cfg, holder.getSurface(), new int[] { EGL_GL_COLORSPACE,
                    pq ? EGL_GL_COLORSPACE_BT2020_PQ : EGL_GL_COLORSPACE_SCRGB_LINEAR, EGL14.EGL_NONE }, 0);
            ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
                    new int[] { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE }, 0);
            if (surf == null || surf == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
                throw new IllegalStateException("EGL error 0x" + Integer.toHexString(EGL14.eglGetError()));
            }
            GLES20.glViewport(0, 0, width, height);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
            int s = patch();
            for (int i = 0; i < LEVELS.length; i++) {
                fill(cx(i), cy(i), s, BACKGROUND_NITS);
                fill(cx(i), cy(i), s / 2, LEVELS[i]);
            }
            int gl = GLES20.glGetError();
            boolean ok = EGL14.eglSwapBuffers(dpy, surf);
            if (!pq && Build.VERSION.SDK_INT >= 34) {
                new SurfaceControl.Transaction().setExtendedRangeBrightness(
                        surfaceView.getSurfaceControl(), drawnRatio, 10000f).apply();
            }
            record("drawn swap=" + ok + " glError=" + gl);
        } catch (RuntimeException e) {
            result = getString(R.string.hdr_test_failed, String.valueOf(e.getMessage()));
            record("failed: " + e.getMessage());
        } finally {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (surf != null && surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
            if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
        }
    }
}
