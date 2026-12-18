// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * The three settings and their setup (PROTOCOL.md 4r), the phone against a pretended computer that says the
 * protocol's examples: more than a computer has is the phone's person's to allow, less is done at once, and what the
 * phone answers are the examples too.
 */
public class CallsSetupTest {
    private static final String FP = "aa11", OTHER = "bb22";

    private static JSONObject ex(String name) throws Exception {
        return CallsFakes.example("calls_setup", name);
    }

    private static boolean valid(String message, String json) throws Exception {
        return ProtocolSchema.errors(message, json).isEmpty();
    }

    private static void assertSame(String example, JSONObject got) throws Exception {
        JSONObject want = ex(example);
        // The examples' phone is a Pixel 8 with nothing but Bluetooth for the voice.
        assertTrue(example + ": " + got, CallsFakes.same(want, got));
    }

    private static CallsFakes.Rig rig() {
        CallsFakes.Rig r = new CallsFakes.Rig();
        r.paired.add(FP);
        r.paired.add(OTHER);
        r.hub.btName("Pixel 8");
        return r;
    }

    @Test
    public void everyExampleIsValidAndTheWelcomesAreWhatThePhoneSays() throws Exception {
                for (String n : CallsFakes.examples("calls_setup")) assertTrue(n, valid("calls_setup", ex(n).toString()));
        for (String n : CallsFakes.examples("calls_bt")) {
            assertTrue(n, valid("calls_bt", CallsFakes.example("calls_bt", n).toString()));
        }
        CallsFakes.Rig r = rig();
        assertTrue(CallsFakes.same(r.hub.welcome(FP, true),
                CallsFakes.example("welcome", "android-phone-calls-off").getJSONObject("calls")));
        r.hub.set(FP, "notify");
        assertTrue(CallsFakes.same(r.hub.welcome(FP, true),
                CallsFakes.example("welcome", "android-phone-calls-notify").getJSONObject("calls")));
        r.hub.set(FP, "voice");
        assertTrue(CallsFakes.same(r.hub.welcome(FP, true), ex("set-voice").getJSONObject("calls")));
    }

