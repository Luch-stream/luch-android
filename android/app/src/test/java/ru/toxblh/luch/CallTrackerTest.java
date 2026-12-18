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

    /**
     * The telephony's last word of a call, and the dialer's notification as it goes, come after the call is over
     * (seen on the emulator: the next call, dialled at once, got the last caller's number): dropped, not kept for the
     * next call. And what was heard long before a call is not that call's either.
     */
    @Test
    public void whatComesAfterACallIsNotTheNextCalls() {
        long[] now = {0};
        CallTracker t = new CallTracker(1, () -> now[0]);
        t.phone(RINGING);
        t.identity("+15550100", "Alice Example");
        t.phone(IDLE);
        t.take();
        now[0] += 300;
        assertFalse(t.identity("+15550100", "Alice Example"));
        now[0] += 200;
        t.phone(OFFHOOK);
        CallTracker.Call next = t.take().get(0);
        assertEquals(null, next.number);
        assertEquals(null, next.name);
        t.phone(IDLE);
        t.take();
        // Heard well after the call, and then no call for a long while: stale.
        now[0] += CallTracker.LATE_MS;
        t.identity("+15550177", null);
        now[0] += CallTracker.EARLY_MS + 1;
        t.phone(RINGING);
        assertEquals(null, t.take().get(0).number);
        // Heard a moment before its call: that call's.
        t.phone(IDLE);
        now[0] += CallTracker.LATE_MS;
        t.identity("+15550177", null);
        now[0] += 100;
        t.phone(RINGING);
        assertEquals("+15550177", t.take().get(1).number);
        // A number a computer dialled is that call's, whatever was heard just before.
        t.phone(IDLE);
        t.take();
        now[0] += CallTracker.LATE_MS;
        t.identity("+15550100", null);
        t.dialed("+15550123");
        t.phone(OFFHOOK);
        assertEquals("+15550123", t.take().get(0).number);
    }

    /** Calls switched on in the middle of a call: it is listed, without a direction nobody knows. */
    @Test
    public void aCallAlreadyUpHasNoDirection() throws Exception {
        CallTracker t = new CallTracker();
        assertFalse(t.found(IDLE));
        assertTrue(t.found(OFFHOOK));
        java.util.List<CallTracker.Call> calls = t.take();
        assertEquals("1 active null", say(calls));
        org.json.JSONObject msg = CallsWire.calls(calls, false);
        assertFalse(msg.getJSONArray("calls").getJSONObject(0).has("dir"));
        assertEquals(java.util.Collections.emptyList(), ProtocolSchema.errors("calls", msg.toString()));
        CallTracker ringing = new CallTracker();
        ringing.found(RINGING);
        assertEquals("ringing is always someone calling", "1 ringing in", say(ringing.take()));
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
