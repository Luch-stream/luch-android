// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** What a ScreenProfile sink's encoder is told: the H.264 profile and a level that fits, the key-frame interval. */
public class ScreenProfileTest {
    // MediaCodecInfo.CodecProfileLevel's values
    private static final int BASELINE = 1, HIGH = 8, CONSTRAINED_BASELINE = 0x10000;
    private static final int L31 = 0x200, L32 = 0x400, L4 = 0x800, L42 = 0x2000, L51 = 0x8000;

    @Test
    public void miracastGetsConstrainedBaselineAndDlnaHigh() {
        assertArrayEquals(new int[] {CONSTRAINED_BASELINE, L4}, Sender.avcProfileLevel("constrained_baseline", 1920, 1080, 30, 27));
        // before Android 8.1 there is no constant for it: Baseline, which Android's encoders make constrained anyway
        assertArrayEquals(new int[] {BASELINE, L4}, Sender.avcProfileLevel("constrained_baseline", 1920, 1080, 30, 26));
        assertArrayEquals(new int[] {HIGH, L42}, Sender.avcProfileLevel("high", 1920, 1080, 60, 34));
    }

    @Test
    public void theLevelIsTheLowestThatHoldsTheSizeAndRate() {
        assertEquals(L31, Sender.avcProfileLevel("high", 1280, 720, 30, 34)[1]);
        assertEquals(L32, Sender.avcProfileLevel("high", 1280, 720, 60, 34)[1]);
        assertEquals(L31, Sender.avcProfileLevel("high", 486, 1080, 30, 34)[1]);
        assertEquals(L51, Sender.avcProfileLevel("high", 3840, 2160, 30, 34)[1]);
    }

    @Test
    public void noProfileNoKeys() {
        assertNull(Sender.avcProfileLevel(null, 1920, 1080, 30, 34));
        assertNull(Sender.avcProfileLevel("main", 1920, 1080, 30, 34));
        assertNull("KEY_LEVEL is Android 6+", Sender.avcProfileLevel("high", 1920, 1080, 30, 22));
    }

    @Test
    public void aKeyFrameEveryOneSecondForDlnaElseOnlyWhenAsked() {
        assertEquals(1, Sender.keyFrameSeconds(1000));
        assertEquals(1, Sender.keyFrameSeconds(400));
        assertEquals(2, Sender.keyFrameSeconds(2000));
        assertEquals(60, Sender.keyFrameSeconds(0));
    }
}
