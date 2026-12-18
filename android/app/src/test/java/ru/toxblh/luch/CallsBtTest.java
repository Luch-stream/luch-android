// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * Bluetooth paired over Luch (PROTOCOL.md 4r, calls_bt), the phone's side over a pretended Bluetooth: what it says
 * are the protocol's examples, the passkey goes on as the six digits the pairing shows, every failure has its reason.
 */
public class CallsBtTest {
    private static final String FP = "aa11", ADDR = "00:1A:7D:DA:71:13";

    private static JSONObject ex(String name) throws Exception {
        return CallsFakes.example("calls_bt", name);
    }

    private static boolean valid(String message, String json) throws Exception {
        return ProtocolSchema.errors(message, json).isEmpty();
    }

    private static void assertSame(String example, JSONObject got) throws Exception {
        assertTrue(example + ": " + got, CallsFakes.same(ex(example), got));
    }

    private static CallsFakes.Rig rig() {
        CallsFakes.Rig r = new CallsFakes.Rig();
        r.paired.add(FP);
        r.hub.set(FP, "voice");
        return r;
    }

    private static CallsFakes.Computer join(CallsFakes.Rig r) {
        CallsFakes.Computer pc = new CallsFakes.Computer();
        r.hub.joined(pc, FP, true, pc);
        pc.got.clear();
        return pc;
    }

    @Test
    public void thePasskeyIsSixDigits() {
        assertEquals("123456", CallsWire.passkey(123456));
        assertEquals("000042", CallsWire.passkey(42));
        assertEquals("000000", CallsWire.passkey(0));
        assertEquals("999999", CallsWire.passkey(999999));
        assertEquals("only six", "234567", CallsWire.passkey(1234567));
    }

    @Test
    public void aPairingGoesAsTheExamplesSay() throws Exception {
        CallsFakes.Rig r = rig();
        CallsFakes.Computer pc = join(r);
        assertNull(r.hub.bt(pc, FP, true, ex("pair")));
        assertSame("pairing", pc.last());
        assertEquals("[bond " + ADDR + "]", r.radio.did.toString());
        r.radio.events.passkey(123456);
        assertSame("confirm", pc.last());
        r.radio.bonded.add(ADDR);
        r.radio.events.bonded();
        assertSame("bonded", pc.last());
        r.now += 3_000;
        r.hub.tick();
        assertEquals("the hands-free link is not up yet: nothing more is said", 3, pc.got.size());
        r.radio.hfp.add(ADDR);
        r.hub.tick();
        assertSame("connected", pc.last());
        assertFalse(r.hub.btBusy());
        assertEquals("the adapter is remembered for a later check", ADDR, r.consent.adapter(FP));
        r.hub.bt(pc, FP, true, ex("check"));
        assertSame("connected", pc.last());
        for (JSONObject m : pc.got) assertTrue(m.toString(), valid("calls_bt", m.toString()));
    }

    @Test
    public void alreadyBondedIsSaidAtOnce() throws Exception {
        CallsFakes.Rig r = rig();
        r.radio.bonded.add(ADDR);
        r.radio.hfp.add(ADDR);
        CallsFakes.Computer pc = join(r);
        r.hub.bt(pc, FP, true, ex("pair"));
        assertSame("bonded", pc.got.get(0));
        assertSame("connected", pc.got.get(1));
        assertTrue("no second bond is made", r.radio.did.isEmpty());
    }

