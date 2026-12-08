// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * An encoder gone quiet: a still screen is repeated ten times only (AOSP GraphicBufferSource,
 * kRepeatLastFrameCount), so quiet alone is not broken; the display is nudged first.
 */
public class EncoderStallTest {
    private static final long STALL = 5000, PROBE = 2000;

    @Test
    public void quietBeforeTheFirstFrameIsTheStartsBusiness() {
        EncoderStall s = new EncoderStall(STALL, PROBE, 0);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(60_000));
    }

    @Test
    public void aStillScreenIsNudgedNotBroken() {
        EncoderStall s = new EncoderStall(STALL, PROBE, 0);
        s.frame(1000);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(5999));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(6001));
        // the nudge is asked for once, then its answer is waited for
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(6500));
        // the nudge drew a frame: the screen was only still, and a long stillness later is nudged again
        s.frame(6100);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(9000));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(11_200));
        s.frame(11_300);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(16_000));
    }

    @Test
    public void nothingAfterTheNudgeIsBroken() {
        EncoderStall s = new EncoderStall(STALL, PROBE, 0);
        s.frame(1000);
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(6001));
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(8000));
        assertEquals(EncoderStall.Verdict.BROKEN, s.quiet(8002));
    }

    @Test
    public void aNewEncoderStartsAfresh() {
        EncoderStall s = new EncoderStall(STALL, PROBE, 0);
        s.frame(1000);
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(6001));
        s.reset(7000);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(60_000));
    }
}
