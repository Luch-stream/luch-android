// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * Whether an encoder that went quiet in the middle of a show has broken. A still screen is not a stream of frames:
 * Android repeats the last one only ten times (AOSP GraphicBufferSource, kRepeatLastFrameCount, at the encoder's
 * KEY_REPEAT_PREVIOUS_FRAME_AFTER), then nothing goes in until the screen changes. So quiet for the stall time is
 * answered with a nudge (a key frame asked for, the display given its surface again, which draws a frame into it),
 * again after each probe time with nothing out, and only when all the nudges brought nothing is it broken. With the
 * screen off or dozing nothing is drawn at all: quiet then counts for nothing and starts over. An encoder that throws
 * is broken without this. An encoder that never made a first frame is nudged the same way after the first-frame time
 * (a car's TV got the sound and never a picture, LUCH-3): with the screen on and drawn, a new display draws at once.
 * Plain Java, times in ms from the caller.
 */
final class EncoderStall {
    enum Verdict { FINE, NUDGE, BROKEN }

    private final long stallMs, firstMs, probeMs;
    private final int nudges;
    private boolean seen;
    private long lastOut, nudgedAt;
    private int nudged;

    EncoderStall(long stallMs, long firstMs, long probeMs, int nudges, long now) {
        this.stallMs = stallMs;
        this.firstMs = firstMs;
        this.probeMs = probeMs;
        this.nudges = nudges;
        reset(now);
    }

    /** A new encoder at work: its first frame is waited for from now. */
    void reset(long now) {
        seen = false;
        quietFrom(now);
    }

    /** A frame came out. */
    void frame(long now) {
        seen = true;
        quietFrom(now);
    }

    private void quietFrom(long now) {
        lastOut = now;
        nudgedAt = -1;
        nudged = 0;
    }

    /** Nothing came out this time round; {@code screenOn}: the screen is on and drawn (and the shared app shown). */
    Verdict quiet(long now, boolean screenOn) {
        if (!screenOn) {
            quietFrom(now);
            return Verdict.FINE;
        }
        if (nudgedAt < 0) {
            if (now - lastOut <= (seen ? stallMs : firstMs)) return Verdict.FINE;
        } else if (now - nudgedAt <= probeMs) {
            return Verdict.FINE;
        } else if (nudged >= nudges) {
            return Verdict.BROKEN;
        }
        nudgedAt = now;
        nudged++;
        return Verdict.NUDGE;
    }
}
