// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Frames shown and dropped since the facts began, across the player's counters starting again. */
public class FrameCountsTest {
    @Test
    public void countsFromTheStart() {
        Object a = new Object();
        FrameCounts f = new FrameCounts();
        f.start(a, 100, 4);
        f.at(a, 700, 10);
        assertEquals(600, f.rendered());
        assertEquals(6, f.dropped());
    }

    @Test
    public void newCountersAfterARendererEnabledAgainGoOnFromThere() {
        // A seek or another item enables the renderer again: new counters from 0, not a negative count (read as
        // smooth) against the old baseline.
        Object a = new Object(), b = new Object();
        FrameCounts f = new FrameCounts();
        f.start(a, 100, 4);
        f.at(a, 700, 10);
        f.at(b, 50, 30);
        assertEquals(650, f.rendered());
        assertEquals(36, f.dropped());
        f.at(b, 90, 31);
        assertEquals(690, f.rendered());
        assertEquals(37, f.dropped());
    }

    @Test
    public void theSameCountersResetGoOnFromZero() {
        Object a = new Object();
        FrameCounts f = new FrameCounts();
        f.start(a, 100, 4);
        f.at(a, 700, 10);
        f.at(a, 20, 1);   // the decoder made again on the same counters, which started over
        assertEquals(620, f.rendered());
        assertEquals(7, f.dropped());
    }

    @Test
    public void aResetIsSeenAgainstTheLastCountNotTheStart() {
        // Started over and already past the baseline when next read: still a reset, as it is below the last count.
        Object a = new Object();
        FrameCounts f = new FrameCounts();
        f.start(a, 100, 4);
        f.at(a, 700, 10);
        f.at(a, 150, 5);
        assertEquals(750, f.rendered());
        assertEquals(11, f.dropped());
    }
}
