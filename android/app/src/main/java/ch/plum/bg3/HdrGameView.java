package ch.plum.bg3;

import android.annotation.TargetApi;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.hardware.HardwareBuffer;
import android.hardware.SyncFence;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import android.view.View;

import java.time.Duration;
import java.util.ArrayDeque;

/**
 * Shows the game's HDR10 frames as part of the normal window instead of in a SurfaceView layer.
 *
 * On the AYN Odin 3 a SurfaceView layer clips everything above about 200 nits, whatever HDR
 * headroom the display reports; extended-range content in the window itself does not (see
 * HdrTestActivity). The game renders into an ImageReader, and each frame is drawn into the window
 * by a shader that converts PQ / BT.2020 to extended linear sRGB, where 1.0 is SDR white.
 */
@TargetApi(34)
final class HdrGameView extends View {
    interface Listener {
        void onGameSurface(Surface surface);
        void onGameSurfaceDestroyed();
        void onHdrViewFailed(Throwable t);
    }

    private static final String TAG = "BG3PORT";
    /** Frames kept after they were replaced, because the GPU may still be reading them. */
    private static final int RETIRE = 2;
    /** Current frame + retired frames + the next one. */
    private static final int MAX_IMAGES = RETIRE + 2;

    static final String SHADER =
            "uniform shader frame;\n"
            + "uniform float hdr;\n"
            + "float3 pqToNits(float3 e) {\n"
            + "  float3 p = pow(clamp(e, 0.0, 1.0), float3(1.0 / 78.84375));\n"
            + "  float3 n = max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p);\n"
            + "  return 10000.0 * pow(n, float3(1.0 / 0.1593017578125));\n"
            + "}\n"
            + "float3 srgbToLinear(float3 e) {\n"
            + "  float3 lo = e / 12.92;\n"
            + "  float3 hi = pow((e + 0.055) / 1.055, float3(2.4));\n"
            + "  return mix(lo, hi, step(float3(0.04045), e));\n"
            + "}\n"
            + "half4 main(float2 xy) {\n"
            + "  float3 e = float3(frame.eval(xy).rgb);\n"
            + "  float3 c;\n"
            + "  if (hdr > 0.5) {\n"
            + "    float3 b = pqToNits(e) / 203.0;\n" // reference white, as Android defines it for PQ
            + "    c = float3(dot(b, float3(1.660491, -0.587641, -0.072850)),\n"
            + "               dot(b, float3(-0.124550, 1.132900, -0.008349)),\n"
            + "               dot(b, float3(-0.018151, -0.100579, 1.118730)));\n"
            + "  } else {\n"
            + "    c = srgbToLinear(e);\n"
            + "  }\n"
            + "  return half4(fromLinearSrgb(half3(c)), 1.0);\n"
            + "}\n";

    private static final class Frame {
        final Image image;
        final HardwareBuffer buffer;
        final Bitmap bitmap;