    @Test
    public void everyFailureHasItsReason() throws Exception {
        // Refused on either end.
        CallsFakes.Rig r = rig();
        CallsFakes.Computer pc = join(r);
        r.hub.bt(pc, FP, true, ex("pair"));
        r.radio.events.unbonded();
        assertSame("failed", pc.last());
        r.radio.events.bonded();
        r.radio.events.passkey(1);
        assertEquals("what comes after the end is not said", 2, pc.got.size());
        // Nobody answered the phone's dialog while the computer was pairable.
        r.hub.bt(pc, FP, true, ex("pair"));
        r.now += CallsBt.PAIR_MS;
        r.hub.tick();
        assertEquals("timeout", pc.last().getString("reason"));
        // Bonded, the hands-free link never came.
        r.hub.bt(pc, FP, true, ex("pair"));
        r.radio.bonded.add(ADDR);
        r.radio.events.bonded();
        r.now += CallsBt.HFP_MS;
        r.hub.tick();
        assertSame("no-hfp", pc.last());
        r.hub.bt(pc, FP, true, ex("check"));
        assertEquals("no_hfp", pc.last().getString("reason"));
        // The system would not start; Bluetooth off; no permission.
        r.radio.bonded.clear();
        r.radio.refuses = true;
        r.hub.bt(pc, FP, true, ex("pair"));
        assertEquals("refused", pc.last().getString("reason"));
        r.hub.bt(pc, FP, true, ex("check"));
        assertEquals("not_bonded", pc.last().getString("reason"));
        r.radio.problem = "no_bluetooth";
        r.hub.bt(pc, FP, true, ex("pair"));
        assertEquals("no_bluetooth", pc.last().getString("reason"));
        r.radio.problem = "no_permission";
        r.hub.bt(pc, FP, true, ex("pair"));
        assertEquals("no_permission", pc.last().getString("reason"));
        r.hub.bt(pc, FP, true, ex("check"));
        assertEquals("no_permission", pc.last().getString("reason"));
        for (JSONObject m : pc.got) assertTrue(m.toString(), valid("calls_bt", m.toString()));
        assertFalse(r.hub.btBusy());
    }

    @Test
    public void onlyInVoiceAndOnlyWithAnAddress() throws Exception {
        CallsFakes.Rig r = rig();
        CallsFakes.Computer pc = join(r);
        assertEquals("the phone cannot begin by itself: it has no address", "failed",
                r.hub.bt(pc, FP, true, ex("pair-please")).getString("code"));
        assertEquals("failed", r.hub.bt(pc, FP, true,
                new JSONObject("{\"t\":\"calls_bt\",\"do\":\"pair\",\"addr\":\"00:1a:7d:da:71:13\"}")).getString("code"));
        assertEquals("not_allowed", r.hub.bt(pc, FP, false, ex("pair")).getString("code"));
        assertEquals("not_allowed", r.hub.bt(new Object(), FP, true, ex("pair")).getString("code"));
        r.hub.set(FP, "notify");
        assertEquals("not_allowed", r.hub.bt(pc, FP, true, ex("pair")).getString("code"));
        assertEquals("not_allowed", r.hub.bt(pc, FP, true, ex("check")).getString("code"));
        assertTrue(r.radio.did.isEmpty());
    }

    @Test
    public void thePhonesPersonBeginsAndTheComputerAnswers() throws Exception {
        CallsFakes.Rig r = rig();
        assertFalse("no connection of the computer: nobody to ask", r.hub.btBegin(FP));
        CallsFakes.Computer pc = join(r);
        assertTrue(r.hub.btBegin(FP));
        assertSame("pair-please", pc.last());
        r.hub.bt(pc, FP, true, ex("pair"));
        assertSame("pairing", pc.last());
    }

    @Test
    public void aComputerThatLeftIsToldNothingMore() throws Exception {
        CallsFakes.Rig r = rig();
        CallsFakes.Computer pc = join(r);
        r.hub.bt(pc, FP, true, ex("pair"));
        r.hub.left(pc);
        assertTrue(r.radio.did.contains("done"));
        r.radio.events.passkey(123456);
        r.radio.events.bonded();
        assertEquals(1, pc.got.size());
    }

    @Test
    public void theLogHasNoAddress() throws Exception {
        CallsFakes.Rig r = rig();
        CallsFakes.Computer pc = join(r);
        r.hub.bt(pc, FP, true, ex("pair"));
        r.radio.events.passkey(123456);
        for (String line : r.lines) {
            assertFalse(line, line.contains(ADDR));
            assertFalse(line, line.contains("123456"));
        }
    }
}
