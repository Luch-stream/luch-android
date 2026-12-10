// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** DocActivity's renders of a page: which one is put up, and whether it is a turn (the sender told, the badge shown). */
public class PageRendersTest {
    @Test
    public void aTurnIsPutUpAsATurn() {
        PageRenders r = new PageRenders();
        int t = r.ask(3, true);
        assertTrue(r.current(t));
        assertTrue("a turn", r.putUp(3));
    }

    @Test
    public void aRedrawIsNoTurn() {
        PageRenders r = new PageRenders();
        r.ask(3, true);
        r.putUp(3);
        int t = r.ask(3, false);
        assertTrue(r.current(t));
        assertFalse("the same page for other pixels: nobody told", r.putUp(3));
    }

    /**
     * The scale changed while a turn was being rendered (a TV's mode switch, SharpStill back to the window's size): the
     * redraw of that page takes the turn's place and is put up as the turn, so the sender still hears doc_page.
     */
    @Test
    public void aRedrawDuringATurnKeepsTheTurn() {
        PageRenders r = new PageRenders();
        int turn = r.ask(4, true);
        int redraw = r.ask(4, false);
        assertFalse("the turn's own render is dropped", r.current(turn));
        assertTrue(r.current(redraw));
        assertTrue("put up as the turn", r.putUp(4));
        assertFalse("and only once", r.putUp(4));
    }

    @Test
    public void aLaterTurnTakesOver() {
        PageRenders r = new PageRenders();
        int first = r.ask(4, true);
        int second = r.ask(5, true);
        assertFalse(r.current(first));
        assertTrue(r.current(second));
        assertTrue(r.putUp(5));
    }

    /** A page the turn did not go to (cannot happen from DocActivity, which redraws the page shown) is no turn. */
    @Test
    public void aRedrawOfAnotherPageIsNoTurn() {
        PageRenders r = new PageRenders();
        r.ask(4, true);
        r.ask(2, false);
        assertFalse(r.putUp(2));
        assertFalse(r.putUp(4));
    }
}
