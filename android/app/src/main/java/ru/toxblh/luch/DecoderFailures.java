// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * When a mirroring decoder that keeps failing ends the session (and is reported). Only the decoder's own failures
 * count: a new surface (the screen off and on, Luch sent to the background and back, a turn) or a failure while the
 * surface was going away makes the decoder again without counting (LUCH-BF, AQ, 8H, 8T, 8B: phones that had shown
 * thousands of frames ended on their sixth new surface). The count starts again once {@link #CLEAN_FRAMES} pictures
 * were shown after the last failure, so a long session with a failure now and then goes on; failures in a row, or with
 * hardly a picture between them, end it after {@link #MAX}.
 */
final class DecoderFailures {
    /** Failures in a row that are tolerated: the next one ends the session. */
    static final int MAX = 5;
    /** Pictures shown after a failure that make the decoder well again: about 5 s at 60 fps. */
    static final int CLEAN_FRAMES = 300;

    private int failures;
    private long renderedAtLast;

    /** A failure of the decoder itself, {@code rendered} pictures shown so far: true when it is one too many. */
    boolean failed(long rendered) {
        if (failures > 0 && rendered - renderedAtLast >= CLEAN_FRAMES) failures = 0;
        renderedAtLast = rendered;
        return ++failures > MAX;
    }

    /** Failures counted now. */
    int count() {
        return failures;
    }
}
