// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * Which session's input ControlService carries out (PROTOCOL.md 4i; a show moved to another TV, 4p, has two for a
 * moment). Kept on the main thread only, where the claims, events and ends arrive in the order they were posted.
 * Plain Java with a JVM test.
 */
final class ControlOwner {
    private Object owner;

    /** {@code session} takes control; true when another one had it: what it left on the screen is cleared first. */
    boolean claim(Object session) {
        boolean takeover = owner != null && owner != session;
        owner = session;
        return takeover;
    }

    /** Whether events of {@code session} are carried out. */
    boolean owns(Object session) {
        return session != null && session == owner;
    }

    /** {@code session}'s control ends; false (nothing to do) when it does not own it. */
    boolean end(Object session) {
        if (!owns(session)) return false;
        owner = null;
        return true;
    }
}