    @Test
    public void moreIsAskedOnThePhoneAndLessIsDoneAtOnce() throws Exception {
        CallsFakes.Rig r = rig();
        CallsFakes.Computer pc = new CallsFakes.Computer();
        assertTrue(r.hub.joined(pc, FP, true, pc));
        assertTrue("off: nothing is said until it asks", pc.got.isEmpty());

        // off -> notify: the person is asked, says yes.
        assertNull(r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-notify")));
        assertSame("asking", pc.last());
        assertEquals("[Linux Laptop wants notify]", r.asked.toString());
        assertEquals("nothing is set before the yes", "off", r.consent.mode(FP));
        r.answer.allow();
        assertSame("set-notify", pc.got.get(1));
        assertTrue("now it gets the calls", CallsFakes.same(pc.last(), CallsFakes.example("calls", "idle")));
        assertEquals(Boolean.TRUE, r.watching);
        r.answer.allow();
        r.answer.deny("denied");
        assertEquals("an answer counts once", 3, pc.got.size());

        // notify -> voice: asked again; the same -> said again, nobody asked; voice -> off: at once.
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
        assertEquals(2, r.asked.size());
        r.answer.allow();
        assertSame("set-voice", pc.last());
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
        assertSame("set-voice", pc.last());
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-notify"));
        assertSame("set-notify", pc.last());
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-off"));
        assertSame("set-off", pc.last());
        assertEquals("less needed no question", 2, r.asked.size());
        assertEquals(Boolean.FALSE, r.watching);
        assertTrue("a connection of the computer heard it: its ask port is not used", r.told.isEmpty());
    }

    @Test
    public void aNoIsSaidAndThreeOfThemEndTheAsking() throws Exception {
        CallsFakes.Rig r = rig();
        CallsFakes.Computer pc = new CallsFakes.Computer();
        r.hub.joined(pc, FP, true, pc);
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
        r.answer.deny("denied");
        assertSame("refused", pc.last());
        assertEquals("off", r.consent.mode(FP));
        for (String reason : new String[] {"dismissed", "timeout"}) {
            r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
            r.answer.deny(reason);
            assertEquals(reason, pc.last().getString("reason"));
        }
        // Closing the card or not answering is no "no": only denials count towards the limit.
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
        r.answer.deny("denied");
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
        r.answer.deny("denied");
        int asked = r.asked.size();
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
        assertEquals("three denials: the person is not asked again", asked, r.asked.size());
        assertSame("refused", pc.last());
        r.now += CallsHub.DENY_WINDOW_MS;
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
        assertEquals("an hour later it may ask again", asked + 1, r.asked.size());
    }

    @Test
    public void oneQuestionAtATimeAndOnlyAPairedComputerAsks() throws Exception {
        CallsFakes.Rig r = rig();
        CallsFakes.Computer pc = new CallsFakes.Computer(), other = new CallsFakes.Computer();
        r.hub.joined(pc, FP, true, pc);
        r.hub.joined(other, OTHER, true, other);
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-voice"));
        r.hub.setup(other, OTHER, true, "Desk PC", ex("want-notify"));
        assertEquals("busy", other.last().getString("reason"));
        assertEquals(1, r.asked.size());
        // Not paired, not on TLS, or a connection that did not say it wants calls: an error, nobody asked.
        CallsFakes.Computer stranger = new CallsFakes.Computer();
        assertEquals("not_allowed", r.hub.setup(stranger, "cc33", true, "X", ex("want-voice")).getString("code"));
        assertEquals("not_allowed", r.hub.setup(pc, FP, false, "X", ex("want-voice")).getString("code"));
        assertEquals("not_allowed", r.hub.setup(new Object(), FP, true, "X", ex("want-voice")).getString("code"));
        assertEquals("failed", r.hub.setup(pc, FP, true, "X", new JSONObject("{\"t\":\"calls_setup\",\"want\":\"all\"}"))
                .getString("code"));
        assertEquals(1, r.asked.size());
        // The pairing is forgotten while the question is up: a yes sets nothing.
        r.paired.remove(FP);
        r.answer.allow();
        assertEquals("off", r.consent.mode(FP));
    }

    @Test
    public void allowedWithoutThePermissionIsNotSet() throws Exception {
        CallsFakes.Rig r = rig();
        r.permitted = false;
        CallsFakes.Computer pc = new CallsFakes.Computer();
        r.hub.joined(pc, FP, true, pc);
        r.hub.setup(pc, FP, true, "Linux Laptop", ex("want-notify"));
        r.answer.allow();
        assertEquals("no_permission", pc.last().getString("reason"));
        assertEquals("off", pc.last().getString("mode"));
        assertTrue(valid("calls_setup", pc.last().toString()));
    }

    @Test
    public void aChangeOnThePhoneIsToldOnTheConnectionOrOnTheAskPort() throws Exception {
        CallsFakes.Rig r = rig();
        r.hub.set(FP, "voice");
        assertEquals("no connection of that computer: its ask port", "[aa11 voice]", r.told.toString());
        CallsFakes.Computer pc = new CallsFakes.Computer();
        r.hub.joined(pc, FP, true, pc);
        r.hub.set(FP, "notify");
        assertSame("set-notify", pc.last());
        r.hub.set(FP, "notify");
        assertEquals("nothing changed: nothing said", 2, pc.got.size());
        assertEquals(1, r.told.size());
        assertTrue(CallsFakes.same(ex("ask-port"),
                CallsWire.setupTold("3f6c2b1e-8a4d-4c7b-9e21-5d0a7c9b1e42", "Pixel 8", "voice")));
    }

    @Test
    public void notifyShowsTheCallAndMayOnlyDecline() throws Exception {
        CallsFakes.Rig r = rig();
        r.hub.set(FP, "notify");
        CallsFakes.Computer pc = new CallsFakes.Computer();
        r.hub.joined(pc, FP, true, pc);
        r.hub.phone(CallTracker.Phone.RINGING);
        assertEquals("calls", pc.last().getString("t"));
        for (String n : CallsFakes.examples("call_cmd")) {
            JSONObject cmd = CallsFakes.example("call_cmd", n);
            JSONObject e = r.hub.command(FP, true, cmd);
            if (cmd.getString("do").equals("decline")) assertNull(n, e);
            else assertEquals(n, "cannot", e.getString("code"));
        }
        assertEquals("[decline]", r.phone.did.toString());
        assertEquals("not_allowed", r.hub.voice(pc, FP, true, java.net.InetAddress.getLoopbackAddress(),
                CallsFakes.example("call_voice", "start")).getString("code"));
        assertEquals("not_allowed", r.hub.bt(pc, FP, true, CallsFakes.example("calls_bt", "pair")).getString("code"));
        assertFalse(r.hub.btBegin(FP));
        assertTrue(r.radio.did.isEmpty());
    }
}
