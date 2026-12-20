// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * The clock a file played on the phone into a TV's screen stream goes by (ScreenMedia): which moment of the file is
 * due now, when a frame or a sound chunk of it is due (its picture and its sound released by the same clock stay
 * together), paused and sought. Media time in µs, the wall clock in ns ({@link Time}: System.nanoTime in the app, a
 * hand-turned one in the tests). Plain Java.
 */
final class MediaClock {
    interface Time {
        long nanos();
    }

    private final Time time;
    /** The media time at {@link #anchorNanos} (µs), and whether it runs from there. */
    private long anchorUs, anchorNanos;
    private boolean paused = true;

    MediaClock(Time time) {
        this.time = time;
        anchorNanos = time.nanos();
    }

    /** The file's moment now, µs. */
    synchronized long nowUs() {
        return paused ? anchorUs : anchorUs + (time.nanos() - anchorNanos) / 1000;
    }

    synchronized boolean paused() {
        return paused;
    }

    /** Goes on from where it is. */
    synchronized void play() {
        if (!paused) return;
        anchorNanos = time.nanos();
        paused = false;
    }

    /** Stops where it is. */
    synchronized void pause() {
        if (paused) return;
        anchorUs = nowUs();
        paused = true;
    }

    /** Jumps to {@code us}, playing or paused as it was. */
    synchronized void seek(long us) {
        anchorUs = Math.max(0, us);
        anchorNanos = time.nanos();
    }

    /** How long until the moment {@code ptsUs} is due, ns (0 or less: due now); {@link Long#MAX_VALUE} while paused. */
    synchronized long untilNanos(long ptsUs) {
        if (paused) return Long.MAX_VALUE;
        return (ptsUs - anchorUs) * 1000 - (time.nanos() - anchorNanos);
    }

    /** The wall-clock moment (ns) that {@code ptsUs} is (was, will be) played at; while paused, as if it went on now. */
    synchronized long wallNanos(long ptsUs) {
        long base = paused ? time.nanos() : anchorNanos;
        return base + (ptsUs - anchorUs) * 1000;
    }
}
