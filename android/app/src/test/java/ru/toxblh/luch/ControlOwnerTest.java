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

    /** A move that failed (or whose new session ended first): the old session, still granted, has control again. */
    @Test
    public void aFailedMoveGivesControlBack() {
        ControlOwner o = new ControlOwner();
        o.claim(a);
        assertTrue(o.claim(b));
        assertTrue(o.end(b));     // the new session ended: its release and the clearing are carried out
        assertTrue(o.owns(a));    // and the old one's input counts again
        assertFalse(o.claim(a));  // its grant again (a new picture): no takeover of itself
        assertTrue(o.end(a));
        assertFalse(o.owns(a));
        assertFalse(o.owns(b));
    }

    /** A move that worked: the old session ends while the new one has control, which stays. */
    @Test
    public void theOldSessionsEndAfterAMoveLeavesTheNewOne() {
        ControlOwner o = new ControlOwner();
        o.claim(a);
        o.claim(b);
        assertFalse(o.end(a));
        assertTrue(o.end(b));
        assertFalse(o.owns(a));   // a, ended before, does not come back
    }

    /** The old session granted again during a move (a new picture there) keeps its place: the new one keeps control. */
    @Test
    public void aGrantAgainKeepsItsPlace() {
        ControlOwner o = new ControlOwner();
        o.claim(a);
        o.claim(b);
        assertFalse(o.claim(a));
        assertTrue(o.owns(b));
        assertTrue(o.end(b));
        assertTrue(o.owns(a));
    }
}
