// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * A mouse's Back key while the mouse controls the sender (PROTOCOL.md 4i). Android makes one of the side button and
 * dispatches it beside the button itself; the firmware of many TVs and boxes makes one of the right button instead,
 * without saying the button at all, so a right click ended the show. Neither is the TV's Back here: the first already
 * went to the sender as a button, the second goes as the right one.
 *
 * Plain logic, on one thread: the key comes just before the button's own event, so whether there is one is known only
 * {@link #WAIT_MS} later.
 */
final class MouseBack {
    static final int RIGHT = 1 << 1, BACK = 1 << 3;
    /** The scan code of a mouse's right button (BTN_RIGHT): a key layout may map it to Back as a keyboard's key. */
    static final int BTN_RIGHT = 0x111;
    static final long WAIT_MS = 30;
    /** A click let go sooner is held this long: the sender is told the state, and would miss a shorter one. */
    static final long HOLD_MS = 40;

    private boolean waiting, held;

    /** Whether a Back key with this source and scan code is a mouse's. {@code mouse}: SOURCE_MOUSE or its captured twin. */
    static boolean from(boolean mouse, int scanCode) {
        return mouse || scanCode == BTN_RIGHT;
    }

    /** The key went down: {@link #settle} is due in {@link #WAIT_MS}. */
    void down() {
        waiting = true;
    }

    /** What it was, by the buttons the mouse says are down now. True: hold the right button from now on. */
    boolean settle(int said) {
        if (!waiting) return false;
        waiting = false;
        held = (said & (RIGHT | BACK)) == 0;
        return held;
    }

    /** Still not known what it was: the key came up at once. */
    boolean waiting() {
        return waiting;
    }

    void release() {
        waiting = false;
        held = false;
    }

    /** The buttons to tell the sender: what the mouse says, and the right one it does not. */
    int with(int said) {
        return held ? said | RIGHT : said;
    }
}
