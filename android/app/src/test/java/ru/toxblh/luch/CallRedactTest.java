// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.json.JSONObject;
import org.junit.Test;

/** A call in the log and in reports: its id, state and direction; its number a count of digits; its name hidden. */
public class CallRedactTest {
    @Test
    public void aNumberIsACountOfDigits() {
        assertEquals("a number of 11 digits", CallRedact.number("+1 (555) 010-0123"));
        assertEquals("a number of 3 digits", CallRedact.number("112"));
        assertEquals("no number", CallRedact.number(null));
        assertEquals("no number", CallRedact.number("Private number"));
    }

    @Test
    public void aCallSaysNothingOfWhoItIs() {
        CallTracker.Call c = new CallTracker.Call("7", "ended", "in");
        c.end = "missed";
        c.number = "+15550100";
        c.name = "Alice Example";
        c.line = "Work SIM";
        String line = CallRedact.call(c);
        assertEquals("call 7 ended (missed) in, a number of 8 digits, a name, a line", line);
        c.name = null;
        c.number = null;
        c.line = null;
        assertEquals("call 7 ended (missed) in, no number, no name", CallRedact.call(c));
    }

    @Test
    public void aCommandIsLoggedWithoutWhatItCarries() throws Exception {
        String dial = CallRedact.cmd(CallsWire.cmd(new JSONObject("{\"do\":\"dial\",\"number\":\"+15550123\"}")));
        assertEquals("dial a number of 8 digits", dial);
        String tones = CallRedact.cmd(CallsWire.cmd(new JSONObject("{\"do\":\"tones\",\"id\":\"1\",\"tones\":\"4921#\"}")));
        assertEquals("tones call 1 5 tones", tones);
        assertFalse("a PIN typed as tones is as private as a number", tones.contains("4921"));
    }

    /** A telephony failure is logged by its kind: its message may quote the number dialled. */
    @Test
    public void aFailureIsItsKindOnly() {
        assertEquals("SecurityException",
                CallRedact.failure(new SecurityException("not allowed to call tel:+15550123")));
        // And what a report would keep of the same exception, were one ever handed to Reports: Reports.scrub hides
        // links, so the calls code never hands it one with a number outside a tel: link. CallRedact is the rule.
        assertFalse(CallRedact.failure(new IllegalStateException("+15550123")).contains("555"));
    }
}
