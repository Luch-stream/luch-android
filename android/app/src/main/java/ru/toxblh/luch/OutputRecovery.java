// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * What the sound loop does when its output fails: an AAudio stream goes DISCONNECTED when the route changes
 * (headphones or Bluetooth plugged in or out, HDMI-ARC), and an AudioTrack can lose its server (a dead object). Unlike
 * an AudioTrack, a disconnected AAudio stream does not follow the route by itself: it stays silent until it is closed
 * and another opened. This says when to open the output again, with a growing wait between tries so that a route that
 * keeps failing does not reopen it on every turn, and after {@link #AAUDIO_FAILURES} AAudio failures in a session that
 * the AudioTrack is to be used for the rest of it.
 */
final class OutputRecovery {
    /** What {@link #check}: nothing wrong, wrong and waiting, or open the output again now. */
    static final int OK = 0, WAIT = 1, REOPEN = 2;
    /** AAudio failures in a session after which the AudioTrack is used instead. */
    static final int AAUDIO_FAILURES = 3;
    /** The wait after the first reopen; doubled after each next one, up to {@link #MAX_WAIT_NS}. */
    static final long FIRST_WAIT_NS = 250_000_000L, MAX_WAIT_NS = 4_000_000_000L;

    private int failures, aaudioFailures, reopens;
    private boolean failing;
    private long nextNs = Long.MIN_VALUE;

    /**
     * Once a turn, with the output's error ({@code error}, 0 for none) and whether it is an AAudio stream. A failure is
     * counted once, when first seen; the output is opened again at once the first time, later only once the wait after
     * the last reopen is over.
     */
    int check(int error, boolean aaudio, long nowNs) {
        if (error == 0) return OK;
        if (!failing) {
            failing = true;
            failures++;
            if (aaudio) aaudioFailures++;
        }
        return mayOpen(nowNs) ? REOPEN : WAIT;
    }

    /** The output was opened again (or tried to be) at {@code nowNs}: the next try waits longer. */
    void reopened(long nowNs) {
        failing = false;
        reopens++;
        long wait = Math.min(MAX_WAIT_NS, FIRST_WAIT_NS << Math.min(reopens - 1, 8));
        nextNs = nowNs + wait;
    }

    /** Whether an output may be opened now: no wait after a reopen is still running. */
    boolean mayOpen(long nowNs) {
        return nextNs == Long.MIN_VALUE || nowNs - nextNs >= 0;
    }

    /** Whether AAudio may still be tried in this session. */
    boolean aaudio() {
        return aaudioFailures < AAUDIO_FAILURES;
    }

    /** Failures of the output so far. */
    int failures() {
        return failures;
    }

    /** Times the output was opened again. */
    int reopens() {
        return reopens;
    }
}
