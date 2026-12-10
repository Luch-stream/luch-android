// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** The phone's answer to a receiver asking for control (PROTOCOL.md 4i): the hello, the gate, the grant. */
public class SenderInputTest {
    @Test
    public void theHelloWantsInputFromAndroid7() {
        assertArrayEquals(new String[] {"mirror", "show"}, SenderInput.want(23));
        assertArrayEquals(new String[] {"mirror", "show", "input"}, SenderInput.want(24));
    }

    @Test
    public void theServiceOffIsANoAndAskedAgainOnceItIsOn() {
        SenderInput.Gate g = new SenderInput.Gate();
        assertEquals("no", g.request(InputWords.Reason.SERVICE_OFF));
        assertNull(g.answered);
        assertNull(g.request(null));
        assertTrue(g.ask());
        assertFalse(g.ask());   // the question is up already
        g.answer("once");
        assertTrue(g.granted());
        assertEquals("once", g.request(null));
        assertFalse(g.ask());
    }

    @Test
    public void noHoldsForTheSession() {
        SenderInput.Gate g = new SenderInput.Gate();
        assertTrue(g.ask());
        g.answer("no");
        assertFalse(g.granted());
        assertEquals("no", g.request(null));
    }

    @Test
    public void theGrant() throws Exception {
        JSONObject m = SenderInput.message("always", 0xabcL, new int[] {411, 914}, true);
        assertEquals("input", m.getString("t"));
        assertEquals("always", m.getString("grant"));
        assertEquals("0000000000000abc", m.getString("token"));
        assertEquals("[\"touch\",\"pointer\",\"keyboard\"]", m.getJSONArray("accept").toString());
        assertEquals("[411,914]", m.getJSONArray("area").toString());
        assertTrue(m.getBoolean("sealed"));
        assertEquals(0xabcL, InputWire.parseToken(m.getString("token")));
        assertFalse(SenderInput.message("once", -1L, new int[] {1, 1}, false).has("sealed"));
        assertEquals("ffffffffffffffff", SenderInput.message("once", -1L, new int[] {1, 1}, false).getString("token"));
        JSONObject no = SenderInput.message("no", 5, new int[] {1, 1}, true);
        assertEquals(2, no.length());
        assertEquals("no", no.getString("grant"));
    }

    @Test
    public void controlTakenBackAsksAgain() throws Exception {
        SenderInput.Gate g = new SenderInput.Gate();
        g.ask();
        g.answer("always");
        g.revoke();
        assertFalse(g.granted());
        assertNull(g.request(null));
        assertTrue(g.ask());
        assertEquals("off", SenderInput.offMessage().getString("grant"));
    }

    /** A flow replaced by a new picture's: what its reader still hands it brings nothing, nothing is left down. */
    @Test
    public void aReleasedFlowTakesNothingMore() {
        java.util.List<String> sunk = new java.util.ArrayList<>();
        SenderInput.Flow f = new SenderInput.Flow(0xaa, null, java.net.InetAddress.getLoopbackAddress(), 1,
                sink(sunk));
        byte[] down = InputSealedTest.hex("0300000000000001000003e800000000000000aa"
                + "010901" + "000180004000" + "0000");
        assertEquals(1, f.take(down, down.length, 0).size());
        assertEquals("TOUCH_UP", f.release(true).get(0).type.name());
        byte[] again = InputSealedTest.hex("0300000000000002000003e800000000000000aa"
                + "010901" + "000180004000" + "0000");
        assertEquals(0, f.take(again, again.length, 20).size());
        assertEquals(0, f.release(true).size());
        assertEquals(0, f.watchdog(10_000).size());
        // the session's end: its release goes with control's end, then only empty ends (ignored once unowned)
        assertEquals(java.util.Arrays.asList("TOUCH_DOWN", "end:TOUCH_UP", "end:"), sunk);
    }

    /** A new picture's flow takes over: the old one's release is plain events, control goes on. */
    @Test
    public void aFlowReplacedIsNoEndOfControl() {
        java.util.List<String> sunk = new java.util.ArrayList<>();
        SenderInput.Flow f = new SenderInput.Flow(0xaa, null, java.net.InetAddress.getLoopbackAddress(), 1,
                sink(sunk));
        byte[] down = InputSealedTest.hex("0300000000000001000003e800000000000000aa"
                + "010901" + "000180004000" + "0000");
        f.take(down, down.length, 0);
        f.release(false);
        f.letGo();   // dead: nothing held, still control's end when taken back
        assertEquals(java.util.Arrays.asList("TOUCH_DOWN", "TOUCH_UP", "end:"), sunk);
    }

    private static SenderInput.Sink sink(java.util.List<String> sunk) {
        return new SenderInput.Sink() {
            @Override
            public void put(java.util.List<InputTracker.Event> events) {
                for (InputTracker.Event e : events) sunk.add(e.type.name());
            }

            @Override
            public void end(java.util.List<InputTracker.Event> release) {
                StringBuilder b = new StringBuilder("end:");
                for (InputTracker.Event e : release) b.append(e.type.name());
                sunk.add(b.toString());
            }
        };
    }
}
