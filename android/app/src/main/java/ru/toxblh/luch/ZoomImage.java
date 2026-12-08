// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.widget.ImageView;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A photo zoomed into ({@link PhotoView}) on the TV and in the phone's full screen view. The picture already shown
 * (fitted to the screen) is drawn larger at once; when the view rests a moment, the part seen is decoded from the
 * original file at the screen's sharpness (BitmapRegionDecoder) and laid over it, so a 50 MP photo zooms without being
 * decoded whole. A file the region decoder cannot read (a GIF, an AVIF) stays the enlarged picture.
 */
final class ZoomImage {
    /** The original photo: its bytes, and how far it is turned to stand upright. */
    interface Original {
        InputStream open() throws IOException;

        /** Degrees clockwise (EXIF); read off the main thread. */
        int rotation();
    }

    private static final long REST_MS = 120;
    private static final ExecutorService DECODER = Executors.newSingleThreadExecutor();

    private final Base base;
    private final ImageView detail;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Original original;
    private PhotoView view = PhotoView.FIT;
    private volatile int generation;
    private final Runnable sharpen = this::sharpen;
    /** Device pixels per view pixel the picture is drawn at (a 4K panel under 1080p menus: 2). */
    private volatile float density = 1f;

    /** The fitted picture's view: whatever sets its picture, the zoom is drawn again for it. */
    static final class Base extends SharpImage {
        private Runnable changed;

        Base(android.content.Context c) {
            super(c);
            setScaleType(ScaleType.FIT_CENTER);
        }

        @Override
        public void setImageDrawable(Drawable d) {
            super.setImageDrawable(d);
            if (changed != null) changed.run();
        }
    }

    /** {@code base} shows the fitted picture; {@code detail}, over it and as big, the sharp part. */
    ZoomImage(Base base, ImageView detail) {
        this.base = base;
        this.detail = detail;
        base.changed = this::apply;
        detail.setScaleType(ImageView.ScaleType.MATRIX);
        base.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) apply();
        });
    }

    /** A new photo: fitted again, the old sharp part gone. */
    void picture(Original o) {
        original = o;
        view = PhotoView.FIT;
        clearDetail();
        apply();
    }

    PhotoView view() {
        return view;
    }

    /** The picture is drawn {@code k} times its views' size ({@link SharpStill}): the sharp part is decoded for that. */
    void density(float k) {
        k = Math.max(1f, k);
        if (k == density) return;   // asked on every photo and every scale: only a change decodes again
        density = k;
        if (!view.fitted()) apply();
    }

    /** The sharp part laid over the picture, null when there is none (fitted, or still decoding). */
    Bitmap sharpPart() {
        Drawable d = detail.getDrawable();
        return d instanceof android.graphics.drawable.BitmapDrawable ? ((android.graphics.drawable.BitmapDrawable) d).getBitmap() : null;
    }

    /** The upright photo's size as far as known (the fitted picture's, which has the same shape), 0 before. */
    int[] size() {
        Drawable d = base.getDrawable();
        return d == null ? new int[]{0, 0} : new int[]{d.getIntrinsicWidth(), d.getIntrinsicHeight()};
    }

    /** Looks at {@code v}, kept within the photo; the view as it is then. */
    PhotoView set(PhotoView v) {
        int[] s = size();
        view = s[0] > 0 && base.getWidth() > 0 ? v.within(s[0], s[1], base.getWidth(), base.getHeight()) : v;
        apply();
        return view;
    }

    private void apply() {
        Drawable d = base.getDrawable();
        int w = base.getWidth(), h = base.getHeight();
        clearDetail();
        if (d == null || w <= 0 || d.getIntrinsicWidth() <= 0) return;
        if (view.fitted()) {
            base.setScaleType(ImageView.ScaleType.FIT_CENTER);
            return;
        }
        int bw = d.getIntrinsicWidth(), bh = d.getIntrinsicHeight();
        view = view.within(bw, bh, w, h);
        base.setScaleType(ImageView.ScaleType.MATRIX);
        base.setImageMatrix(matrix(view, bw, bh, w, h));
        main.removeCallbacks(sharpen);
        if (original != null) main.postDelayed(sharpen, REST_MS);
    }

    /** Where a picture of {@code pw}×{@code ph} (the photo at any size) goes on the screen for this view. */
    private static Matrix matrix(PhotoView v, int pw, int ph, int w, int h) {
        double s = PhotoView.scale(v, pw, ph, w, h);
        Matrix m = new Matrix();
        m.postScale((float) s, (float) s);
        m.postTranslate((float) (w / 2.0 - v.cx * pw * s), (float) (h / 2.0 - v.cy * ph * s));
        return m;
    }

    private void clearDetail() {
        generation++;
        main.removeCallbacks(sharpen);
        detail.setImageDrawable(null);
    }

    /** The part seen, from the original at the screen's sharpness, on a thread of its own. */
    private void sharpen() {
        final int gen = generation;
        final Original o = original;
        final PhotoView v = view;
        final int w = base.getWidth(), h = base.getHeight();
        final float dense = density;
        DECODER.execute(() -> {
            if (gen != generation) return;
            Bitmap part = null;
            Matrix at = null;
            BitmapRegionDecoder dec = null;
            try (InputStream in = o.open()) {
                dec = newDecoder(in);
                int rot = o.rotation();
                int rawW = dec.getWidth(), rawH = dec.getHeight();
                boolean side = rot == 90 || rot == 270;
                int upW = side ? rawH : rawW, upH = side ? rawW : rawH;
                int[] seen = PhotoView.seen(v, upW, upH, w, h);
                double scale = PhotoView.scale(v, upW, upH, w, h);
                int sample = PhotoView.sample(scale * dense, seen[2] - seen[0], seen[3] - seen[1], Sharpness.MAX_SIDE);
                int[] raw = PhotoView.stored(seen, rot, rawW, rawH);
                BitmapFactory.Options opt = new BitmapFactory.Options();
                opt.inSampleSize = sample;
                if (gen != generation) return;
                Bitmap b = dec.decodeRegion(new Rect(raw[0], raw[1], raw[2], raw[3]), opt);
                if (b == null) return;
                if (rot != 0) {
                    Matrix r = new Matrix();
                    r.postRotate(rot);
                    Bitmap turned = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), r, true);
                    if (turned != b) b.recycle();
                    b = turned;
                }
                // the part's pixels to the screen: as the whole photo's, moved to where the part starts
                double k = (double) (seen[2] - seen[0]) / b.getWidth();
                at = new Matrix();
                at.postScale((float) k, (float) k);
                at.postTranslate(seen[0], seen[1]);
                Matrix whole = matrix(v, upW, upH, w, h);
                at.postConcat(whole);
                part = b;
            } catch (Exception | OutOfMemoryError e) {
                // no region decoder for this format, or no memory: the enlarged picture stays
            } finally {
                if (dec != null) dec.recycle();
            }
            final Bitmap shown = part;
            final Matrix m = at;
            if (shown == null) return;
            main.post(() -> {
                if (gen != generation) {
                    shown.recycle();
                    return;
                }
                detail.setImageBitmap(shown);
                detail.setImageMatrix(m);
            });
        });
    }

    @SuppressWarnings("deprecation")   // newInstance(InputStream) without the flag is Android 12+
    private static BitmapRegionDecoder newDecoder(InputStream in) throws IOException {
        return BitmapRegionDecoder.newInstance(in, false);
    }
}
