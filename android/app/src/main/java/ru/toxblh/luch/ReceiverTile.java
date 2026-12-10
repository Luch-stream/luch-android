// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * What a tap on the receiver's tile ({@link QuickTile}) does. The tile is on while the receiver runs: switched on but
 * not running (Luch was quit, or Android did not let it into the foreground at boot), it is off, and a tap starts it
 * rather than switching it off unseen. Plain Java.
 */
final class ReceiverTile {
    private ReceiverTile() {
    }

    enum Click {
        /** A picture is coming: its screen. */
        OPEN_SHOW,
        /** Start the receiver, its switch left on. */
        START,
        /** Switch the receiver on (it starts) or off (it stops). */
        TOGGLE
    }

    static boolean on(boolean enabled, boolean running) {
        return enabled && running;
    }

    static Click click(boolean live, boolean enabled, boolean running) {
        if (live) return Click.OPEN_SHOW;
        return enabled && !running ? Click.START : Click.TOGGLE;
    }
}
