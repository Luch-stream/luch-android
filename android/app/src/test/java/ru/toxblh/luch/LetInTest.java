// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** What a stranger's first lines on the plain port get (PROTOCOL.md 1e, 3a). */
public class LetInTest {
    private static ControlServer.Arrival plain(String token) throws Exception {
        return ControlServer.arrival(new JSONObject("{\"t\":\"hello\"}"), false, false, token);
    }

    /** Only the token shown on this TV lets a sender in without the question; a wrong one is as good as none. */
    @Test
    public void aWrongTokenIsAskedAboutLikeNone() throws Exception {
        assertEquals(ControlServer.Arrival.ASK, plain(null));
        assertEquals(ControlServer.Arrival.ASK, plain(Card.Pairing.check("x", false)));
        assertEquals(ControlServer.Arrival.ASK, plain("bad"));
        assertEquals(ControlServer.Arrival.LET_IN, plain("ok"));
    }

    /** A guesser gets a few tries a minute: after them even the right token is "bad" until the minute is over. */
    @Test
    public void theTokenCannotBeGuessedByTrying() {
        Card.Pairing.Tries tries = new Card.Pairing.Tries();
        long now = 1_000_000;
        for (int i = 0; i < Card.Pairing.Tries.MAX; i++) {
            assertTrue("try " + i, tries.open(now));
            tries.wrong(now);
        }
        assertFalse(tries.open(now + 59_000));
        assertTrue(tries.open(now + 60_000));
    }

    /** JSON nested deeper than any message of the protocol never reaches the parser, whose recursion would end the app. */
    @Test
    public void deepNestingIsRefused() {
        assertFalse(ControlServer.tooDeep("{\"t\":\"photo\",\"items\":[{\"url\":\"http://a/[[[\",\"x\":{\"y\":[1]}}]}"));
        StringBuilder text = new StringBuilder("{\"t\":\"hello\",\"name\":\"\\\"");
        for (int i = 0; i < 1000; i++) text.append('[');
        assertFalse("brackets inside a string are text", ControlServer.tooDeep(text + "\"}"));
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 60_000; i++) deep.append('[');
        assertTrue(ControlServer.tooDeep(deep.toString()));
        assertTrue(ControlServer.tooDeep("{\"a\":" + deep + "}"));
    }
}
