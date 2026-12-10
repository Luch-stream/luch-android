// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * DocActivity's renders of a page, made on its worker: only the last one asked is put up, and it is put up as a turn
 * (scrolled to the top, the badge, the ink's page, doc_page to the sender) when a turn to its page is still on its
 * way. So a redraw for other pixels (SharpStill's scale changed) that replaces a turn's render mid-way does not lose
 * the turn. Asked and put up on the main thread; {@link #current} is also asked on the worker.
 */
final class PageRenders {
    private volatile int last;
    /** The page a turn went to and that is not up yet, or -1. */
    private int turn = -1;

    /** A render of page {@code p} asked for: a turn, or the same page again ({@code turned} false). Its ticket. */
    int ask(int p, boolean turned) {
        if (turned) turn = p;
        else if (turn != p) turn = -1;
        return ++last;
    }

    /** Whether the render with {@code ticket} is still the one to put up. */
    boolean current(int ticket) {
        return ticket == last;
    }

    /** Page {@code p} is up: whether as a turn (once). */
    boolean putUp(int p) {
        boolean turned = turn == p;
        turn = -1;
        return turned;
    }
}
