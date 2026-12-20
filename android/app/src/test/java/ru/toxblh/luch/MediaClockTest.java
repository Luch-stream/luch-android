// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The clock of a file played into a screen stream, on a hand-turned wall clock. */
public class MediaClockTest {
    private long now = 1_000_000_000L;

    @Test
    public void itRunsPausesSeeksAndSaysWhenAMomentIsDue() {
        MediaClock c = new MediaClock(() -> now);
        assertTrue("paused until it plays", c.paused());
        assertEquals(Long.MAX_VALUE, c.untilNanos(0));
        c.seek(2_000_000);
        c.play();
        assertEquals(2_000_000, c.nowUs());
        assertEquals(40_000_000, c.untilNanos(2_040_000));
        now += 50_000_000;   // 50 ms on
        assertEquals(2_050_000, c.nowUs());
        assertEquals(-10_000_000, c.untilNanos(2_040_000));
        assertEquals("the wall moment of a frame", now - 10_000_000, c.wallNanos(2_040_000));
        c.pause();
        now += 5_000_000_000L;
        assertEquals("held while paused", 2_050_000, c.nowUs());
        assertEquals(Long.MAX_VALUE, c.untilNanos(2_060_000));
        c.play();
        now += 10_000_000;
        assertEquals(2_060_000, c.nowUs());
        c.seek(30_000_000);
        assertFalse(c.paused());
        assertEquals(30_000_000, c.nowUs());
        now += 1_000_000_000L;
        assertEquals(31_000_000, c.nowUs());
        c.pause();
        c.seek(-5);
        assertEquals("never before the start", 0, c.nowUs());
        assertTrue(c.paused());
    }
}
