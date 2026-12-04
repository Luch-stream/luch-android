// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

/**
 * How much of the AudioTrack's buffer the session uses, as the track runs dry (its underrun count) or stays quiet.
 *
 * <p>A track runs dry when the thread that fills it wakes late: a pause of the garbage collector, a busy CPU. More
 * buffer keeps it from running dry, but every millisecond of it is a millisecond of delay for all the sound after, and
 * the playout's D covers it. On a slow TV (the XGIMI MoGo 4: 18 ms bursts, about 100 ms of the system's own path) the
 * old rule of a step per underrun up to 200 ms, back a step only after 10 s without any, ratcheted the buffer from 20
 * to 144 ms in half a minute and D to over 300 ms, and never brought it back. So the buffer grows by one step a check
 * that saw an underrun, but never more than {@link #MAX_GROWTH_MS} above where it started, and goes back a step after
 * {@link #QUIET_MS} without one. An underrun beyond that is the playout's to cover: it stretches the sound it has over
 * the gap, fades out at worst, and catches up after, which costs a moment of sound once, where a larger buffer costs
 * its whole length for the rest of the session. Pure code: the tests run it.
 */
public final class TrackBuffer {
    /** One step up or down (ms). */
    public static final int STEP_MS = 10;
    /** The most above where it started (ms): two steps, a garbage collector's pause or a late wake-up. */
    public static final int MAX_GROWTH_MS = 20;
    /** This long without an underrun, the buffer goes back a step (ms). */
    public static final long QUIET_MS = 3_000;

    private final int startMs, maxMs;
    private int ms, underruns;
    private long changedAt = Long.MIN_VALUE;

    /** A track that starts with {@code startMs} of buffer. */
    public TrackBuffer(int startMs) {
        this.startMs = startMs;
        this.maxMs = startMs + MAX_GROWTH_MS;
        this.ms = startMs;
    }

    /**
     * About once a second: the track's underrun count now, at {@code nowMs}. Returns the buffer the track should use
     * now (ms), or -1 when it stays as it is.
     */
    public int check(long nowMs, int underrunCount) {
        if (changedAt == Long.MIN_VALUE) changedAt = nowMs;
        int fresh = underrunCount - underruns;
        underruns = underrunCount;
        if (fresh > 0) {
            changedAt = nowMs;
            if (ms >= maxMs) return -1;   // the playout's to cover from here
            ms = Math.min(maxMs, ms + STEP_MS);
            return ms;
        }
        if (ms > startMs && nowMs - changedAt >= QUIET_MS) {
            changedAt = nowMs;
            ms = Math.max(startMs, ms - STEP_MS);
            return ms;
        }
        return -1;
    }

    /** What the track really took when asked (its capacity may cap it), ms. */
    public void took(int ms) {
        this.ms = Math.min(maxMs, Math.max(startMs, ms));
    }

    /** The buffer in use now (ms). */
    public int ms() {
        return ms;
    }

    public int startMs() {
        return startMs;
    }

    /** The most it grows to (ms). */
    public int maxMs() {
        return maxMs;
    }
}
