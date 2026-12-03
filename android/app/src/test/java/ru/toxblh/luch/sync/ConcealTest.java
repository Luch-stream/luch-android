// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** A lost chunk of sound is stood in for by a fade, not a click. */
public class ConcealTest {
    /** 5 ms of a full-scale-ish 440 Hz sine, stereo, as chunk {@code seq} of a stream. */
    private static short[] sine(long seq) {
        short[] pcm = new short[480];
        for (int i = 0; i < 240; i++) {
            short v = (short) (20000 * Math.sin(2 * Math.PI * 440 * (seq * 240 + i) / 48000.0));
            pcm[2 * i] = v;
            pcm[2 * i + 1] = v;
        }
        return pcm;
    }

    /** The largest step between neighbouring frames of the left channel. */
    private static int maxStep(java.util.List<Short> heard, int from) {
        int max = 0;
        for (int i = Math.max(1, from); i < heard.size(); i++) max = Math.max(max, Math.abs(heard.get(i) - heard.get(i - 1)));
        return max;
    }

    /** 440 Hz at 20000: at most 2π·440·20000/48000 ≈ 1152 from one frame to the next. */
    private static final int SINE_STEP = 1152;

    @Test
    public void theFadesStartAndEndWhereTheSoundIs() {
        short[] last = {100, -100, 200, -200, 300, -300};   // three stereo frames
        short[] out = new short[8];
        Conceal.tail(last, 3, 2, out, 4, 2);
        // Backwards from the last frame: nearly all of it first, then less, then nothing.
        assertTrue(out[0] > 200 && out[0] <= 300 && out[1] == -out[0]);
        assertTrue(out[2] > 0 && out[2] < 200);
        assertArrayEquals(new short[] {0, 0, 0, 0}, java.util.Arrays.copyOfRange(out, 4, 8));
    }

    /** The playout: the chunk that never came is the sound before it fading out, not a hole after a step. */
    @Test
    public void theScheduledPlayoutFadesOverALostChunk() {
        AudioPlayoutTest.Ideal out = new AudioPlayoutTest.Ideal();
        AudioPlayout p = new AudioPlayout(48000, 2);
        int lost = 0;
        for (long ms = 0, seq = 0; ms < 3_000; ms++) {
            out.now = ms * 1_000_000L;
            if (ms % 5 == 0) {
                if (seq % 50 == 25) lost++;
                else p.push(seq, ms * 1000 - 2000, 50_000, sine(seq));
                seq++;
            }
            p.fill(out, out.now, 960, s -> s * 1000, 0);
        }
        assertEquals(lost, p.concealed());
        assertEquals(0, p.hardResyncs());
        int start = 48000 / 2;   // after the start and its fade
        assertTrue("step " + maxStep(out.heard, start), maxStep(out.heard, start) <= SINE_STEP + 300);
    }
}
