// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * An encoder gone quiet: a still screen is repeated ten times only (AOSP GraphicBufferSource,
 * kRepeatLastFrameCount), so quiet alone is not broken. The display is nudged, a few times, and only with the screen
 * on and every nudge unanswered is it broken.
 */
public class EncoderStallTest {
    private static final long STALL = 5000, FIRST = 3000, PROBE = 2000;
    private static final int NUDGES = 3;

    private static EncoderStall stall() {
        return new EncoderStall(STALL, FIRST, PROBE, NUDGES, 0);
    }

    @Test
    public void noFirstFrameIsNudgedThenBroken() {
        // A car's TV got sound and never a picture (LUCH-3): an encoder that makes no first frame with the screen on
        // and drawn is nudged after FIRST, and broken when every nudge brings nothing, so the ladder's next rung goes.
        EncoderStall s = stall();
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(2999, true));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(3001, true));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(5002, true));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(7003, true));
        assertEquals(EncoderStall.Verdict.BROKEN, s.quiet(9004, true));
    }

    @Test
    public void noFirstFrameWithNothingDrawnIsNothing() {
        // the screen off, or the one shared app hidden: nothing is drawn, so no first frame is no fault of the encoder
        EncoderStall s = stall();
        for (long t = 0; t < 60_000; t += 100) assertEquals(EncoderStall.Verdict.FINE, s.quiet(t, false));
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(62_000, true));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(63_001, true));
    }

    @Test
    public void aFirstFrameAfterANudgeIsFine() {
        EncoderStall s = stall();
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(3001, true));
        s.frame(3200);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(8000, true));
    }

    @Test
    public void aStillScreenIsNudgedNotBroken() {
        EncoderStall s = stall();
        s.frame(1000);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(5999, true));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(6001, true));
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(6500, true));
        // the nudge drew a frame: the screen was only still, and a long stillness later is nudged again
        s.frame(6100);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(9000, true));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(11_200, true));
        s.frame(11_300);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(16_000, true));
    }

    @Test
    public void onlyEveryNudgeUnansweredIsBroken() {
        EncoderStall s = stall();
        s.frame(1000);
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(6001, true));
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(8000, true));
        assertEquals("a second nudge", EncoderStall.Verdict.NUDGE, s.quiet(8002, true));
        assertEquals("a third", EncoderStall.Verdict.NUDGE, s.quiet(10_003, true));
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(12_003, true));
        assertEquals(EncoderStall.Verdict.BROKEN, s.quiet(12_004, true));
    }

    @Test
    public void withTheScreenOffQuietIsNothing() {
        // A phone's screen off or dozing draws nothing: no nudge counts against the encoder, and quiet starts over.
        EncoderStall s = stall();
        s.frame(1000);
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(6001, true));
        for (long t = 6100; t < 60_000; t += 100) assertEquals(EncoderStall.Verdict.FINE, s.quiet(t, false));
        // back on: a fresh stall time before the next nudge
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(64_000, true));
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(65_001, true));
    }

    @Test
    public void aNewEncoderStartsAfresh() {
        EncoderStall s = stall();
        s.frame(1000);
        assertEquals(EncoderStall.Verdict.NUDGE, s.quiet(6001, true));
        s.reset(7000);
        assertEquals(EncoderStall.Verdict.FINE, s.quiet(9999, true));
        assertEquals("the new one's first frame is waited for as the first's", EncoderStall.Verdict.NUDGE,
                s.quiet(10_001, true));
    }
}
