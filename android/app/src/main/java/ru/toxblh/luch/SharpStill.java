// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewTreeObserver;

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
 * Where nothing is gained ({@link Sharpness#of} null: no larger mode, a low-RAM device, Android before 8) or anything
 * fails, this view is gone and the layers draw themselves in the window as before.
 */
final class SharpStill extends SurfaceView implements SurfaceHolder.Callback {
    /** A view whose picture this draws: it draws nothing in the window while {@link #on()}, and calls {@link #changed()}. */
    interface Layer {
        /** What the view would draw, into {@code c}, in its own coordinates. */
        void drawSharp(Canvas c);
    }

    private static int maxTexture = -1;

    private final int background;
    private final View host;
    private final List<View> layers = new ArrayList<>();
    private Runnable rescaled;
    private volatile Sharpness size;
    private boolean ready, failed, pending;
    /** Where each layer was and how it looked at the last frame drawn: a move, a scroll or a fade draws again. */
    private float[] last = new float[0];
    private final int[] at = new int[2], me = new int[2];
    private final Runnable render = this::render;
    private final ViewTreeObserver.OnPreDrawListener moved = () -> {
        if (on() && !Arrays.equals(look(), last)) changed();
        return true;
    };

    /** Over the whole of {@code host} (added to it first, below the layers), on {@code background}. */
    SharpStill(Context c, View host, int background) {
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

    /** Buffer pixels per view pixel: what a picture is decoded or rendered at; 1 at the menus' size. */
    float scale() {
        Sharpness s = size;
        if (s == null && !failed && host.getWidth() == 0) {
            // Not laid out yet: as the whole screen would be.
            Point ui = new Point();
            display().getRealSize(ui);
            s = decide(ui.x, ui.y);
        }
        return s == null ? 1f : s.scale;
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
        return d != null ? d : Compat.service(getContext(), android.view.WindowManager.class).getDefaultDisplay();
    }

    private Sharpness decide(int w, int h) {
        if (Build.VERSION.SDK_INT < Sharpness.MIN_SDK) return null;
        Display d = display();
        Point ui = new Point();
        d.getRealSize(ui);
        Display.Mode m = d.getMode();
        ActivityManager am = Compat.service(getContext(), ActivityManager.class);
        boolean lowRam = am == null || am.isLowRamDevice();
        if (m.getPhysicalWidth() * m.getPhysicalHeight() <= ui.x * ui.y) return null;   // the GPU is not asked for nothing
        return Sharpness.of(w, h, ui.x, ui.y, m.getPhysicalWidth(), m.getPhysicalHeight(), Build.VERSION.SDK_INT,
                lowRam, maxTexture());
    }

    private void choose(int w, int h) {
        Sharpness s = failed ? null : decide(w, h);
        Sharpness was = size;
        if (s == null ? was == null : was != null && was.width == s.width && was.height == s.height) return;
        size = s;
        ready = false;
        if (s == null) {
            setVisibility(GONE);
        } else {
            Log.i(LuchService.TAG, "still screen drawn at " + s.width + "x" + s.height + " for " + w + "x" + h);
            getHolder().setFixedSize(s.width, s.height);
            setVisibility(VISIBLE);
        }
        relayer();
        if (rescaled != null && (was == null ? 1f : was.scale) != (s == null ? 1f : s.scale)) rescaled.run();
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
    }

    @Override
    protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnPreDrawListener(moved);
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
        if (!ready) return;
        ready = false;
        relayer();
    }

    /** What decides whether a layer is drawn again though it did not say so: where it is and how see-through. */
    private float[] look() {
        float[] out = new float[layers.size() * 5];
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

    private void render() {
        pending = false;
        removeCallbacks(render);
        if (!on() || Build.VERSION.SDK_INT < Sharpness.MIN_SDK) return;
        Surface surface = getHolder().getSurface();
        if (surface == null || !surface.isValid()) return;
        float[] seen = look();
        Canvas c = null;
        try {
            c = surface.lockHardwareCanvas();
            c.drawColor(background);
            c.scale(size.scale, size.scale);
            for (int i = 0; i < layers.size(); i++) {
                float alpha = seen[5 * i + 2];
                if (alpha <= 0) continue;
                int saved = c.save();
                c.translate(seen[5 * i], seen[5 * i + 1]);
                if (alpha < 1) c.saveLayerAlpha(0, 0, seen[5 * i + 3], seen[5 * i + 4], Math.round(alpha * 255));
                ((Layer) layers.get(i)).drawSharp(c);
                c.restoreToCount(saved);
            }
            last = seen;
        } catch (RuntimeException | OutOfMemoryError e) {
            // No buffer this size after all (memory, a driver): the window's size from now on, not a black screen.
            Log.w(LuchService.TAG, "still screen at " + size.width + "x" + size.height + " failed, the window's size: " + e);
            failed = true;
        } finally {
            if (c != null) {
                try {
                    surface.unlockCanvasAndPost(c);
                } catch (RuntimeException ignored) {
                    failed = true;
                }
            }
        }
        if (failed) {
            size = null;
            ready = false;
            setVisibility(GONE);
            relayer();
            if (rescaled != null) post(rescaled);
        }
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
