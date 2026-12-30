// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.view.Display;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A still screen (a photo, a PDF page, the pointer and the ink over them) at the panel's own resolution. A TV that
 * draws its menus at 1920x1080 on a 3840x2160 panel gives the app's window only the menus' pixels; a SurfaceView's
 * buffer is shown with its own, as a video is. So the screen's picture views ({@link Layer}s) are drawn here, in a
 * buffer of {@link Sharpness} size, scaled up by the GPU from the full-size bitmaps and paths, and draw nothing in the
 * window meanwhile; what stays in the window (a badge, the loading corner, a blank screen) is drawn over it.
 * <p>
 * Made only where it can gain ({@link #make}: Android 8+, a mode with more pixels than the menus, memory enough), so
 * everywhere else nothing changes: no SurfaceView, whose hole makes the window translucent. Whether the screen really
 * shows more pixels is up to the hardware composer: a SurfaceView layer it composes itself (DEVICE) keeps the buffer's,
 * one it hands to the GPU (CLIENT) on a TV with ro.surface_flinger.max_graphics_width/height of 1920x1080 is composed at
 * 1080p and gains nothing. The log line at {@link #make} gives what to compare with {@code dumpsys SurfaceFlinger}.
 * <p>
 * Going back to the window's size: a Java exception or an OutOfMemoryError while drawing, for this process; a first
 * frame whose buffer PixelCopy reads back black though something bright was drawn (the GPU's drawing lost without an
 * error), or the process dying between the first frame and that check (a native abort in RenderThread or the driver),
 * for this firmware ({@link #PREFS}). Not caught: a buffer drawn right that the composer shows wrong (PixelCopy reads
 * the buffer, not the screen), a picture wrong but not black, an abort on a later frame.
 */
final class SharpStill extends SurfaceView implements SurfaceHolder.Callback {
    /** A view whose picture this draws: it draws nothing in the window while {@link #on()}, and calls {@link #changed()}. */
    interface Layer {
        /** What the view would draw, into {@code c}, in its own coordinates. */
        void drawSharp(Canvas c);
    }

    /** Where a failure is kept across launches: {@link #FAILED_ON} and {@link #TRYING_ON} hold Build.FINGERPRINT. */
    static final String PREFS = "sharp_still";
    /** The first frame's buffer was black, or the process died before it was checked, on this firmware: never again. */
    private static final String FAILED_ON = "failed_on";
    /** Set before the first frame is drawn, cleared once it was checked or the screen went away without dying. */
    private static final String TRYING_ON = "trying_on";
    /** The first frame's check: this small ({@link Sharpness#afterCheck} says what follows it). */
    private static final int CHECK_W = 64;

    private static int maxTexture = -1;
    /** Something failed in this process (any still screen): the window's size from then on. */
    private static volatile boolean failedHere;
    /** The first frame's buffer held what was drawn, in this process: no more checks. */
    private static volatile boolean checkedHere;

    private final int background;
    private final View host;
    private final List<View> layers = new ArrayList<>();
    private Runnable rescaled;
    private volatile Sharpness size;
    private boolean ready, pending, chosen, trying;
    private int checks;
    /** Tries that ended with no verdict on this screen: after {@link Sharpness#UNTOLD_TRIES} no more (dark content). */
    private int untold;
    /** The scale {@link #scale()} last gave out: a choice that keeps it rescales nothing. */
    private float told = Float.NaN;
    /** Where each layer was and how it looked at the last frame drawn: a move, a scroll or a fade draws again. */
    private float[] last = new float[0], now = new float[0];
    private final int[] at = new int[2], me = new int[2];
    private final Runnable render = this::render, check = this::check;
    private final ViewTreeObserver.OnPreDrawListener moved = () -> {
        if (on() && !Arrays.equals(look(), last)) changed();
        return true;
    };
    private final DisplayManager.DisplayListener modes = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int id) {
        }

        @Override
        public void onDisplayRemoved(int id) {
        }

        @Override
        public void onDisplayChanged(int id) {
            // Another mode with the window's size unchanged (a TV switched to 4K or back): chosen again.
            Display d = getDisplay();
            if (d != null && d.getDisplayId() == id && host.getWidth() > 0) choose(host.getWidth(), host.getHeight());
        }
    };

    /**
     * A still screen over the whole of {@code host} (to be added to it first, below the layers), on {@code background};
     * null where it gains nothing or failed before ({@link Sharpness#worth}): the views then draw in the window, as
     * they always did.
     */
    static SharpStill make(Context c, View host, int background) {
        if (Build.VERSION.SDK_INT < Sharpness.MIN_SDK || failedHere) return null;
        SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String firmware = String.valueOf(Build.FINGERPRINT);
        if (firmware.equals(prefs.getString(TRYING_ON, null))) {
            // The last one never got to its check: the process died drawing at the panel's size.
            Log.w(LuchService.TAG, "still screen: the last try at the panel's size never finished, the window's size");
            prefs.edit().remove(TRYING_ON).putString(FAILED_ON, firmware).commit();
        }
        if (firmware.equals(prefs.getString(FAILED_ON, null))) return null;
        WindowManager wm = Compat.service(c, WindowManager.class);
        Display d = wm == null ? null : wm.getDefaultDisplay();
        if (d == null) return null;
        Point ui = new Point();
        d.getRealSize(ui);
        Display.Mode m = d.getMode();
        ActivityManager am = Compat.service(c, ActivityManager.class);
        boolean lowRam = am == null || am.isLowRamDevice();
        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        if (am != null) am.getMemoryInfo(mem);
        int tex = maxTexture();
        boolean worth = Sharpness.worth(ui.x, ui.y, m.getPhysicalWidth(), m.getPhysicalHeight(), Build.VERSION.SDK_INT,
                lowRam, mem.totalMem, tex);
        // For B-A1's question (is it sharper at all): compare with dumpsys SurfaceFlinger's layer of this activity.
        Log.i(LuchService.TAG, "still screen: ui " + ui.x + "x" + ui.y + ", mode " + m.getPhysicalWidth() + "x"
                + m.getPhysicalHeight() + "@" + Math.round(m.getRefreshRate()) + ", RAM " + (mem.totalMem >> 20)
                + " MB" + (lowRam ? " (low)" : "") + ", GL max " + tex + ": "
                + (worth ? "a SurfaceView at the panel's size" : "the window's size"));
        return worth ? new SharpStill(c, host, background) : null;
    }

    private SharpStill(Context c, View host, int background) {
        super(c);
        this.host = host;
        this.background = background;
        // A SurfaceView's buffer is RGB 565 unless told.
        getHolder().setFormat(PixelFormat.RGBA_8888);
        getHolder().addCallback(this);
        setVisibility(GONE);
        // After the layout pass: this view's own size and visibility change with it.
        host.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) post(() -> choose(host.getWidth(), host.getHeight()));
        });
    }

    /** Draws {@code v} (a {@link Layer}) here, over the layers added before it. */
    void add(View v) {
        layers.add(v);
    }

    /** {@code r} runs when {@link #scale()} changed (laid out, turned, or back to the window's size after a failure). */
    void onScale(Runnable r) {
        rescaled = r;
    }

    /** {@code s}'s scale, 1 for none: what a picture is decoded or rendered at. */
    static float scaleOf(SharpStill s) {
        return s == null ? 1f : s.scale();
    }

    /**
     * Buffer pixels per view pixel: what a picture is decoded or rendered at; 1 at the menus' size. Before the first
     * choice (not laid out, or laid out with the choice still posted) it is what that choice will be, so a picture
     * asked for meanwhile is not made twice.
     */
    float scale() {
        Sharpness s = size;
        if (!chosen && !failedHere) {
            int w = host.getWidth(), h = host.getHeight();
            if (w <= 0 || h <= 0) {
                // Not laid out yet: as the whole screen would be.
                Point ui = new Point();
                display().getRealSize(ui);
                w = ui.x;
                h = ui.y;
            }
            s = decide(w, h);
        }
        told = s == null ? 1f : s.scale;
        return told;
    }

    /** Out of the way of another surface over the whole screen, or back: the layers draw in the window meanwhile. */
    void away(boolean on) {
        if (size != null) setVisibility(on ? GONE : VISIBLE);
    }

    /** The layers are drawn here now, not in the window. */
    boolean on() {
        return size != null && ready;
    }

    /** A layer changed: drawn again at the next frame. */
    void changed() {
        if (pending || !on()) return;
        pending = true;
        postOnAnimation(render);
    }

    private Display display() {
        Display d = getDisplay();
        return d != null ? d : Compat.service(getContext(), WindowManager.class).getDefaultDisplay();
    }

    private Sharpness decide(int w, int h) {
        if (Build.VERSION.SDK_INT < Sharpness.MIN_SDK || failedHere) return null;
        Display d = display();
        Point ui = new Point();
        d.getRealSize(ui);
        Display.Mode m = d.getMode();
        ActivityManager am = Compat.service(getContext(), ActivityManager.class);
        boolean lowRam = am == null || am.isLowRamDevice();
        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        if (am != null) am.getMemoryInfo(mem);
        return Sharpness.of(w, h, ui.x, ui.y, m.getPhysicalWidth(), m.getPhysicalHeight(), Build.VERSION.SDK_INT,
                lowRam, mem.totalMem, maxTexture());
    }

    private void choose(int w, int h) {
        chosen = true;
        Sharpness s = decide(w, h);
        Sharpness was = size;
        if (!(s == null ? was == null : was != null && was.width == s.width && was.height == s.height)) {
            size = s;
            ready = false;
            if (s == null) {
                setVisibility(GONE);
            } else {
                Log.i(LuchService.TAG, "still screen drawn at " + s.width + "x" + s.height + " for " + w + "x" + h
                        + " (scale " + s.scale + ")");
                getHolder().setFixedSize(s.width, s.height);
                setVisibility(VISIBLE);
            }
            relayer();
        }
        rescaledIfChanged();
    }

    /** Tells the owner when the scale differs from the one a picture was last made at (none asked: nothing to redo). */
    private void rescaledIfChanged() {
        Sharpness s = size;
        float k = s == null ? 1f : s.scale;
        if (Float.isNaN(told) || k == told) return;
        told = k;
        if (rescaled != null) rescaled.run();
    }

    /** The layers draw again where they are drawn now: here, or in the window. */
    private void relayer() {
        last = new float[0];
        for (View v : layers) v.invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnPreDrawListener(moved);
        DisplayManager dm = Compat.service(getContext(), DisplayManager.class);
        if (dm != null) dm.registerDisplayListener(modes, getHandler());
    }

    @Override
    protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnPreDrawListener(moved);
        DisplayManager dm = Compat.service(getContext(), DisplayManager.class);
        if (dm != null) dm.unregisterDisplayListener(modes);
        removeCallbacks(check);
        stopTrying();
        super.onDetachedFromWindow();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        Sharpness s = size;
        boolean now = s != null && w == s.width && h == s.height;
        if (now == ready) {
            if (now) render();   // the same surface again (back from the recent apps): what it showed
            return;
        }
        ready = now;
        relayer();
        if (now) render();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        // Gone without dying (another app, the screen off): no failure to remember.
        removeCallbacks(check);
        stopTrying();
        if (!ready) return;
        ready = false;
        relayer();
    }

    /**
     * What decides whether a layer is drawn again though it did not say so: where it is and how see-through. Into
     * the same array every time (this runs before every frame of the window).
     */
    private float[] look() {
        if (now.length != layers.size() * 5) now = new float[layers.size() * 5];
        float[] out = now;
        getLocationInWindow(me);
        for (int i = 0; i < layers.size(); i++) {
            View v = layers.get(i);
            v.getLocationInWindow(at);
            out[5 * i] = at[0] - me[0];
            out[5 * i + 1] = at[1] - me[1];
            out[5 * i + 2] = v.isShown() ? v.getAlpha() : 0;
            out[5 * i + 3] = v.getWidth();
            out[5 * i + 4] = v.getHeight();
        }
        return out;
    }

    /** The layers as they stand in {@code seen}, into {@code c} already scaled to view pixels. */
    private void drawLayers(Canvas c, float[] seen) {
        for (int i = 0; i < layers.size(); i++) {
            float alpha = seen[5 * i + 2];
            if (alpha <= 0) continue;
            int saved = c.save();
            c.translate(seen[5 * i], seen[5 * i + 1]);
            if (alpha < 1) c.saveLayerAlpha(0, 0, seen[5 * i + 3], seen[5 * i + 4], Math.round(alpha * 255));
            ((Layer) layers.get(i)).drawSharp(c);
            c.restoreToCount(saved);
        }
    }

    private void render() {
        pending = false;
        removeCallbacks(render);
        if (!on() || Build.VERSION.SDK_INT < Sharpness.MIN_SDK) return;
        Surface surface = getHolder().getSurface();
        if (surface == null || !surface.isValid()) return;
        float[] seen = look();
        boolean checking = !checkedHere && untold < Sharpness.UNTOLD_TRIES;
        if (checking && !trying) startTrying();
        boolean failed = false;
        Canvas c = null;
        try {
            c = surface.lockHardwareCanvas();
            c.drawColor(background);
            c.scale(size.scale, size.scale);
            drawLayers(c, seen);
            if (last.length != seen.length) last = new float[seen.length];
            System.arraycopy(seen, 0, last, 0, seen.length);
        } catch (RuntimeException | OutOfMemoryError e) {
            // No buffer this size after all (memory, a driver): the window's size from now on, not a black screen.
            Log.w(LuchService.TAG, "still screen at " + size.width + "x" + size.height + " failed, the window's size: " + e);
            failed = true;
        } finally {
            if (c != null) {
                try {
                    surface.unlockCanvasAndPost(c);
                } catch (RuntimeException e) {
                    failed = true;
                }
            }
        }
        if (failed) {
            fail(false);
        } else if (checking) {
            removeCallbacks(check);
            postDelayed(check, Sharpness.CHECK_AFTER_MS);
        }
    }

    /**
     * The first frame's buffer, read back: black where something bright was drawn is drawing the GPU lost without a
     * word, and the window's size for good on this firmware.
     */
    private void check() {
        if (checkedHere || !on() || Build.VERSION.SDK_INT < Sharpness.MIN_SDK) return;
        Sharpness s = size;
        int w = CHECK_W, h = Math.max(1, Math.round((float) CHECK_W * s.height / s.width));
        final Bitmap copied = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final Bitmap drawn = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(drawn);
        c.drawColor(background);
        c.scale((float) w / Math.max(1, getWidth()), (float) h / Math.max(1, getHeight()));
        try {
            drawLayers(c, look());
        } catch (RuntimeException e) {
            // A layer that cannot draw in software (a hardware bitmap): nothing to tell by this time.
            drawn.recycle();
            copied.recycle();
            next(null, "a layer draws in hardware only", s);
            return;
        }
        PixelCopy.request(this, copied, result -> {
            Boolean blank = null;
            if (result == PixelCopy.SUCCESS) blank = Sharpness.blank(pixels(drawn), pixels(copied));
            drawn.recycle();
            copied.recycle();
            next(blank, "PixelCopy " + result, s);
        }, getHandler());
    }

    /**
     * What follows a check ({@link Sharpness#afterCheck}): a verdict ends the try; one that could not tell (a dark
     * picture, PixelCopy failing) is asked again a moment later, and after the last the try ends with no verdict: the
     * next frame drawn tries again. Never left open until that frame (a still page may have none).
     */
    private void next(Boolean blank, String why, Sharpness s) {
        if (!trying || checkedHere) return;   // a late answer: the screen went, failed, or was told already
        switch (Sharpness.afterCheck(blank, ++checks)) {
            case FAIL:
                Log.w(LuchService.TAG, "still screen: the first frame at " + s.width + "x" + s.height
                        + " reads back black, the window's size on this firmware");
                fail(true);
                break;
            case SHOWS:
                Log.i(LuchService.TAG, "still screen: the first frame at " + s.width + "x" + s.height + " holds the picture");
                checkedHere = true;
                stopTrying();
                break;
            case AGAIN:
                removeCallbacks(check);
                postDelayed(check, Sharpness.CHECK_AFTER_MS);
                break;
            default:
                // Not told yet (a photo still on its way on a black screen, a dark picture): this try ends, and the
                // next frame drawn starts another with its own checks, so the real picture is still checked; after a
                // few on this screen, none (content that stays dark would keep a try open most of the time).
                Log.i(LuchService.TAG, "still screen: the first frame could not be checked yet (" + why + ")");
                checks = 0;
                untold++;
                stopTrying();
        }
    }

    private static int[] pixels(Bitmap b) {
        int[] out = new int[b.getWidth() * b.getHeight()];
        b.getPixels(out, 0, b.getWidth(), 0, 0, b.getWidth(), b.getHeight());
        return out;
    }

    private void startTrying() {
        trying = true;
        // commit, not apply: it must be on disk before a driver can take the process down.
        getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(TRYING_ON, String.valueOf(Build.FINGERPRINT)).commit();
    }

    private void stopTrying() {
        if (!trying) return;
        trying = false;
        getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TRYING_ON).apply();
    }

    /** Back to the window's size: for this process, and for this firmware when {@code keep}. */
    private void fail(boolean keep) {
        failedHere = true;
        trying = false;
        SharedPreferences.Editor e = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TRYING_ON);
        if (keep) e.putString(FAILED_ON, String.valueOf(Build.FINGERPRINT));
        e.apply();
        removeCallbacks(check);
        size = null;
        ready = false;
        setVisibility(GONE);
        relayer();
        post(this::rescaledIfChanged);
    }

    /** GL_MAX_TEXTURE_SIZE, asked once of a context of its own; 0 when it cannot be. */
    static synchronized int maxTexture() {
        if (maxTexture >= 0) return maxTexture;
        maxTexture = 0;
        EGLDisplay d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (d == EGL14.EGL_NO_DISPLAY) return 0;
        int[] v = new int[2];
        if (!EGL14.eglInitialize(d, v, 0, v, 1)) return 0;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        EGLSurface pb = EGL14.EGL_NO_SURFACE;
        try {
            EGLConfig[] cfg = new EGLConfig[1];
            int[] n = new int[1];
            int[] want = {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE};
            if (!EGL14.eglChooseConfig(d, want, 0, cfg, 0, 1, n, 0) || n[0] < 1) return 0;
            ctx = EGL14.eglCreateContext(d, cfg[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                    EGL14.EGL_NONE}, 0);
            pb = EGL14.eglCreatePbufferSurface(d, cfg[0], new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
            if (ctx == EGL14.EGL_NO_CONTEXT || pb == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(d, pb, pb, ctx)) return 0;
            int[] max = new int[1];
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, max, 0);
            maxTexture = Math.max(0, max[0]);
            return maxTexture;
        } catch (RuntimeException e) {
            return 0;
        } finally {
            EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (pb != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(d, pb);
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(d, ctx);
            // no eglTerminate: the display is the process's, the app's own drawing uses it too
        }
    }
}
