// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** The click detector tells a step in the tone from a fade to silence. */
public class CracklesTest {
    static final int RATE = 48000;

    static double[] tone(int n) {
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = Crackles.tone(i, RATE) / 32768.0;
        return x;
    }

    @Test
    public void aCleanToneHasNothing() {
        Crackles c = Crackles.of(tone(3 * RATE), RATE);
        assertEquals(c.toString(), 0, c.clicks.size());
        assertEquals(c.toString(), 0, c.gaps.size());
    }

    @Test
    public void aJumpInPhaseIsAClick() {
        double[] x = tone(3 * RATE);
        // 2 ms of the tone left out at 1.5 s: the wave jumps.
        for (int i = 3 * RATE / 2; i < x.length; i++) x[i] = Crackles.tone(i + 96, RATE) / 32768.0;
        Crackles c = Crackles.of(x, RATE);
        assertEquals(c.toString(), 1, c.clicks.size());
    }

    @Test
    public void aCutToSilenceIsAHardGapAndAFadeASoftOne() {
        double[] cut = tone(3 * RATE), faded = tone(3 * RATE);
        int at = 3 * RATE / 2, quiet = 2400, fade = 240;
        for (int i = at; i < at + quiet; i++) cut[i] = faded[i] = 0;
        // 5 ms down before it and 5 ms up after it.
        for (int k = 0; k < fade; k++) {
            faded[at - fade + k] *= 1 - (k + 1) / (double) fade;
            faded[at + quiet + k] *= (k + 1) / (double) fade;
        }
        Crackles c = Crackles.of(cut, RATE);
        assertEquals(c.toString(), 1, c.gaps.size());
        assertEquals(c.toString(), 0, c.softGaps());
        Crackles f = Crackles.of(faded, RATE);
        assertEquals(f.toString(), 0, f.clicks.size());
        assertEquals(f.toString(), 1, f.gaps.size());
        assertEquals(f.toString(), 1, f.softGaps());
    }
}
