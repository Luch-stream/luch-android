// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayDeque;

/**
 * Which photo is up on the TV, from the phone's side of a photo show (PROTOCOL.md 4a). The phone turns the TV with
 * {@code photo_index} and the receiver says each turn back; the remote turns it too and the receiver says those the
 * same way. The phone tells them apart by what it sent: a turn it sent, said back, is an echo; anything else is the
 * TV's own. A turn of the TV's that crossed one of the phone's on the way (the remote pressed just before the phone's
 * turn came) is stale: the TV takes the phone's turn after it and says that back next. Plain Java, for JVM tests.
 */
final class PhotoTurns {
    /** What a {@code photo_index} from the TV was. */
    enum Heard { ECHO, TV, STALE }

    /** How long a turn of the phone's may still be on its way to the TV. */
    static final long IN_FLIGHT_MS = 1500;

    private final ArrayDeque<Integer> sent = new ArrayDeque<>();
    private long lastSentMs = Long.MIN_VALUE / 2;
    private int index;

    PhotoTurns(int index) {
        this.index = index;
    }

    /** The photo up on the TV, as far as the phone knows. */
    synchronized int index() {
        return index;
    }

    /** A new list was sent with {@code up} first (-1: no photos now): the TV says that one once it shows it. */
    synchronized void reset(int up, long nowMs) {
        sent.clear();
        index = Math.max(0, up);
        if (up >= 0) {
            sent.add(up);
            lastSentMs = nowMs;
        }
    }

    /** The phone turned the TV to {@code to}. */
    synchronized void sent(int to, long nowMs) {
        sent.add(to);
        index = to;
        lastSentMs = nowMs;
    }

    /** The TV said photo {@code at} is up. */
    synchronized Heard heard(int at, long nowMs) {
        if (sent.contains(at)) {
            // said back; the older turns it passed over are not coming any more
            while (!sent.isEmpty() && sent.poll() != at) {
                // dropped
            }
            index = at;
            return Heard.ECHO;
        }
        if (!sent.isEmpty() && nowMs - lastSentMs < IN_FLIGHT_MS) return Heard.STALE;
        // the TV's own turn (or a turn of the phone's the TV never said back: it was already there)
        sent.clear();
        index = at;
        return Heard.TV;
    }
}
