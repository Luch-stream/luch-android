// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * ControlService's sums, plain Java with a JVM test: where on the screen a position of the picture is (whole pixels,
 * so a continued stroke starts exactly where the last part ended), the swipe that scrolls by so much (from a point
 * with room for it), and the scrolling gathered while a swipe is still going (a new gesture would cancel it).
 */
final class ControlPlan {
    /** At most this part of the screen's shorter side in one swipe. */
    static final double MAX_SWIPE = 0.4;

    private ControlPlan() {
    }

    /** A position of the picture (0…1) as a whole pixel of a w × h screen. */
    static int[] px(double fx, double fy, int w, int h) {
        return new int[] {(int) Math.round(clamp01(fx) * (w - 1)), (int) Math.round(clamp01(fy) * (h - 1))};
    }

    static double clamp01(double v) {
        return Math.max(0, Math.min(1, v));
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /**
     * The swipe {x0, y0, x1, y1} (whole pixels) that scrolls the content by (dx, dy) dp, positive down / right: the
     * finger moves against it, a page down is a swipe up. It starts at the pointer (x, y), moved in as far as the
     * swipe needs room; null when it would not move at all (it would be a tap).
     */
    static int[] swipe(int x, int y, int w, int h, float density, double dx, double dy) {
        double max = MAX_SWIPE * Math.min(w, h);
        int mx = (int) Math.round(Math.max(-max, Math.min(max, dx * density)));
        int my = (int) Math.round(Math.max(-max, Math.min(max, dy * density)));
        if (mx == 0 && my == 0) return null;
        int x0 = clamp(x, Math.max(0, mx), Math.min(w - 1, w - 1 + mx));
        int y0 = clamp(y, Math.max(0, my), Math.min(h - 1, h - 1 + my));
        return new int[] {x0, y0, x0 - mx, y0 - my};
    }

    /**
     * Scrolling gathered between swipes: a swipe goes when none is in flight and the screen is free (no stroke), once
     * enough has gathered or the run ended; what comes meanwhile waits for it, nothing is lost.
     */
    static final class Scroll {
        final double step;
        private double x, y;
        private boolean flush, inFlight;

        Scroll(double stepDp) {
            this.step = stepDp;
        }

        /** More scrolling (dp); {@code end}: the run ended (a wheel notch, the fingers left): it all goes. */
        double[] add(double dx, double dy, boolean end, boolean free) {
            x += dx;
            y += dy;
            if (end) flush = true;
            return next(free);
        }

        /** The swipe to make now, or null. */
        double[] next(boolean free) {
            if (inFlight || !free || (x == 0 && y == 0)) return null;
            if (!flush && Math.hypot(x, y) < step) return null;
            double[] out = {x, y};
            x = y = 0;
            flush = false;
            inFlight = true;
            return out;
        }

        /** The swipe in flight ended (done, cancelled or refused): the next one, if any. */
        double[] done(boolean free) {
            inFlight = false;
            return next(free);
        }

        /** Everything let go: what was gathered is dropped. */
        void clear() {
            x = y = 0;
            flush = false;
        }

        boolean inFlight() {
            return inFlight;
        }
    }
}
