// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Photos, pages, the pointer and the ink at the panel's own resolution: when a still screen is drawn into a buffer
 * bigger than the menus' size, how big, and when it stays at the menus' size.
 */
public class SharpnessTest {
    private static final int SDK = 30, TEX = 8192;
    /** A TV with 4 GB. */
    private static final long RAM = 4L << 30;

    @Test
    public void aTvDrawingItsMenusAt1080pOnA4kPanelGetsA4kBuffer() {
        // Horizon 20 Pro: wm size 1920x1080, its only mode 3840x2160@60.
        Sharpness s = Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, RAM, TEX);
        assertNotNull(s);
        assertEquals(3840, s.width);
        assertEquals(2160, s.height);
        assertEquals(2f, s.scale, 1e-6);
    }

    @Test
    public void noOverrideNoBuffer() {
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 1920, 1080, SDK, false, RAM, TEX));
        assertNull(Sharpness.of(3840, 2160, 3840, 2160, 3840, 2160, SDK, false, RAM, TEX));
    }

    @Test
    public void aLowRamDeviceStaysAtTheMenusSize() {
        // Three 3840x2160 buffers are about 100 MB.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, true, RAM, TEX));
    }

    @Test
    public void olderAndroidStaysAtTheMenusSize() {
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, Sharpness.MIN_SDK - 1, false, RAM, TEX));
        assertNotNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, Sharpness.MIN_SDK, false, RAM, TEX));
    }

    @Test
    public void aPhoneOnItsSideTurnsTheModeLikeTheScreen() {
        // A phone drawing at 1008x2244 with a 1344x2992 panel (modes are in the natural, upright orientation).
        Sharpness side = Sharpness.of(2244, 1008, 2244, 1008, 1344, 2992, SDK, false, RAM, TEX);
        assertNotNull(side);
        assertEquals(2992, side.width);
        assertEquals(1344, side.height);
        Sharpness upright = Sharpness.of(1008, 2244, 1008, 2244, 1344, 2992, SDK, false, RAM, TEX);
        assertNotNull(upright);
        assertEquals(1344, upright.width);
        assertEquals(2992, upright.height);
    }

    @Test
    public void aViewSmallerThanTheScreenIsScaledTheSameWay() {
        Sharpness s = Sharpness.of(1920, 1000, 1920, 1080, 3840, 2160, SDK, false, RAM, TEX);
        assertNotNull(s);
        assertEquals(3840, s.width);
        assertEquals(2000, s.height);
    }

    @Test
    public void neverLargerThanTheGpuTakes() {
        // A GPU whose textures stop at 2560: as big as it takes, still more than the menus' size.
        Sharpness s = Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, RAM, 2560);
        assertNotNull(s);
        assertEquals(2560, s.width);
        assertEquals(1440, s.height);
        // 2048: a sixth more pixels each way is no sharpness anyone sees, for a whole second screen's memory.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, RAM, 2048));
        // Not even that: the menus' size.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, RAM, 1920));
        // Unknown (the GPU could not be asked): the menus' size.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, RAM, 0));
    }

    @Test
    public void an8kPanelIsCappedAt4096() {
        Sharpness s = Sharpness.of(1920, 1080, 1920, 1080, 7680, 4320, SDK, false, RAM, 16384);
        assertNotNull(s);
        assertEquals(4096, s.width);
        assertEquals(2304, s.height);
    }

    @Test
    public void aGainUnderAQuarterIsNotWorthTheBuffer() {
        // 1920x1080 menus on a 2160x1215 mode (k 1.125), and on a 2400x1350 one (k 1.25: the least that counts).
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 2160, 1215, SDK, false, RAM, TEX));
        assertNotNull(Sharpness.of(1920, 1080, 1920, 1080, 2400, 1350, SDK, false, RAM, TEX));
        // 2560x1440 menus on a 4K panel: 1.5, worth it.
        assertNotNull(Sharpness.of(2560, 1440, 2560, 1440, 3840, 2160, SDK, false, RAM, TEX));
    }

    @Test
    public void lessThanThreeGigabytesStaysAtTheMenusSize() {
        // The still screen at 4K holds about 300 MB at its peak (three buffers, the photo, the one fading out) against
        // about 165 MB at the menus' size: a 2 GB TV is not asked for it.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, 2L << 30, TEX));
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, Sharpness.MIN_TOTAL_MEM - 1, TEX));
        // The kernel keeps some of a 3 GB TV's memory for itself: MemoryInfo.totalMem reads about 2.7 GB.
        assertNotNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, (3L << 30) - (300L << 20), TEX));
        // Unknown: the menus' size.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, 0, TEX));
    }

    @Test
    public void worthMakingOnlyWhereTheModeHasMorePixels() {
        // The SurfaceView itself (a window made translucent for it) only where it can gain: decided before layout.
        assertTrue(Sharpness.worth(1920, 1080, 3840, 2160, SDK, false, RAM, TEX));
        assertTrue(!Sharpness.worth(1920, 1080, 1920, 1080, SDK, false, RAM, TEX));
        assertTrue(!Sharpness.worth(3840, 2160, 3840, 2160, SDK, false, RAM, TEX));
        assertTrue(!Sharpness.worth(1920, 1080, 3840, 2160, Sharpness.MIN_SDK - 1, false, RAM, TEX));
        assertTrue(!Sharpness.worth(1920, 1080, 3840, 2160, SDK, true, RAM, TEX));
        assertTrue(!Sharpness.worth(1920, 1080, 3840, 2160, SDK, false, 2L << 30, TEX));
    }

    @Test
    public void aBlackCopyOfAPictureIsAFailure() {
        int grey = 0xff303034, black = 0xff000000, white = 0xffffffff;
        int[] page = fill(64 * 36, grey);
        // The page's grey drawn, black on the screen: the buffer never showed.
        assertEquals(Boolean.TRUE, Sharpness.blank(page, fill(64 * 36, black)));
        // As drawn (or close: scaled, filtered).
        assertEquals(Boolean.FALSE, Sharpness.blank(page, fill(64 * 36, 0xff2e2e30)));
        // A black screen drawn (no photo yet, a black photo): nothing to tell by.
        assertNull(Sharpness.blank(fill(64 * 36, black), fill(64 * 36, black)));
        // A bright part of a mostly black photo is enough to tell.
        int[] dark = fill(64 * 36, black);
        for (int i = 0; i < 100; i++) dark[i] = white;
        assertEquals(Boolean.TRUE, Sharpness.blank(dark, fill(64 * 36, black)));
        int[] shown = fill(64 * 36, black);
        for (int i = 0; i < 100; i++) shown[i] = 0xffe0e0e0;
        assertEquals(Boolean.FALSE, Sharpness.blank(dark, shown));
        // Nothing copied: nothing to tell by.
        assertNull(Sharpness.blank(page, new int[0]));
    }

    private static int[] fill(int n, int argb) {
        int[] a = new int[n];
        java.util.Arrays.fill(a, argb);
        return a;
    }

    @Test
    public void noSizeYetNoBuffer() {
        assertNull(Sharpness.of(0, 0, 1920, 1080, 3840, 2160, SDK, false, RAM, TEX));
        assertNull(Sharpness.of(1920, 1080, 0, 0, 3840, 2160, SDK, false, RAM, TEX));
    }

    @Test
    public void photosAreDecodedForThePanel() {
        // At the menus' size as before: one and a half screens.
        assertEquals(2880, Sharpness.photoSide(1920, 1f));
        // On a 4K panel: as much as the decoder's cap allows.
        assertEquals(4096, Sharpness.photoSide(1920, 2f));
        assertEquals(1920, Sharpness.photoSide(1280, 1f));
    }

    @Test
    public void documentPagesAreDrawnForThePanelInTheSameMemory() {
        int ui = 1920 * 1080;
        // A4 fitted on a 4K panel: twice the pixels each way of the 1080p page.
        assertArrayEquals(new int[]{1526, 2160}, DocActivity.target(595, 842, 3840, 2160, false, 4L * ui));
        // By its width: no more pixels than four 1080p screens, as before, so still sharper than 1080p.
        int[] wide = DocActivity.target(595, 842, 3840, 2160, true, 4L * ui);
        assertTrue((long) wide[0] * wide[1] <= 4L * ui + 4000);
        assertTrue(wide[0] > 1920);
    }

    /**
     * The first frame's check: a verdict ends the try at once; one that cannot tell (a dark picture, PixelCopy failing)
     * is asked again, and after the last try the try ends with no verdict. Never left open: while it is, any death of
     * the process counts against the firmware for good.
     */
    @Test
    public void aCheckThatCannotTellIsAskedAgainThenGivenUp() {
        assertEquals(Sharpness.Next.FAIL, Sharpness.afterCheck(Boolean.TRUE, 1));
        assertEquals(Sharpness.Next.SHOWS, Sharpness.afterCheck(Boolean.FALSE, 1));
        for (int tries = 1; tries < Sharpness.CHECK_TRIES; tries++) {
            assertEquals("try " + tries, Sharpness.Next.AGAIN, Sharpness.afterCheck(null, tries));
        }
        assertEquals(Sharpness.Next.UNTOLD, Sharpness.afterCheck(null, Sharpness.CHECK_TRIES));
        assertEquals(Sharpness.Next.UNTOLD, Sharpness.afterCheck(null, Sharpness.CHECK_TRIES + 1));
        // A verdict on the last try still counts.
        assertEquals(Sharpness.Next.FAIL, Sharpness.afterCheck(Boolean.TRUE, Sharpness.CHECK_TRIES));
        // The longest a try stays open after the first frame: the tries, a moment apart.
        assertTrue(Sharpness.CHECK_TRIES * Sharpness.CHECK_AFTER_MS <= 3_000);
    }
}
