// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 48 kHz to an output at 44.1 kHz: the same tone, as loud, clean, and without a seam between calls. */
public class ResamplerTest {
    private static short[] sine(double f, int rate, int frames) {
        short[] s = new short[2 * frames];
        for (int i = 0; i < frames; i++) {
            short v = (short) Math.round(8000 * Math.sin(2 * Math.PI * f * i / rate));
            s[2 * i] = v;
            s[2 * i + 1] = (short) -v;
        }
        return s;
    }

    @Test
    public void aToneComesOutAtTheNewRateCleanAndInOnePiece() {
        short[] in = sine(997, 48000, 48000);
        Resampler r = new Resampler(48000, 44100, 2);
        short[] out = new short[2 * r.maxOut(48000)];
        // In 5 ms pieces, as the playout writes.
        int n = 0;
        short[] piece = new short[480];
        short[] got = new short[2 * r.maxOut(240)];
        for (int at = 0; at < 48000; at += 240) {
            System.arraycopy(in, 2 * at, piece, 0, 480);
            int k = r.process(piece, 240, got);
            System.arraycopy(got, 0, out, 2 * n, 2 * k);
            n += k;
        }
        assertEquals(44100, n, 20);
        // Fit the expected tone at 44.1 kHz past the filter's start: what is left is the error.
        int from = 1000, to = n - 100;
        double cc = 0, ss = 0, cs = 0, xc = 0, xs = 0, xx = 0;
        for (int i = from; i < to; i++) {
            double c = Math.cos(2 * Math.PI * 997 * i / 44100.0), s = Math.sin(2 * Math.PI * 997 * i / 44100.0);
            double x = out[2 * i];
            cc += c * c;
            ss += s * s;
            cs += c * s;
            xc += x * c;
            xs += x * s;
            xx += x * x;
        }
        double det = cc * ss - cs * cs, a = (xc * ss - xs * cs) / det, b = (xs * cc - xc * cs) / det;
        double resid = xx - a * xc - b * xs;
        double amp = Math.hypot(a, b);
        assertEquals(8000, amp, 40);
        double thdn = 10 * Math.log10(resid / (to - from) / (amp * amp / 2));
        assertTrue("THD+N " + thdn + " dB", thdn < -60);
        assertEquals("the other channel follows", -out[2 * 2000], out[2 * 2000 + 1], 1);
    }

    @Test
    public void piecesMakeTheSameAsOneCall() {
        short[] in = sine(3000, 48000, 4800);
        Resampler whole = new Resampler(48000, 44100, 2), cut = new Resampler(48000, 44100, 2);
        short[] a = new short[2 * whole.maxOut(4800)];
        int na = whole.process(in, 4800, a);
        short[] b = new short[a.length + 64];
        int nb = 0;
        short[] got = new short[2 * cut.maxOut(1000)];
        for (int at = 0; at < 4800; at += 160) {
            int k = cut.process(java.util.Arrays.copyOfRange(in, 2 * at, 2 * at + 320), 160, got);
            System.arraycopy(got, 0, b, 2 * nb, 2 * k);
            nb += k;
        }
        assertEquals(na, nb);
        assertArrayEquals(java.util.Arrays.copyOf(a, 2 * na), java.util.Arrays.copyOf(b, 2 * nb));
    }
}
