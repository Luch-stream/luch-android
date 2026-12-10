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
    /**
     * The least gain each way worth a second screen's memory: 1920x1080 menus on a 2400x1350 mode or more. A sixth more
     * (a GPU stopping at 2048) is no sharpness anyone sees from the sofa.
     */
    static final double MIN_GAIN = 1.25;
    /**
     * The least memory (ActivityManager.MemoryInfo.totalMem) for a still screen at the panel's size: at 4K it holds
     * about 300 MB at its peak (three 33 MB buffers, the photo decoded for the panel, the one fading out), against about
     * 165 MB at the menus' size, and Android's bitmaps live outside the app's heap limit since 8, so nothing else bounds
     * them. A 3 GB TV reads about 2.7 GB here (the kernel keeps some), a 2 GB one about 1.8: 2.5 GB tells them apart.
     */
    static final long MIN_TOTAL_MEM = 2560L << 20;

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
     * to stay at the menus' size: less than {@link #MIN_GAIN} to gain, an older Android, a low-RAM device or one with
     * less than {@link #MIN_TOTAL_MEM} ({@code totalMem} 0: unknown), or a GPU that takes no more than that
     * ({@code maxTexture} 0: unknown).
     */
    static Sharpness of(int viewW, int viewH, int uiW, int uiH, int modeW, int modeH, int sdk, boolean lowRam,
            long totalMem, int maxTexture) {
        if (sdk < MIN_SDK || lowRam || totalMem < MIN_TOTAL_MEM || viewW <= 0 || viewH <= 0 || uiW <= 0 || uiH <= 0
                || modeW <= 0 || modeH <= 0) {
            return null;
        }
        int[] mode = upright(modeW, modeH, uiW, uiH);
        double k = Math.min((double) mode[0] / uiW, (double) mode[1] / uiH);
        int cap = Math.min(MAX_SIDE, maxTexture);
        k = Math.min(k, (double) cap / Math.max(viewW, viewH));
        int w = (int) Math.floor(viewW * k + 1e-6), h = (int) Math.floor(viewH * k + 1e-6);
        if (k < MIN_GAIN - 1e-9 || w <= viewW || h <= viewH) return null;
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

    /**
     * Whether a {@link SharpStill} is made at all for a screen whose menus are {@code uiW}×{@code uiH}: decided before
     * layout, from the display alone. Where it is not, nothing changes (no SurfaceView, so the window is not made
     * translucent for one).
     */
    static boolean worth(int uiW, int uiH, int modeW, int modeH, int sdk, boolean lowRam, long totalMem, int maxTexture) {
        return of(uiW, uiH, uiW, uiH, modeW, modeH, sdk, lowRam, totalMem, maxTexture) != null;
    }

    /** Brighter than this (0..255) is something drawn; the copy of it is looked for at {@link #SEEN}. */
    private static final int LIT = 24, SEEN = 8;

    /**
     * Whether the screen shows the still screen's first frame: {@code drawn} is what it drew, small, {@code copied}
     * what PixelCopy read back of the SurfaceView, the same size. TRUE: something bright was drawn and nothing at all
     * shows (the buffer never reached the screen: a driver that takes the SurfaceView but shows black); FALSE: it
     * shows; null when it cannot be told (a black picture drawn, nothing copied).
     */
    static Boolean blank(int[] drawn, int[] copied) {
        if (drawn == null || copied == null || drawn.length == 0 || drawn.length != copied.length) return null;
        int lit = 0;
        for (int p : drawn) if (luma(p) > LIT) lit++;
        if (lit * 100 < drawn.length) return null;   // under 1% bright: a black screen is what it should look like
        for (int p : copied) if (luma(p) > SEEN) return Boolean.FALSE;
        return Boolean.TRUE;
    }

    /** The first frame's check: this long after it was posted, again this long after one that could not tell. */
    static final long CHECK_AFTER_MS = 400;
    /** Checks of the first frame before the try ends with no verdict. */
    static final int CHECK_TRIES = 5;
    /** Tries that end with no verdict on one screen before it stops trying (content that stays dark). */
    static final int UNTOLD_TRIES = 3;

    /** What follows a check of the first frame. */
    enum Next {
        /** The picture shows: no more checks in this process, the try over. */
        SHOWS,
        /** Black where something bright was drawn: the window's size on this firmware. */
        FAIL,
        /** It could not be told: asked again {@link #CHECK_AFTER_MS} later. */
        AGAIN,
        /** Not told after the last: the try over, nothing kept against the firmware; the next frame tries again. */
        UNTOLD
    }

    /**
     * After check number {@code tries} (from 1) with {@code blank} as {@link #blank} gave it (null: not told). A try
     * left open waits for no frame: while it is open, any death of the process counts against the firmware for good.
     */
    static Next afterCheck(Boolean blank, int tries) {
        if (blank == Boolean.TRUE) return Next.FAIL;
        if (blank == Boolean.FALSE) return Next.SHOWS;
        return tries >= CHECK_TRIES ? Next.UNTOLD : Next.AGAIN;
    }

    private static int luma(int argb) {
        int r = (argb >> 16) & 0xff, g = (argb >> 8) & 0xff, b = argb & 0xff;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    /** The longest side a photo is decoded at for a screen whose longest side is {@code uiSide}, drawn {@code scale} times. */
    static int photoSide(int uiSide, float scale) {
        return Math.min(MAX_SIDE, Math.round(uiSide * Math.max(1f, scale)) * 3 / 2);
    }
}
