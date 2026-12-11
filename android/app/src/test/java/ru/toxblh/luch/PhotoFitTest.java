// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;

/** A photo for a TV without Luch (DLNA): within 3840x2160 either way round, a baseline JPEG, its DLNA profile. */
public class PhotoFitTest {
    @Test
    public void aBigPhotoFitsTheBoxEitherWayRound() {
        // a Pixel's 50 MP photo, landscape and portrait (as stored or as turned by its EXIF: the same box)
        assertArrayEquals(new int[]{2880, 2160}, PhotoFit.size(8160, 6120));
        assertArrayEquals(new int[]{2160, 2880}, PhotoFit.size(6120, 8160));
        assertArrayEquals(new int[]{3840, 1728}, PhotoFit.size(8000, 3600));   // a panorama: its long side
        assertArrayEquals(new int[]{2880, 2160}, PhotoFit.size(4080, 3060));
    }

    @Test
    public void aSmallPhotoIsNeverMadeBigger() {
        assertArrayEquals(new int[]{1920, 1080}, PhotoFit.size(1920, 1080));
        assertArrayEquals(new int[]{640, 480}, PhotoFit.size(640, 480));
        assertArrayEquals(new int[]{1, 1}, PhotoFit.size(0, 0));
    }

    @Test
    public void aDecodeSampleNeverGoesBelowTheTarget() {
        assertEquals(2, PhotoFit.sample(8160, 6120, 2880, 2160));
        assertEquals(1, PhotoFit.sample(4080, 3060, 2880, 2160));
        assertEquals(4, PhotoFit.sample(16000, 12000, 2880, 2160));
        assertEquals(1, PhotoFit.sample(100, 100, 100, 100));
    }

    @Test
    public void theDlnaProfileGoesBySize() {
        assertEquals("JPEG_SM", PhotoFit.dlnaProfile(640, 480));
        assertEquals("JPEG_SM", PhotoFit.dlnaProfile(480, 640));
        assertEquals("JPEG_MED", PhotoFit.dlnaProfile(1024, 768));
        assertEquals("JPEG_LRG", PhotoFit.dlnaProfile(3840, 2160));
        assertEquals("JPEG_LRG", PhotoFit.dlnaProfile(2160, 2880));
        assertNull(PhotoFit.dlnaProfile(8160, 6120));   // beyond any JPEG profile: none claimed
    }

    @Test
    public void featuresAreTheSameInTheDidlAndTheHttpAnswer() {
        assertEquals("DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=00D00000000000000000000000000000",
                PhotoFit.features("JPEG_LRG"));
        assertEquals(ShareServer.DLNA_PHOTO, PhotoFit.features(null));
        assertEquals(ShareServer.DLNA_PHOTO, Dlna.DLNA_PHOTO);
    }

    @Test
    public void aJpegsHeaderSaysItsSizeAndWhetherItIsBaseline() throws Exception {
        PhotoFit.Info b = PhotoFit.info(new ByteArrayInputStream(jpegHeader(0xC0, 2880, 2160)));
        assertEquals(2880, b.width);
        assertEquals(2160, b.height);
        assertTrue(b.baseline);
        PhotoFit.Info p = PhotoFit.info(new ByteArrayInputStream(jpegHeader(0xC2, 4000, 3000)));
        assertFalse(p.baseline);
        assertNull(PhotoFit.info(new ByteArrayInputStream(new byte[]{(byte) 0x89, 'P', 'N', 'G'})));
    }

    /** SOI, an APP1 to skip, then a SOFn with the size. */
    static byte[] jpegHeader(int sof, int w, int h) {
        return new byte[]{(byte) 0xFF, (byte) 0xD8,
                (byte) 0xFF, (byte) 0xE1, 0, 4, 1, 2,
                (byte) 0xFF, (byte) sof, 0, 17, 8, (byte) (h >> 8), (byte) h, (byte) (w >> 8), (byte) w, 3,
                1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1};
    }
}
