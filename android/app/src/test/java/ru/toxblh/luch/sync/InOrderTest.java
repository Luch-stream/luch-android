// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Packets reach the Opus decoder in sequence: a missing one is waited for until its deadline, and no longer. */
public class InOrderTest {
    /** Packet m is due at 10 ms per number. */
    private static final InOrder.Deadline<String> DUE = (m, at, held) -> m * 10_000_000L;

    @Test
    public void inOrderPassesAtOnceAndAReorderedOneTakesItsPlace() {
        InOrder<String> q = new InOrder<>();
        q.offer(0, "0");
        assertEquals("0", q.poll(0, DUE));
        q.offer(2, "2");
        assertNull("1 is still awaited", q.poll(5_000_000, DUE));
        q.offer(1, "1");
        assertEquals("1", q.poll(6_000_000, DUE));
        assertEquals("2", q.poll(6_000_000, DUE));
        assertEquals(0, q.skipped());
    }

    @Test
    public void aMissingOneIsGivenUpAtItsDeadlineAndComingLaterIsLate() {
        InOrder<String> q = new InOrder<>();
        q.offer(0, "0");
        q.poll(0, DUE);
        q.offer(2, "2");
        assertNull(q.poll(9_999_999, DUE));
        assertEquals("2", q.poll(10_000_000, DUE));
        assertEquals(1, q.skipped());
        assertFalse(q.offer(1, "1"));
        assertEquals(1, q.late());
        assertTrue(q.has(1));
    }

    @Test
    public void aCopyOfOneHereAlreadyIsNotTakenTwice() {
        InOrder<String> q = new InOrder<>();
        assertTrue(q.offer(5, "5"));
        assertFalse(q.offer(5, "copy of 5"));
        assertEquals("5", q.poll(0, DUE));
        assertFalse(q.offer(5, "copy of 5"));
    }

    @Test
    public void aStreamThatStartedOverIsTakenFromItsFirstPacket() {
        InOrder<String> q = new InOrder<>();
        q.offer(10_000, "a");
        q.poll(0, DUE);
        assertTrue(q.offer(3, "new"));
        assertEquals("new", q.poll(0, DUE));
    }
}
