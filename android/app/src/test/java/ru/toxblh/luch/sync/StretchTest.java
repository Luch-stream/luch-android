// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Random;

import org.junit.Test;

/** A rise of D is taken as whole periods of the tone, in phase: no step in the wave, no fade, no resync. */
public class StretchTest {
    static final int RATE = 48000;
    static final double HZ = 997, AMP = 8000;

    static short s(long n) {
        return (short) Math.round(AMP * Math.sin(2 * Math.PI * HZ * n / RATE));
    }

    @Test
    public void periodsOfASineGoOnInPhase() {
        int hf = Stretch.historyFrames(RATE);
        short[] hist = new short[hf * 2];
        for (int i = 0; i < hf; i++) hist[2 * i] = hist[2 * i + 1] = s(i);
        int want = 7 * RATE / 1000;   // 7 ms, not a whole number of 997 Hz periods
        short[] out = Stretch.make(hist, 0, 2, RATE, want);
        int k = out.length / 2;
        assertTrue("got " + k, Math.abs(k - want) <= 25);   // within half a period
        // In phase: the inserted sound is the sine going on (up to the period's rounding), and its end is the
        // history's end, so the next chunk joins as it would have.
        for (int i = 0; i < k; i++) assertEquals("frame " + i, s(hf + i), out[2 * i], 300);
        assertEquals(hist[2 * (hf - 1)], out[2 * (k - 1)]);
    }

    @Test
    public void noiseHasNoPeriodAndSilenceStaysSilent() {
        int hf = Stretch.historyFrames(RATE);
        short[] hist = new short[hf * 2];
        Random r = new Random(1);
        for (int i = 0; i < hist.length; i++) hist[i] = (short) (r.nextGaussian() * 4000);
        assertNull(Stretch.make(hist, 0, 2, RATE, 480));
        short[] zero = Stretch.make(new short[hf * 2], 0, 2, RATE, 480);
        assertEquals(960, zero.length);
    }

    /** Through the playout: a sine, D up 7 ms mid-way; the output has no step and no resync. */
    @Test
    public void aRiseOfDIsAStretchNotAResync() {
        AudioPlayout p = new AudioPlayout(RATE, 2);
        Out out = new Out();
        long d = 30_000;
        long seq = 0;
        for (long t = 0; t < 3_000_000; t += 1000) {
            out.now = t;
            while (seq * 5000 <= t + 20_000) {
                short[] pcm = new short[480];
                for (int i = 0; i < 240; i++) pcm[2 * i] = pcm[2 * i + 1] = s(seq * 240 + i);
                p.push(seq, 1_000_000 + seq * 5000, seq >= 300 ? d + 7_000 : d, pcm);
                seq++;
            }
            p.fill(out, t * 1000, 960, x -> (x - 1_000_000) * 1000, 0);
        }
        assertEquals(0, p.hardResyncs());
        assertEquals(1, p.stretches());
        // No step: the second difference of a 997 Hz sine at 48 kHz is at most AMP·(2π·997/48000)² ≈ 136.
        int worst = 0, at = -1;
        for (int i = 2 * RATE / 10; i + 1 < out.n; i++) {
            int dd = Math.abs(out.pcm[i + 1] - 2 * out.pcm[i] + out.pcm[i - 1]);
            if (dd > worst) {
                worst = dd;
                at = i;
            }
        }
        assertTrue("step " + worst + " at frame " + at, worst < 400);
    }

    /** An output that plays 48 frames a ms and keeps what it played (left channel). */
    static final class Out implements AudioPlayout.Output {
        long now, start = -1, written;
        final short[] pcm = new short[RATE * 4];
        int n;

        long played() {
            return start < 0 ? 0 : Math.min(written, (now - start) * RATE / 1_000_000);
        }

        @Override
        public long hearNs() {
            return (now + (written - played()) * 1_000_000L / RATE) * 1000;
        }

        @Override
        public int buffered() {
            return (int) (written - played());
        }

        @Override
        public int write(short[] w, int frames) {
            if (start < 0) start = now;
            for (int i = 0; i < frames && n < pcm.length; i++) pcm[n++] = w[2 * i];
            written += frames;
            return frames;
        }

        @Override
        public double framesPerSecond() {
            return RATE;
        }

        @Override
        public boolean ready() {
            return true;
        }
    }
}
