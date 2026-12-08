// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * Whether an encoder that went quiet in the middle of a show has broken. A still screen is not a stream of frames:
 * Android repeats the last one only ten times (AOSP GraphicBufferSource, kRepeatLastFrameCount, at the encoder's
 * KEY_REPEAT_PREVIOUS_FRAME_AFTER), then nothing goes in until the screen changes. So quiet for the stall time is
 * answered with a nudge (the display given its surface again, which draws a frame into it, and a key frame asked
 * for), and only nothing out for the probe time after that is broken. Plain Java, times in ms from the caller.
 */
final class EncoderStall {
    enum Verdict { FINE, NUDGE, BROKEN }

    private final long stallMs, probeMs;
    private boolean seen;
    private long lastOut, nudgedAt = -1;

    EncoderStall(long stallMs, long probeMs, long now) {
        this.stallMs = stallMs;
        this.probeMs = probeMs;
        reset(now);
    }

    /** A new encoder at work: quiet before its first frame is the start's business, not this. */
    void reset(long now) {
        seen = false;
        lastOut = now;
        nudgedAt = -1;
    }

    /** A frame came out. */
    void frame(long now) {
        seen = true;
        lastOut = now;
        nudgedAt = -1;
    }

    /** Nothing came out this time round. */
    Verdict quiet(long now) {
        if (!seen) return Verdict.FINE;
        if (nudgedAt < 0) {
            if (now - lastOut <= stallMs) return Verdict.FINE;
            nudgedAt = now;
            return Verdict.NUDGE;
        }
        return now - nudgedAt > probeMs ? Verdict.BROKEN : Verdict.FINE;
    }
}
