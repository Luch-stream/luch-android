// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** A decoder's sound made stereo at the screen stream's rate. */
public class PcmFitTest {
    private static byte[] le(int... s) {
        byte[] b = new byte[s.length * 2];
        for (int i = 0; i < s.length; i++) {
            b[2 * i] = (byte) s[i];
            b[2 * i + 1] = (byte) (s[i] >> 8);
        }
        return b;
    }

    private static int[] samples(byte[] b) {
        int[] s = new int[b.length / 2];
        for (int i = 0; i < s.length; i++) s[i] = (short) ((b[2 * i] & 0xff) | (b[2 * i + 1] << 8));
        return s;
    }

    @Test
    public void stereoAtTheSameRateIsAsItIs() {
        byte[] in = le(1, -2, 300, -32768, 32767, 0);
        assertArrayEquals(in, new PcmFit(2, 48000, 48000).fit(in, 0, in.length));
    }

    @Test
    public void monoIsDoubledAndAnOffsetIsKept() {
        byte[] in = le(9, 100, -100);
        assertArrayEquals(new int[] {100, 100, -100, -100}, samples(new PcmFit(1, 48000, 48000).fit(in, 2, 4)));
    }

    @Test
    public void fivePointOneIsDownmixedWithoutTheLfeAndClipped() {
        // FL FR FC LFE BL BR
        byte[] in = le(1000, 2000, 1000, 30000, 1000, -1000, 30000, 30000, 30000, 0, 0, 0);
        int[] out = samples(new PcmFit(6, 48000, 48000).fit(in, 0, in.length));
        // 1000 + 707.1 + 707.1 = 2414; 2000 + 707.1 - 707.1 = 2000
        assertArrayEquals(new int[] {2414, 2000, 32767, 32767}, out);
    }

    @Test
    public void anotherRateIsResampledAcrossChunks() {
        PcmFit f = new PcmFit(2, 44100, 48000);
        int frames = 0;
        for (int k = 0; k < 10; k++) {
            short[] tone = new short[441 * 2];
            byte[] in = new byte[tone.length * 2];
            for (int i = 0; i < 441; i++) {
                int v = (int) (8000 * Math.sin(2 * Math.PI * 1000 * (k * 441 + i) / 44100.0));
                in[4 * i] = (byte) v;
                in[4 * i + 1] = (byte) (v >> 8);
                in[4 * i + 2] = (byte) v;
                in[4 * i + 3] = (byte) (v >> 8);
            }
            frames += f.fit(in, 0, in.length).length / 4;
        }
        // 100 ms in at 44.1 kHz: about 4800 frames out at 48 kHz, less the resampler's look-ahead
        assertTrue("got " + frames, frames > 4700 && frames <= 4800);
        assertEquals(48000, f.outRate());
    }
}
