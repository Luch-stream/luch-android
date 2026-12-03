// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

/**
 * Lengthens sound by whole pitch periods, for a playout delay that rose: the last period of what was just played,
 * found by autocorrelation, repeated k times so that k periods come close to the time wanted. Its first frame follows
 * the sound's last as the sound's own period does, and its last frame is the sound's last, so what comes next joins
 * as it would have: no step, no fade, and the wave stays in phase. The remainder (under half a period) is the rate
 * regulator's. Whole 5 ms frames would not do: 5 ms is no whole number of periods of most tones. Pure code on 16-bit
 * interleaved PCM.
 */
public final class Stretch {
    private Stretch() {
    }

    static final double MIN_PERIOD_S = 0.0025, MAX_PERIOD_S = 0.020, WINDOW_S = 0.005, MAX_S = 0.060;
    /** Below this correlation the sound has no period to repeat (noise, a chord that does not repeat soon enough). */
    static final double MIN_CORRELATION = 0.6;

    static int historyFrames(int rate) {
        return (int) Math.ceil((MAX_PERIOD_S + WINDOW_S) * rate);
    }

    static int maxFrames(int rate) {
        return (int) (MAX_S * rate);
    }

    /**
     * About {@code want} frames to put in after the history (a ring of {@link #historyFrames} frames whose next write
     * is at {@code pos}), or null when it has no period. Silence gives silence.
     */
    static short[] make(short[] hist, int pos, int channels, int rate, int want) {
        int n = hist.length / channels;
        double[] m = new double[n];
        double energy = 0;
        for (int i = 0; i < n; i++) {
            int at = ((pos + i) % n) * channels;
            double v = 0;
            for (int c = 0; c < channels; c++) v += hist[at + c];
            m[i] = v / channels;
        }
        int w = (int) (WINDOW_S * rate), minP = (int) (MIN_PERIOD_S * rate), maxP = Math.min(n - w, (int) (MAX_PERIOD_S * rate));
        for (int i = n - w; i < n; i++) energy += m[i] * m[i];
        if (energy / w < 1) return new short[Math.max(0, want) * channels];   // silence: more of it
        double[] corr = new double[maxP + 1];
        double best = -1;
        for (int p = minP; p <= maxP; p++) {
            double ab = 0, bb = 0;
            for (int i = n - w; i < n; i++) {
                ab += m[i] * m[i - p];
                bb += m[i - p] * m[i - p];
            }
            corr[p] = bb <= 0 ? 0 : ab / Math.sqrt(energy * bb);
            best = Math.max(best, corr[p]);
        }
        if (best < MIN_CORRELATION) return null;
        // Of the periods nearly as good as the best, the one whose multiple comes closest to the time wanted.
        int period = -1, k = 0;
        long miss = Long.MAX_VALUE;
        for (int p = minP; p <= maxP; p++) {
            if (corr[p] < Math.max(MIN_CORRELATION, best - 0.001)) continue;
            int kk = Math.max(1, (int) Math.round(want / (double) p));
            long d = Math.abs((long) kk * p - want);
            if (d < miss) {
                miss = d;
                period = p;
                k = kk;
            }
        }
        short[] out = new short[k * period * channels];
        for (int i = 0; i < k * period; i++) {
            int at = ((pos + n - period + (i % period)) % n) * channels;
            System.arraycopy(hist, at, out, i * channels, channels);
        }
        return out;
    }
}
