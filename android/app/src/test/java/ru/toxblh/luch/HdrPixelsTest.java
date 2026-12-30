// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.*;

import org.junit.Test;

public class HdrPixelsTest {
    private static final float[] ONE = {1, 1, 1}, ZERO = {0, 0, 0};

    private static int[] grey(int argb, int gain, float max) {
        HdrPixels p = new HdrPixels(ONE, new float[]{max, max, max}, ONE, ZERO, ZERO, false);
        short[] a = new short[2], b = new short[2], uv = new short[2];
        int g = gain * 0x010101;
        p.rows(new int[]{argb, argb}, new int[]{argb, argb}, 2, 2, 0, new int[]{g}, 1, 1, a, b, uv);
        assertEquals(a[0], b[1]);
        return new int[]{a[0], uv[0], uv[1]};
    }

    @Test
    public void pqKnowsItsPoints() {
        assertEquals(0.5081, HdrPixels.pq(100), 0.0002);
        assertEquals(0.5807, HdrPixels.pq(203), 0.0002);
        assertEquals(0.7518, HdrPixels.pq(1000), 0.0002);
        assertEquals(1, HdrPixels.pq(10000), 1e-6);
    }

    @Test
    public void whiteIs203NitsAndTheGainMapLiftsIt() {
        assertArrayEquals(new int[]{(int) Math.round(64 + 876 * HdrPixels.pq(203)), 512, 512}, grey(-1, 0, 8));
        assertArrayEquals(new int[]{(int) Math.round(64 + 876 * HdrPixels.pq(203 * 8)), 512, 512}, grey(-1, 255, 8));
        assertArrayEquals(new int[]{64, 512, 512}, grey(0xFF000000, 255, 8));
    }

    @Test
    public void redLeansToCr() {
        int[] red = grey(0xFFFF0000, 0, 1);
        assertTrue(red[2] > 600 && red[1] < 512);
    }

    @Test
    public void aGainMapIsFoundByItsName() {
        byte[] with = "xx<x hdrgm:Version=\"1.0\"".getBytes(), not = "an Exif JPEG".getBytes();
        assertTrue(HdrPixels.said(with, with.length));
        assertFalse(HdrPixels.said(with, 8));
        assertFalse(HdrPixels.said(not, not.length));
    }

    @Test
    public void theReceiversLargestIsRead() {
        assertArrayEquals(new int[]{3840, 2160}, HdrPixels.max("3840x2160"));
        for (String no : new String[]{null, "", "0x0", "3840", "3840x2160@60", "999999x2160"}) assertNull(no, HdrPixels.max(no));
    }

    @Test
    public void sizesAreEvenAndNeverLarger() {
        assertArrayEquals(new int[]{2880, 2160}, HdrPixels.size(4080, 3060, 3840, 2160));
        assertArrayEquals(new int[]{1626, 2160}, HdrPixels.size(3072, 4080, 3840, 2160));
        assertArrayEquals(new int[]{640, 480}, HdrPixels.size(641, 481, 3840, 2160));
    }
}
