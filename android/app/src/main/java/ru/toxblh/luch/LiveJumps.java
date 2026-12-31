// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayDeque;

/** How often a live stream that fell out of its window may go on from the live edge: a few times a minute, no more. */
final class LiveJumps {
    static final int MOST = 3;
    static final long WITHIN_MS = 60_000;
    private final ArrayDeque<Long> at = new ArrayDeque<>();

    /** Whether one more is allowed at {@code nowMs}; one that is counts. */
    boolean allowed(long nowMs) {
        while (!at.isEmpty() && nowMs - at.peekFirst() >= WITHIN_MS) at.removeFirst();
        if (at.size() >= MOST) return false;
        at.addLast(nowMs);
        return true;
    }
}
