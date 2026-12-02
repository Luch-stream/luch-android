// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** A lost chunk of sound is stood in for by a fade, not a click: in a session played at once and in a group's playout. */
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
    public void chunksInOrderGoAsTheyAre() {
        Conceal c = new Conceal(48000, 2);
        for (long seq = 0; seq < 10; seq++) {
            short[] chunk = sine(seq);
            assertSame(chunk, c.next(seq, chunk));
        }
        assertEquals(0, c.concealed());
    }

    @Test
    public void aLostChunkIsAFadeAsLongAsItNotAStep() {
        Conceal c = new Conceal(48000, 2);
        java.util.List<Short> heard = new java.util.ArrayList<>();
        int stepWithout = 0;
        short[] lastWithout = null;
        for (long seq = 0; seq < 40; seq++) {
            if (seq == 17 || seq == 30 || seq == 31) {
                continue;   // lost on the way
            }
            short[] out = c.next(seq, sine(seq));
            for (int i = 0; i < out.length; i += 2) heard.add(out[i]);
            // What it was before: the next chunk straight after the last one, a jump in the wave.
            short[] raw = sine(seq);
            if (lastWithout != null) stepWithout = Math.max(stepWithout, Math.abs(raw[0] - lastWithout[lastWithout.length - 2]));
            lastWithout = raw;
        }
        assertEquals(3, c.concealed());
        // Time goes on: 37 chunks and 3 stood in for, 5 ms each.
        assertEquals(40 * 240, heard.size());
        assertTrue("step " + maxStep(heard, 0), maxStep(heard, 0) <= SINE_STEP + 300);
        assertTrue("without it the join jumps " + stepWithout, stepWithout > 4 * SINE_STEP);
    }

    @Test
    public void theStandInDiesAwayAndALongGapIsCapped() {
        Conceal c = new Conceal(48000, 2);
        c.next(0, sine(0));
        short[] out = c.next(1000, sine(1000));   // a second lost: no second of stand-in, 20 ms at most
        assertEquals((960 + 240) * 2, out.length);
        for (int i = 3 * 48 * 2; i < 960 * 2; i++) assertEquals("silent after the fade, at " + i, 0, out[i]);
        assertEquals(999, c.concealed());
    }

    @Test
    public void aChunkOlderThanTheLastIsDropped() {
        Conceal c = new Conceal(48000, 2);
        c.next(5, sine(5));
        assertNull(c.next(4, sine(4)));
        assertNull(c.next(5, sine(5)));
    }

    @Test
    public void theFadesStartAndEndWhereTheSoundIs() {
        short[] last = {100, -100, 200, -200, 300, -300};   // three stereo frames
        short[] out = new short[8];
        Conceal.tail(last, 3, 2, out, 4, 2);
        // Backwards from the last frame: nearly all of it first, then less, then nothing.
        assertTrue(out[0] > 200 && out[0] <= 300 && out[1] == -out[0]);
        assertTrue(out[2] > 0 && out[2] < 200);
        assertArrayEquals(new short[] {0, 0, 0, 0}, java.util.Arrays.copyOfRange(out, 4, 8));
        short[] in = {1000, 1000, 1000, 1000, 1000, 1000};
        Conceal.fadeIn(in, 0, 3, 2, 2);
        assertTrue(in[0] < in[2] && in[2] < 1000 && in[4] == 1000);
    }

    /** A group's playout: the chunk that never came is the sound before it fading out, not a hole after a step. */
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
