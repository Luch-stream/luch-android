// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.List;

/**
 * Which session's input ControlService carries out (PROTOCOL.md 4i; a show moved to another TV, 4p, has two for a
 * while). The last session to claim control has it; one that ends gives it back to the one before it that still holds
 * a grant (a move that failed, or whose new session ended first, leaves the old session in control again). Kept on
 * the main thread only, where the claims, events and ends arrive in the order they were posted. Plain Java with a JVM
 * test.
 */
final class ControlOwner {
    /** The sessions holding a grant, in the order they claimed it; the last one has control. */
    private final List<Object> claims = new ArrayList<>();

    private Object top() {
        return claims.isEmpty() ? null : claims.get(claims.size() - 1);
    }

    /**
     * {@code session} takes control; true when another one had it: what that one left on the screen is cleared. A
     * session already holding a grant (granted again for a new picture) keeps its place: the old session of a move
     * does not take control back from the new one.
     */
    boolean claim(Object session) {
        Object was = top();
        if (!claims.contains(session)) claims.add(session);
        return was != null && was != top();
    }

    /** Whether events of {@code session} are carried out. */
    boolean owns(Object session) {
        return session != null && session == top();
    }

    /**
     * {@code session}'s grant ends: true when it had control (its last events are carried out and the screen cleared;
     * control goes back to the session before it, if any). A session that did not have control is only forgotten.
     */
    boolean end(Object session) {
        boolean had = owns(session);
        claims.remove(session);
        return had;
    }
}
