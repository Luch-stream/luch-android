// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * How big a still screen (a photo, a PDF page, the pointer and the ink over them) is drawn. Many TVs draw their menus
 * at 1920x1080 and scale them up to a 3840x2160 panel: a view of the app's window gets only the menus' pixels, while a
 * SurfaceView's buffer is shown with its own (as a video is). {@link SharpStill} draws into such a buffer this size.
 * Plain Java, for JVM tests.
 */
final class Sharpness {
    /** Below this the menus' size: untried with Surface.lockHardwareCanvas on older TVs. */
    static final int MIN_SDK = 26;
    /** The longest side of a buffer or a decoded photo: what the decoders and every TV's GPU of note take. */
    static final int MAX_SIDE = 4096;

    /** The buffer, in pixels. */
    final int width, height;
    /** Buffer pixels per view pixel: the views' drawing is scaled by it. */
    final float scale;

    private Sharpness(int width, int height, float scale) {
        this.width = width;
        this.height = height;
        this.scale = scale;
    }

    /**
     * The buffer for a view of {@code viewW}×{@code viewH} on a screen whose menus are {@code uiW}×{@code uiH} (as it
     * stands now) and whose mode is {@code modeW}×{@code modeH} (physical, in the screen's natural orientation); null
     * to stay at the menus' size: no more pixels to gain, an older Android, a low-RAM device (three 3840x2160 buffers
     * are about 100 MB), or a GPU that takes no more than that ({@code maxTexture} 0: unknown).
     */
    static Sharpness of(int viewW, int viewH, int uiW, int uiH, int modeW, int modeH, int sdk, boolean lowRam,
            int maxTexture) {
        if (sdk < MIN_SDK || lowRam || viewW <= 0 || viewH <= 0 || uiW <= 0 || uiH <= 0 || modeW <= 0 || modeH <= 0) {
            return null;
        }
        int[] mode = upright(modeW, modeH, uiW, uiH);
        double k = Math.min((double) mode[0] / uiW, (double) mode[1] / uiH);
        int cap = Math.min(MAX_SIDE, maxTexture);
        k = Math.min(k, (double) cap / Math.max(viewW, viewH));
        int w = (int) Math.floor(viewW * k + 1e-6), h = (int) Math.floor(viewH * k + 1e-6);
        if (k <= 1.01 || w <= viewW || h <= viewH) return null;
        return new Sharpness(w, h, (float) w / viewW);
    }

    /**
     * The physical mode {@code w}×{@code h} turned the way the screen stands now ({@code curW}×{@code curH}): a mode is
     * in the screen's natural orientation, the menus' size in the one it is held in.
     */
    static int[] upright(int w, int h, int curW, int curH) {
        boolean turned = (w > h) != (curW > curH) && w != h && curW != curH;
        return turned ? new int[]{h, w} : new int[]{w, h};
    }

    /** The longest side a photo is decoded at for a screen whose longest side is {@code uiSide}, drawn {@code scale} times. */
    static int photoSide(int uiSide, float scale) {
        return Math.min(MAX_SIDE, Math.round(uiSide * Math.max(1f, scale)) * 3 / 2);
    }
}
