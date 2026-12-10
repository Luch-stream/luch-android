// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * A mirror whose picture does not come (PROTOCOL.md 4, "When sound comes and no picture"): from what reached the
 * receiver since the session's start, whether to say so and why. Sound or the sender's stats arrive, and for
 * {@link #AFTER_MS} not one video datagram: the sender's stats tell a picture it does not make (0 fps, a shared app
 * hidden, its screen off) from one it sends that never arrives. Plain Java, times in ms from the caller; luch-parity's
 * spec/no_picture.json is its test.
 */
final class NoPicture {
    static final long AFTER_MS = 5000;

    enum Why {
        APP_HIDDEN("app_hidden"), SCREEN_OFF("screen_off"), NOT_MADE("not_made"), NOT_ARRIVING("not_arriving"),
        UNKNOWN("unknown");

        /** The name in the parity spec and the log. */
        final String wire;

        Why(String wire) {
            this.wire = wire;
        }
    }

    private final long start;
    private boolean heard, video, said, clear;
    /** The sender's latest fps, -1 before any stats said one; its latest capture, null when it says none. */
    private double fps = -1;
    private String capture;
    private boolean stats;
    private Why told;

    NoPicture(long start) {
        this.start = start;
    }

    /** A sound packet arrived. */
    synchronized void audio(long now) {
        heard = true;
    }

    /**
     * A video datagram arrived. The first after the receiver said the picture was missing returns its delay, ms
     * from the start, for the log; otherwise -1.
     */
    synchronized long video(long now) {
        if (video) return -1;
        video = true;
        if (!said) return -1;
        clear = true;
        return now - start;
    }

    /** A sender_stats: {@code fps} (-1 when it has none), {@code capture} (null when it has none). */
    synchronized void senderStats(double fps, String capture) {
        stats = true;
        if (fps >= 0) this.fps = fps;
        // a capture this receiver does not know reads as absent (protocol/README.md: lenient field by field)
        this.capture = "app_hidden".equals(capture) || "screen_off".equals(capture) ? capture : null;
    }

    /** What to say now, null for nothing: too early, nothing heard, or the picture came. */
    synchronized Why check(long now) {
        if (video || now - start < AFTER_MS || (!heard && !stats)) return null;
        Why w;
        if ("app_hidden".equals(capture)) w = Why.APP_HIDDEN;
        else if ("screen_off".equals(capture)) w = Why.SCREEN_OFF;
        else if (fps == 0) w = Why.NOT_MADE;
        else if (fps > 0) w = Why.NOT_ARRIVING;
        else w = Why.UNKNOWN;
        said = true;
        return w;
    }

    /** As {@link #check}, but only a verdict other than the last one returned here: what is new to say. */
    synchronized Why changed(long now) {
        Why w = check(now);
        if (w == null || w == told) return null;
        told = w;
        return w;
    }

    /** True once after the picture came following something said: the words can go. */
    synchronized boolean cleared() {
        boolean c = clear;
        clear = false;
        return c;
    }

    /** Whether a video datagram arrived. */
    synchronized boolean gotVideo() {
        return video;
    }

    /** The verdict last returned by {@link #changed}, null for none: for a problem report. */
    synchronized Why told() {
        return told;
    }
}
