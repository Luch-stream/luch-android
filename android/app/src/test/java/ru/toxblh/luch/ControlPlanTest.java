// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** ControlService's sums: whole pixels, swipes with room, scrolling gathered while a swipe runs. */
public class ControlPlanTest {
    @Test
    public void positionsAreWholePixelsOnTheScreen() {
        assertArrayEquals(new int[] {0, 0}, ControlPlan.px(0, 0, 1080, 2400));
        assertArrayEquals(new int[] {1079, 2399}, ControlPlan.px(1, 1, 1080, 2400));
        assertArrayEquals(new int[] {540, 600}, ControlPlan.px(0.5, 0.25, 1080, 2400));   // 539.5 → 540
        assertArrayEquals(new int[] {0, 2399}, ControlPlan.px(-3, 7, 1080, 2400));
    }

    @Test
    public void aPageDownIsASwipeUp() {
        assertArrayEquals(new int[] {540, 1200, 540, 1008}, ControlPlan.swipe(540, 1200, 1080, 2400, 3f, 0, 64));
        assertArrayEquals(new int[] {540, 1200, 732, 1200}, ControlPlan.swipe(540, 1200, 1080, 2400, 3f, -64, 0));
    }

    @Test
    public void atTheEdgeItStartsWhereThereIsRoom() {
        // the pointer at the top, scrolling down: the finger needs room to go up
        assertArrayEquals(new int[] {540, 192, 540, 0}, ControlPlan.swipe(540, 0, 1080, 2400, 3f, 0, 64));
        // at the bottom, scrolling up
        assertArrayEquals(new int[] {540, 2207, 540, 2399}, ControlPlan.swipe(540, 2399, 1080, 2400, 3f, 0, -64));
        // never longer than 40 % of the shorter side
        assertArrayEquals(new int[] {540, 1200, 540, 768}, ControlPlan.swipe(540, 1200, 1080, 2400, 3f, 0, 10_000));
    }

    @Test
    public void nothingToMoveIsNoSwipe() {
        assertNull(ControlPlan.swipe(10, 10, 1080, 2400, 3f, 0, 0));
        assertNull(ControlPlan.swipe(10, 10, 1080, 2400, 3f, 0.1, -0.1));   // under half a pixel
    }

    @Test
    public void scrollingWaitsForTheSwipeInFlight() {
        ControlPlan.Scroll s = new ControlPlan.Scroll(32);
        assertNull(s.add(0, 10, false, true));   // not enough yet
        assertArrayEquals(new double[] {0, 40}, s.add(0, 30, false, true), 0);
        assertTrue(s.inFlight());
        assertNull(s.add(0, 50, false, true));   // one in flight: gathered, not lost
        assertNull(s.add(0, 5, true, true));
        assertArrayEquals(new double[] {0, 55}, s.done(true), 0);
        assertNull(s.done(true));
        assertFalse(s.inFlight());
    }

    @Test
    public void aNotchGoesAtOnceButNotWhileAStrokeIsOn() {
        ControlPlan.Scroll s = new ControlPlan.Scroll(32);
        assertNull(s.add(0, 64, true, false));   // a finger is down
        assertArrayEquals(new double[] {0, 64}, s.next(true), 0);
        s.done(true);
        s.add(0, 10, false, true);
        s.clear();
        assertNull(s.add(0, 0, true, true));
    }
}
