// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

/**
 * Sound from one sample rate to another (48 kHz to an output that runs at 44.1 kHz): a windowed sinc, 32 taps under a
 * Kaiser window, its phases tabulated and interpolated. A track opened at the output's own rate can take Android's fast
 * path (the low-latency mixer refuses a track it would have to resample), and this costs less than the mixer's own
 * resampler adds in delay. Streaming: the frames of one call join the next without a seam. Pure code on 16-bit
 * interleaved PCM.
 */
public final class Resampler {
    static final int HALF = 16, PHASES = 256;
    static final double BETA = 8.0;

    private final int channels;
    private final double step;   // input frames per output frame
    private final float[] table; // PHASES + 1 rows of 2·HALF taps
    private float[] in = new float[0];
    private int have;            // input frames held, the first HALF of them history
    private double pos;          // the next output's place in `in`, input frames

    public Resampler(int inRate, int outRate, int channels) {
        this.channels = channels;
        this.step = inRate / (double) outRate;
        double cutoff = Math.min(1.0, outRate / (double) inRate) * 0.95;
        table = new float[(PHASES + 1) * 2 * HALF];
        double i0b = bessel0(BETA);
        for (int ph = 0; ph <= PHASES; ph++) {
            double frac = ph / (double) PHASES;
            double sum = 0;
            for (int k = 0; k < 2 * HALF; k++) {
                double x = k - (HALF - 1) - frac;   // taps at in[i − HALF + 1 .. i + HALF] around i + frac
                double w = Math.abs(x) >= HALF ? 0 : bessel0(BETA * Math.sqrt(1 - (x / HALF) * (x / HALF))) / i0b;
                double s = x == 0 ? 1 : Math.sin(Math.PI * cutoff * x) / (Math.PI * cutoff * x);
                table[ph * 2 * HALF + k] = (float) (cutoff * s * w);
                sum += cutoff * s * w;
            }
            for (int k = 0; k < 2 * HALF; k++) table[ph * 2 * HALF + k] /= (float) sum;   // unity gain at DC
        }
        have = HALF - 1;   // silence before the first frame
        in = new float[64 * channels];
        pos = HALF - 1;
    }

    /** At most this many frames come out of {@code frames} in. */
    public int maxOut(int frames) {
        return (int) Math.ceil((frames + 2) / step) + 2;
    }

    /** Resamples {@code frames} frames of {@code src}; returns the frames written to {@code dst}. */
    public int process(short[] src, int frames, short[] dst) {
        if (in.length < (have + frames) * channels) in = java.util.Arrays.copyOf(in, 2 * (have + frames) * channels);
        for (int i = 0; i < frames * channels; i++) in[have * channels + i] = src[i];
        have += frames;
        int n = 0;
        while (pos + HALF < have) {
            int i = (int) pos;
            double f = (pos - i) * PHASES;
            int ph = (int) f;
            float t = (float) (f - ph);
            int a = ph * 2 * HALF, b = a + 2 * HALF;
            int base = i - HALF + 1;
            for (int c = 0; c < channels; c++) {
                float acc = 0;
                for (int k = 0; k < 2 * HALF; k++) {
                    float tap = table[a + k] + t * (table[b + k] - table[a + k]);
                    acc += tap * in[(base + k) * channels + c];
                }
                int v = Math.round(acc);
                dst[n * channels + c] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
            }
            n++;
            pos += step;
        }
        // Keep what the next outputs still reach back to.
        int drop = Math.max(0, (int) pos - HALF + 1);
        if (drop > 0) {
            System.arraycopy(in, drop * channels, in, 0, (have - drop) * channels);
            have -= drop;
            pos -= drop;
        }
        return n;
    }

    /** Input frames held and not yet played out: the filter's own delay, about HALF. */
    public double pendingFrames() {
        return have - pos;
    }

    private static double bessel0(double x) {
        double sum = 1, term = 1;
        for (int k = 1; k < 30; k++) {
            term *= (x / (2 * k)) * (x / (2 * k));
            sum += term;
        }
        return sum;
    }
}
