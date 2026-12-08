// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** The media player's decoders: the welcome's list, which is read once and shared, and Dolby Vision where it plays. */
public class MediaDecodersTest {
    private static final List<String> SHARED =
            Collections.unmodifiableList(Arrays.asList("video/avc", "video/hevc"));

    @Test
    public void dolbyVisionIsAddedToACopyOfTheSharedList() {
        assertEquals(Arrays.asList("video/avc", "video/hevc", "video/dolby-vision"),
                Luch.withDolbyVision(SHARED, true));
        assertEquals("the welcome's list is left as it was", 2, SHARED.size());
    }

    @Test
    public void withoutADolbyVisionDecoderTheListIsTheSame() {
        assertEquals(SHARED, Luch.withDolbyVision(SHARED, false));
    }
}
