// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * Whether the phone's full screen view turns after the TV: once for each turn the TV made itself (its remote, or the
 * notification's buttons), never for a turn the phone made, and not under a finger that is moving the pages. The
 * show's count of the TV's turns ({@code CastService.Now.tvTurns}) says which are new. Plain Java, for JVM tests.
 */
final class GalleryFollow {
    private int seen = -1;

    /** A new show (or the view opened): what the TV did before is not followed. */
    void reset(int tvTurns) {
        seen = tvTurns;
    }

    /**
     * Where the pages go now, or -1 to stay. {@code tvTurns}: the TV's turns so far; {@code upAt}: where the photo up
     * on the TV is in the phone's list (-1: not in it); {@code at}: the page shown; {@code dragging}: a finger moves the
     * pages (its turn is sent when it lets go, and wins).
     */
    int follow(int tvTurns, int upAt, int at, boolean dragging) {
        if (tvTurns == seen) return -1;
        if (seen < 0 || tvTurns < seen) {
            seen = tvTurns;   // first look at this show
            return -1;
        }
        seen = tvTurns;
        if (dragging || upAt < 0 || upAt == at) return -1;
        return upAt;
    }
}
