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
}
