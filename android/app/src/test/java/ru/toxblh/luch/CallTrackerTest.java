// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

/** The phone's calls from what Android tells: idle, ringing, off the hook (PROTOCOL.md 4r). */
public class CallTrackerTest {
    private static final CallTracker.Phone IDLE = CallTracker.Phone.IDLE, RINGING = CallTracker.Phone.RINGING,
            OFFHOOK = CallTracker.Phone.OFFHOOK;

    private static String say(List<CallTracker.Call> calls) {
        StringBuilder sb = new StringBuilder();
        for (CallTracker.Call c : calls) {
            sb.append(sb.length() == 0 ? "" : ", ").append(c.id).append(' ').append(c.state)
                    .append(c.end == null ? "" : "/" + c.end).append(' ').append(c.dir);
        }
        return sb.toString();
    }

    @Test
    public void anEndedCallIsListedOnce() {
        CallTracker t = new CallTracker();
        assertTrue(t.phone(RINGING));
        assertFalse("the same state again changes nothing", t.phone(RINGING));
        assertEquals("1 ringing in", say(t.take()));
        t.phone(IDLE);
        assertEquals("1 ended/missed in", say(t.take()));
        assertEquals("", say(t.take()));
        assertFalse(t.any());
    }

    @Test
    public void idsAreNeverUsedAgain() {
        CallTracker t = new CallTracker();
        t.phone(RINGING);
        t.phone(IDLE);
        t.take();
        t.phone(OFFHOOK);
        assertEquals("2 active out", say(t.take()));
    }

    @Test
    public void howACallEndedIsOnlySaidWhenKnown() {
        CallTracker t = new CallTracker();
        t.phone(RINGING);
        t.phone(OFFHOOK);
        t.hungUp();
        t.phone(IDLE);
        assertEquals("1 ended/local in", say(t.take()));
        // A decline that never happened (unmarked) does not colour the next end.
        t.phone(RINGING);
        t.declined();
        t.unmarked();
        t.phone(IDLE);
        assertEquals("2 ended/missed in", say(t.take()));
    }

    /** A second call waiting while the first goes on: gone without an answer it was missed, the first goes on. */
    @Test
    public void aWaitingCall() {
        CallTracker t = new CallTracker();
        t.phone(RINGING);
        t.phone(OFFHOOK);
        t.phone(RINGING);
        assertEquals("1 active in, 2 ringing in", say(t.take()));
        t.phone(OFFHOOK);
        assertEquals("1 active in, 2 ended/missed in", say(t.take()));
        // Answered through Luch, both are up: Android does not say which one is held.
        t.phone(RINGING);
        t.answered();
        t.phone(OFFHOOK);
        assertEquals("1 active in, 3 active in", say(t.take()));
        t.phone(IDLE);
        assertEquals("1 ended/ended in, 3 ended/ended in", say(t.take()));
    }

    /** The dialer's notification may come before the telephony's state, or after: the call gets its name either way. */
    @Test
    public void whoIsCallingMayComeEarlyOrLate() {
        CallTracker early = new CallTracker();
        assertFalse(early.identity("+15550100", null));
        early.phone(RINGING);
        assertEquals("+15550100", early.take().get(0).number);

        CallTracker late = new CallTracker();
        late.phone(RINGING);
        assertTrue(late.identity(null, "Alice Example"));
        assertFalse("the same again is no change", late.identity(null, "Alice Example"));
        assertTrue(late.identity("+15550100", null));
        CallTracker.Call c = late.take().get(0);
        assertEquals("Alice Example", c.name);
        assertEquals("+15550100", c.number);
        // What was heard of one call is not the next one's.
        late.phone(IDLE);
        late.take();
        late.phone(RINGING);
        assertEquals(null, late.take().get(0).number);
    }

    @Test
    public void muteEndsWithTheCall() {
        CallTracker t = new CallTracker();
        t.phone(OFFHOOK);
        assertTrue(t.muted(true));
        assertFalse(t.muted(true));
        t.phone(IDLE);
        assertFalse(t.muted());
    }
}
