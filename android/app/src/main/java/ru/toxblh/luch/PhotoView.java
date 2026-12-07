// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * How far into a photo the TV looks ({@code photo_view}, PROTOCOL.md 4a): the zoom (1 is the whole photo fitted on the
 * screen) and the centre of what is seen, as fractions of the upright photo's width and height, so the phone and the TV
 * mean the same part whatever their screens. Also the sums for drawing it and decoding only that part. Plain Java,
 * for JVM tests.
 */
final class PhotoView {
    static final double MAX = 8;
    /** What OK on the remote goes through: fitted, twice, four times. */
    static final double[] STEPS = {1, 2, 4};
    static final PhotoView FIT = new PhotoView(1, 0.5, 0.5);

    final double zoom, cx, cy;

    PhotoView(double zoom, double cx, double cy) {
        this.zoom = Double.isNaN(zoom) ? 1 : Math.max(1, Math.min(MAX, zoom));
        this.cx = Double.isNaN(cx) ? 0.5 : Math.max(0, Math.min(1, cx));
        this.cy = Double.isNaN(cy) ? 0.5 : Math.max(0, Math.min(1, cy));
    }

    boolean fitted() {
        return zoom <= 1.001;
    }

    static PhotoView of(JSONObject m) {
        return new PhotoView(m.optDouble("zoom", 1), m.optDouble("cx", 0.5), m.optDouble("cy", 0.5));
    }

    JSONObject message(int index) throws JSONException {
        return new JSONObject().put("t", "photo_view").put("index", index)
                .put("zoom", round(zoom)).put("cx", round(cx)).put("cy", round(cy));
    }

    private static double round(double v) {
        return Math.round(v * 10000) / 10000.0;
    }

    /** Screen pixels per photo pixel: fitted, times the zoom. */
    static double scale(PhotoView v, int w, int h, int screenW, int screenH) {
        return Math.min((double) screenW / w, (double) screenH / h) * v.zoom;
    }

    /**
     * The same view kept inside the photo on a {@code screenW}×{@code screenH} screen: the centre no nearer an edge
     * than half of what is seen, and the middle along a side the photo does not fill.
     */
    PhotoView within(int w, int h, int screenW, int screenH) {
        double s = scale(this, w, h, screenW, screenH);
        return new PhotoView(zoom, clamp(cx, screenW / (s * w)), clamp(cy, screenH / (s * h)));
    }

    private static double clamp(double c, double seen) {
        if (seen >= 1) return 0.5;
        return Math.max(seen / 2, Math.min(1 - seen / 2, c));
    }

    /** What is seen, in the upright photo's pixels: {left, top, right, bottom}, within the photo. */
    static int[] seen(PhotoView v, int w, int h, int screenW, int screenH) {
        double s = scale(v, w, h, screenW, screenH);
        double hw = screenW / s / 2, hh = screenH / s / 2;
        double x = v.cx * w, y = v.cy * h;
        return new int[]{(int) Math.max(0, Math.floor(x - hw)), (int) Math.max(0, Math.floor(y - hh)),
                (int) Math.min(w, Math.ceil(x + hw)), (int) Math.min(h, Math.ceil(y + hh))};
    }

    /** Moved by fractions of what is seen ({@code dx} 1/3: a third of the screen to the right). */
    PhotoView pan(double dx, double dy, int w, int h, int screenW, int screenH) {
        return by(dx * screenW, dy * screenH, w, h, screenW, screenH);
    }

    /** Moved by screen pixels: a finger dragged left by 100 looks 100 screen pixels further right. */
    PhotoView by(double dxPx, double dyPx, int w, int h, int screenW, int screenH) {
        double s = scale(this, w, h, screenW, screenH);
        return new PhotoView(zoom, cx + dxPx / (s * w), cy + dyPx / (s * h)).within(w, h, screenW, screenH);
    }

    /** Zoomed by {@code factor} about the screen point {@code fx, fy}, which stays over the same spot of the photo. */
    PhotoView zoomAt(double factor, double fx, double fy, int w, int h, int screenW, int screenH) {
        double s = scale(this, w, h, screenW, screenH);
        double ix = cx + (fx - screenW / 2.0) / (s * w), iy = cy + (fy - screenH / 2.0) / (s * h);
        PhotoView z = new PhotoView(zoom * factor, cx, cy);
        double s2 = scale(z, w, h, screenW, screenH);
        return new PhotoView(z.zoom, ix - (fx - screenW / 2.0) / (s2 * w), iy - (fy - screenH / 2.0) / (s2 * h))
                .within(w, h, screenW, screenH);
    }

    /** OK on the remote: the next of {@link #STEPS}, round to fitted, about the same centre. */
    PhotoView next() {
        for (double z : STEPS) if (z > zoom + 0.01) return new PhotoView(z, cx, cy);
        return FIT;
    }

    /**
     * The largest power of two to divide the photo by for {@code scale} screen pixels per photo pixel and still have
     * a pixel for each of the screen's.
     */
    static int sample(double scale) {
        int s = 1;
        while (scale * s * 2 <= 1) s *= 2;
        return s;
    }

    /**
     * The same for a part {@code w}×{@code h} of the photo, halved again while that part would decode past
     * {@code maxSide} on a side: a panel with four times the menus' pixels would otherwise ask for a 7680-wide part.
     */
    static int sample(double scale, int w, int h, int maxSide) {
        int s = sample(scale);
        while (Math.max(w, h) / s > maxSide) s *= 2;
        return s;
    }

    /**
     * {@code r} = {l, t, r, b} of the upright photo, in the pixels of the file as stored ({@code rawW}×{@code rawH}),
     * which is turned by {@code rotation} degrees clockwise to stand upright (its EXIF orientation).
     */
    static int[] stored(int[] r, int rotation, int rawW, int rawH) {
        switch (rotation) {
            case 90: return new int[]{r[1], rawH - r[2], r[3], rawH - r[0]};
            case 180: return new int[]{rawW - r[2], rawH - r[3], rawW - r[0], rawH - r[1]};
            case 270: return new int[]{rawW - r[3], r[0], rawW - r[1], r[2]};
            default: return r.clone();
        }
    }

    boolean same(PhotoView o) {
        return o != null && Math.abs(zoom - o.zoom) < 1e-3 && Math.abs(cx - o.cx) < 1e-4 && Math.abs(cy - o.cy) < 1e-4;
    }

    @Override
    public String toString() {
        return zoom + "@" + cx + "," + cy;
    }
}
