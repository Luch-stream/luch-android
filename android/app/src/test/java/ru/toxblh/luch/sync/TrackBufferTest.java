// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The track's buffer against its underruns: it grows a little and comes back. On the XGIMI MoGo 4 the old rule took
 * it from 20 to 144 ms in half a minute of underruns from an interpreted audio loop, and it never came back.
 */
public class TrackBufferTest {
    @Test
    public void quietStaysWhereItStarted() {
        TrackBuffer b = new TrackBuffer(20);
        for (long t = 0; t < 60_000; t += 1000) assertEquals(-1, b.check(t, 0));
        assertEquals(20, b.ms());
    }

    @Test
    public void growsAStepPerCheckWithUnderruns() {
        TrackBuffer b = new TrackBuffer(20);
        assertEquals(30, b.check(1000, 5));   // five at once are still one step
        assertEquals(40, b.check(2000, 6));
    }

    @Test
    public void neverMoreThanTwentyMsAboveTheStart() {
        TrackBuffer b = new TrackBuffer(20);
        int u = 0;
        for (long t = 1000; t <= 120_000; t += 1000) {
            u += 3;   // dry every second for two minutes: the MoGo's run
            b.check(t, u);
            assertTrue("buffer " + b.ms() + " at " + t, b.ms() <= 40);
        }
        assertEquals(40, b.ms());
        assertEquals(40, b.maxMs());
    }

    @Test
    public void comesBackAStepEveryQuietWhile() {
        TrackBuffer b = new TrackBuffer(20);
        b.check(1000, 1);
        b.check(2000, 2);
        assertEquals(40, b.ms());
        long t = 2000;
        int steps = 0;
        while (b.ms() > 20 && t < 60_000) {
            t += 1000;
            if (b.check(t, 2) >= 0) steps++;
        }
        assertEquals(2, steps);
        assertEquals(20, b.ms());
        // Two steps of TrackBuffer.QUIET_MS each: back within seconds, not the old 10 s a step.
        assertTrue("back at " + t, t - 2000 <= 2 * TrackBuffer.QUIET_MS);
    }

    @Test
    public void anUnderrunRestartsTheQuietWhile() {
        TrackBuffer b = new TrackBuffer(20);
        b.check(1000, 1);
        assertEquals(-1, b.check(3000, 1));
        assertEquals(40, b.check(3500, 2));
        assertEquals(-1, b.check(6000, 2));   // 2.5 s since the last
        assertEquals(30, b.check(6500, 2));
    }

    @Test
    public void whatTheTrackTookIsKept() {
        TrackBuffer b = new TrackBuffer(20);
        assertEquals(30, b.check(1000, 1));
        b.took(26);   // its capacity caps it
        assertEquals(26, b.ms());
        assertEquals(36, b.check(2000, 2));
        b.took(500);
        assertEquals(40, b.ms());
    }

    @Test
    public void aSlowTrackStartsHigherAndGrowsAsLittle() {
        // Off the fast path: two of the mixer's bursts (46 ms on the TV emulator) to start with.
        TrackBuffer b = new TrackBuffer(46);
        for (int u = 1; u <= 20; u++) b.check(u * 100L, u * 20);
        assertEquals(66, b.ms());
    }
}
