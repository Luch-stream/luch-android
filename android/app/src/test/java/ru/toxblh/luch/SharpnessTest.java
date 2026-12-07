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

    @Test
    public void aTvDrawingItsMenusAt1080pOnA4kPanelGetsA4kBuffer() {
        // Horizon 20 Pro: wm size 1920x1080, its only mode 3840x2160@60.
        Sharpness s = Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, TEX);
        assertNotNull(s);
        assertEquals(3840, s.width);
        assertEquals(2160, s.height);
        assertEquals(2f, s.scale, 1e-6);
    }

    @Test
    public void noOverrideNoBuffer() {
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 1920, 1080, SDK, false, TEX));
        assertNull(Sharpness.of(3840, 2160, 3840, 2160, 3840, 2160, SDK, false, TEX));
    }

    @Test
    public void aLowRamDeviceStaysAtTheMenusSize() {
        // Three 3840x2160 buffers are about 100 MB.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, true, TEX));
    }

    @Test
    public void olderAndroidStaysAtTheMenusSize() {
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, Sharpness.MIN_SDK - 1, false, TEX));
        assertNotNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, Sharpness.MIN_SDK, false, TEX));
    }

    @Test
    public void aPhoneOnItsSideTurnsTheModeLikeTheScreen() {
        // A phone drawing at 1008x2244 with a 1344x2992 panel (modes are in the natural, upright orientation).
        Sharpness side = Sharpness.of(2244, 1008, 2244, 1008, 1344, 2992, SDK, false, TEX);
        assertNotNull(side);
        assertEquals(2992, side.width);
        assertEquals(1344, side.height);
        Sharpness upright = Sharpness.of(1008, 2244, 1008, 2244, 1344, 2992, SDK, false, TEX);
        assertNotNull(upright);
        assertEquals(1344, upright.width);
        assertEquals(2992, upright.height);
    }

    @Test
    public void aViewSmallerThanTheScreenIsScaledTheSameWay() {
        Sharpness s = Sharpness.of(1920, 1000, 1920, 1080, 3840, 2160, SDK, false, TEX);
        assertNotNull(s);
        assertEquals(3840, s.width);
        assertEquals(2000, s.height);
    }

    @Test
    public void neverLargerThanTheGpuTakes() {
        // A GPU whose textures stop at 2048: as big as it takes, still more than the menus' size.
        Sharpness s = Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, 2048);
        assertNotNull(s);
        assertTrue(s.width <= 2048 && s.height <= 2048);
        assertEquals(2048, s.width);
        assertEquals(1152, s.height);
        // Not even that: the menus' size.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, 1920));
        // Unknown (the GPU could not be asked): the menus' size.
        assertNull(Sharpness.of(1920, 1080, 1920, 1080, 3840, 2160, SDK, false, 0));
    }

    @Test
    public void an8kPanelIsCappedAt4096() {
        Sharpness s = Sharpness.of(1920, 1080, 1920, 1080, 7680, 4320, SDK, false, 16384);
        assertNotNull(s);
        assertEquals(4096, s.width);
        assertEquals(2304, s.height);
    }

    @Test
    public void noSizeYetNoBuffer() {
        assertNull(Sharpness.of(0, 0, 1920, 1080, 3840, 2160, SDK, false, TEX));
        assertNull(Sharpness.of(1920, 1080, 0, 0, 3840, 2160, SDK, false, TEX));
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
}