        Frame(Image image) {
            this.image = image;
            buffer = image.getHardwareBuffer();
            // The colour space is only a label here: setInputBuffer() reads the raw values.
            bitmap = buffer == null ? null
                    : Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB));
            if (bitmap == null) {
                if (buffer != null) buffer.close();
                throw new IllegalStateException("frame cannot be drawn (format "
                        + image.getFormat() + ")");
            }
            // The game's alpha is meaningless and may be 0; as premultiplied that would be black.
            bitmap.setHasAlpha(false);
        }

        void close() {
            bitmap.recycle();
            buffer.close();
            image.close();
        }
    }

    private final int gameW, gameH;
    private final Listener listener;
    private final RuntimeShader shader = new RuntimeShader(SHADER);
    private final Paint paint = new Paint();
    private final ArrayDeque<Frame> retired = new ArrayDeque<>();
    private final Object lock = new Object();

    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private Frame current;                 // UI thread
    private Frame pending;                 // guarded by lock
    private boolean draining;              // guarded by lock
    private boolean failed;                // UI thread
    private long frames, statStart, drawn;

    HdrGameView(Context ctx, int gameW, int gameH, Listener listener) {
        super(ctx);
        this.gameW = gameW;
        this.gameH = gameH;
        this.listener = listener;
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) open(); else close();
    }

    @Override
    protected void onDetachedFromWindow() {
        close();
        super.onDetachedFromWindow();
    }

    private void open() {
        if (reader != null || failed) return;
        try {
            openReader();
        } catch (RuntimeException e) {
            if (reader == null) thread.quitSafely();
            post(() -> fail(e)); // the view tree must not change during this callback
        }
    }

    private void openReader() {
        draining = false;
        thread = new HandlerThread("hdr-frames");
        thread.start();
        handler = new Handler(thread.getLooper());
        // newInstance() rejects this format ("Invalid format specified 43"); the builder takes it.
        reader = new ImageReader.Builder(gameW, gameH)
                .setDefaultHardwareBufferFormat(HardwareBuffer.RGBA_1010102)
                .setMaxImages(MAX_IMAGES)
                .setUsage(HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
                .build();
        final ImageReader r = reader;
        r.setOnImageAvailableListener(x -> acquire(r), handler);
        SaveManager.hdrWindowTrial(getContext(), true);
        Log.i(TAG, "[HDR] window output: " + gameW + "x" + gameH);
        listener.onGameSurface(r.getSurface());
    }

    private void close() {
        if (reader == null) return;
        // Keep taking frames while the game leaves its present call, so that it cannot block.
        synchronized (lock) { draining = true; }
        final ImageReader r = reader;
        handler.post(() -> acquire(r));
        listener.onGameSurfaceDestroyed();
        r.setOnImageAvailableListener(null, null);
        thread.quitSafely();
        try { thread.join(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        synchronized (lock) {
            if (pending != null) pending.close();
            pending = null;
        }
        for (Frame f : retired) f.close();
        retired.clear();
        if (current != null) current.close();
        current = null;
        reader = null;
        r.close();
        SaveManager.hdrWindowTrial(getContext(), false);
        invalidate(); // drop the recorded reference to the closed frame
    }

    /** Frame thread: takes the next frame once the UI thread has used the last one (FIFO). */
    private void acquire(ImageReader r) {
        try {
            while (true) {
                synchronized (lock) {
                    if (pending != null) {
                        if (!draining) return;
                        pending.close(); // free a slot: all images may be taken
                        pending = null;
                    }
                }
                Image image = r.acquireNextImage();
                if (image == null) return;
                boolean drop;
                synchronized (lock) { drop = draining; }
                if (drop) {
                    image.close();
                    continue;
                }
                try (SyncFence fence = image.getFence()) {
                    if (fence.isValid()) fence.await(Duration.ofSeconds(1)); // GPU done rendering
                }
                Frame f;
                try {
                    f = new Frame(image);
                } catch (RuntimeException e) {
                    image.close();
                    throw e;
                }
                synchronized (lock) { pending = f; }
                postInvalidateOnAnimation();
                return;
            }
        } catch (RuntimeException | java.io.IOException e) {
            synchronized (lock) { if (draining) return; }
            post(() -> fail(e));
        }
    }

    private void fail(Throwable t) {
        if (failed) return;
        failed = true;
        Log.w(TAG, "[HDR] window output failed, using the SurfaceView: " + t);
        listener.onHdrViewFailed(t);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        try {
            drawFrame(canvas);
        } catch (RuntimeException e) {
            canvas.drawColor(Color.BLACK);
            post(() -> fail(e));
        }
    }

    private void drawFrame(Canvas canvas) {
        boolean fresh;
        synchronized (lock) {
            fresh = pending != null;
            if (fresh) {
                if (current != null) retired.add(current);
                current = pending;
                // Release before clearing "pending": the frame thread may take the next image as
                // soon as it is clear, and would otherwise exceed MAX_IMAGES.
                while (retired.size() > RETIRE) retired.poll().close();
                pending = null;
            }
        }
        if (fresh) {
            stats();
            final ImageReader r = reader;
            if (r != null) handler.post(() -> acquire(r));
        }
        if (current == null || !canvas.isHardwareAccelerated()) {
            canvas.drawColor(Color.BLACK);
            return;
        }
        BitmapShader frame = new BitmapShader(current.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        frame.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        shader.setInputBuffer("frame", frame);
        shader.setFloatUniform("hdr", Bg3Activity.nativeHdrOutput() == 1 ? 1f : 0f);
        paint.setShader(shader);
        int w = current.bitmap.getWidth(), h = current.bitmap.getHeight();
        canvas.scale((float) getWidth() / w, (float) getHeight() / h);
        canvas.drawRect(0, 0, w, h, paint);
    }

    /** One line a minute, enough to compare the frame rate with the SurfaceView path. */
    private void stats() {
        long now = android.os.SystemClock.uptimeMillis();
        if (++drawn == 120) SaveManager.hdrWindowTrial(getContext(), false); // it works
        if (frames++ == 0) {
            statStart = now;
            Log.i(TAG, "[HDR] window output: first frame, hdr=" + Bg3Activity.nativeHdrOutput());
        } else if (now - statStart >= 60000) {
            Log.i(TAG, String.format(java.util.Locale.US, "[HDR] window output: %.1f fps, hdr=%d",
                    (frames - 1) * 1000.0 / (now - statStart), Bg3Activity.nativeHdrOutput()));
            frames = 1;
            statStart = now;
        }
    }
}
