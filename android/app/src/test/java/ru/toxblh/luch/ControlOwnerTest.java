// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Control belongs to the session that claimed it last, in the main thread's order (a show moved between TVs). */
public class ControlOwnerTest {
    private final Object a = new Object(), b = new Object();

    @Test
    public void aTakeoverClearsTheOldAndIgnoresItsLateEnd() {
        ControlOwner o = new ControlOwner();
        assertFalse(o.claim(a));
        assertTrue(o.owns(a));
        assertTrue(o.claim(b));   // B takes over: A's stroke, pointer and scrolling are cleared first
        assertFalse(o.owns(a));   // A's events posted after: dropped
        assertFalse(o.end(a));    // A's end: nothing of B's is touched
        assertTrue(o.owns(b));
        assertTrue(o.end(b));
        assertFalse(o.owns(b));
    }

    @Test
    public void anEndBeforeTheSameSessionsNewClaimLeavesTheClaim() {
        ControlOwner o = new ControlOwner();
        o.claim(a);
        assertTrue(o.end(a));     // taken back (posted first)
        assertFalse(o.claim(a));  // granted again (posted after): no takeover of itself
        assertTrue(o.owns(a));
        assertFalse(o.claim(a));
        assertFalse(o.owns(null));
    }
}
