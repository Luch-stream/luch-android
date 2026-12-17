// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

/** LUCH-99: a decoder that showed nothing is offered no more; H.264 always is. */
public class BrokenDecodersTest {
    @Test
    public void aBrokenCodecIsLeftOutButH264Stays() {
        assertEquals(Arrays.asList("video/avc", "video/av01"), BrokenDecoders.offered(
                Arrays.asList("video/avc", "video/hevc", "video/av01"),
                new HashSet<>(Arrays.asList("video/hevc", "video/avc"))));
        assertEquals(Arrays.asList("video/avc", "video/hevc"), BrokenDecoders.offered(
                Arrays.asList("video/avc", "video/hevc"), Collections.emptySet()));
    }

    @Test
    public void onlyAFailureWithoutOnePictureBreaksACodec() {
        assertTrue(BrokenDecoders.breaks("video/hevc", 0));
        assertFalse("it showed pictures: a passing failure", BrokenDecoders.breaks("video/hevc", 12));
        assertFalse("H.264 is every sender's", BrokenDecoders.breaks("video/avc", 0));
        assertFalse(BrokenDecoders.breaks(null, 0));
    }
}
