// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Which redundant copies go in their frame's place (5 ms frames, copies of n−2 and n−4). */
public class CopiesTest {
    @Test
    public void aLostFrameIsPlayedFromItsCopyOnceAndDWaitsForCopiesOnlyAfterTheGap() {
        Copies c = new Copies(5000);
        assertTrue(c.frame(100, 0));
        assertFalse(c.wanted(98, 100, false));   // from before the sound started: never awaited
        assertFalse(c.wanted(96, 100, false));
        assertTrue(c.frame(101, 5_000));
        assertEquals(0, c.waitUs(5_000));
        // 102 is lost: 103 leaves a gap (it may only come later), 104 carries its copy: lost.
        assertTrue(c.frame(103, 15_000));
        assertEquals(0, c.waitUs(15_000));
        assertTrue(c.frame(104, 20_000));
        assertFalse(c.wanted(100, 104, true));
        assertTrue(c.wanted(102, 104, false));
        assertEquals(20_000, c.waitUs(20_000));
        c.played(102);
        assertEquals(1, c.repaired());
        // 102 itself comes after all: no repair, and not played twice.
        assertFalse(c.frame(102, 22_000));
        assertEquals(0, c.repaired());
        assertEquals(0, c.waitUs(20_000 + Copies.WAIT_FOR_US));
    }

    @Test
    public void copiesTooFarBackOrAheadAreNone() {
        Copies c = new Copies(5000);
        c.frame(50, 0);
        assertFalse(c.wanted(50 + 20 - Copies.MAX_BACK - 1, 70, false));
        assertFalse(c.wanted(70, 70, false));
        assertTrue(c.wanted(70 - Copies.MAX_BACK, 70, false));
    }

    @Test
    public void aSenderThatStartedOverStillHasItsCopiesTaken() {
        Copies c = new Copies(5000);
        c.frame(10_000, 0);
        c.frame(5, 1_000_000);   // numbers from 0 again
        assertTrue(c.wanted(3, 5, false));
        c.frame(7, 1_010_000);   // 6 lost: its copy in 8, on the new numbers
        c.frame(8, 1_015_000);
        assertTrue(c.wanted(6, 8, false));
        assertEquals(10_000, c.waitUs(1_015_000));
        c.restart();             // a new playout: what was before it is not awaited
        c.frame(500, 2_000_000);
        assertFalse(c.wanted(498, 500, false));
    }
}
