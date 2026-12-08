// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The audio thread ticks the schedule every turn (up to every 2 ms) but packets come every 5 ms: the lateness
 * quantiles are sorted again only when the window changed, not on every tick. A profile of a mirror session had
 * the sorts at a tenth of the audio thread.
 */
public class ArrivalScheduleCostTest {
    @Test
    public void ticksWithoutANewPacketDoNotSortAgain() {
        ArrivalSchedule s = new ArrivalSchedule();
        long t = 1_000_000, pts = 0;
        java.util.Random r = new java.util.Random(3);
        for (int i = 0; i < 400; i++) {   // two seconds of 5 ms packets, a little jitter
            s.onPacket((int) pts, t + r.nextInt(3000));
            s.tick(t + 3000, 20_000, 0);
            t += 5000;
            pts += 5000;
        }
        assertTrue(s.ready());
        int sorts = s.sorts();
        long d = s.delayUs();
        // Four turns of the loop with no packet: nothing came, and at most the oldest one left the 2 s window.
        for (int k = 1; k <= 4; k++) s.tick(t + k * 1000, 20_000, 0);
        assertTrue("sorted again with nothing new: " + (s.sorts() - sorts) + " times", s.sorts() - sorts <= 1);
        assertTrue(s.delayUs() <= d);
        // A packet: the window changed, so the next tick sorts once.
        int before = s.sorts();
        s.onPacket((int) pts, t + 5000);
        s.tick(t + 5100, 20_000, 0);
        assertEquals(before + 1, s.sorts());
    }

    @Test
    public void lateOnesLeavingTheWindowWithoutNewPacketsStillLowerTheQuantile() {
        ArrivalSchedule s = new ArrivalSchedule();
        long t = 1_000_000, pts = 0;
        for (int i = 0; i < 400; i++) {
            // The first second: three packets in four come 30 ms late. The next: all on time.
            s.onPacket((int) pts, t + (i < 200 && i % 4 != 0 ? 30_000 : 0));
            s.tick(t, 0, 0);
            t += 5000;
            pts += 5000;
        }
        double before = s.jitterMs();
        assertTrue("late ones counted: " + before, before >= 25);
        // The packets stop; the loop goes on ticking while the late second leaves the 2 s window.
        for (int k = 1; k <= 1500; k++) s.tick(t + k * 1000L, 0, 0);
        assertTrue("the late ones left the window: " + s.jitterMs(), s.jitterMs() < 5);
    }
}
