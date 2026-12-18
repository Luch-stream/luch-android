// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** The phone's setup of calls for a computer: the same questions as on the computer, and a plain result. */
public class CallsFlowTest {
    private static final class Host implements CallsFlow.Host {
        boolean sees = true, bluetooth = true, connected = true;
        /** What Android's dialogs will grant when asked. */
        boolean grantSees, grantBluetooth;
        final List<String> did = new ArrayList<>();
        long now = 5_000;

        @Override
        public boolean seesCalls() {
            return sees;
        }

        @Override
        public boolean bluetooth() {
            return bluetooth;
        }

        @Override
        public void ask(String mode) {
            did.add("ask " + mode);
            sees |= grantSees;
            bluetooth |= grantBluetooth;
        }

        @Override
        public void set(String mode) {
            did.add("set " + mode);
        }

        @Override
        public boolean begin() {
            did.add("begin");
            return connected;
        }
    }

    private static CallsFlow flow(Host h) {
        return new CallsFlow(h, () -> h.now);
    }

    @Test
    public void yesIsVoiceThenBluetoothAndItsCheck() {
        Host h = new Host();
        CallsFlow f = flow(h);
        assertEquals(CallsFlow.Step.TAKE, f.step());
        f.yes();
        assertEquals("first, what is shared and why", CallsFlow.Step.WHY, f.step());
        assertEquals("voice", f.want());
        assertTrue("nothing is set or asked before the person agreed", h.did.isEmpty());
        f.agreed();
        assertEquals("[set voice, begin]", h.did.toString());
        assertEquals(CallsFlow.Step.CONNECTING, f.step());
        f.bt("pairing", null);
        assertEquals(CallsFlow.Step.PAIRING, f.step());
        f.bt("confirm", "123456");
        assertEquals(CallsFlow.Step.CONFIRM, f.step());
        assertEquals("123456", f.passkey());
        f.bt("bonded", null);
        assertEquals(CallsFlow.Step.CHECKING, f.step());
        f.bt("connected", null);
        assertEquals(CallsFlow.Step.DONE, f.step());
        assertEquals("voice", f.mode());
        assertTrue(f.voiceOk());
        assertNull(f.failure());
    }

    @Test
    public void noThenYesIsNotifyAndNoTwiceIsOff() {
        Host h = new Host();
        CallsFlow f = flow(h);
        f.no();
        assertEquals(CallsFlow.Step.NOTIFY, f.step());
        f.yes();
        assertEquals("notify", f.want());
        f.agreed();
        assertEquals("no Bluetooth is touched", "[set notify]", h.did.toString());
        assertEquals("notify", f.mode());
        assertEquals(CallsFlow.Step.DONE, f.step());

        Host h2 = new Host();
        CallsFlow off = flow(h2);
        off.no();
        off.no();
        assertEquals("[set off]", h2.did.toString());
        assertEquals("off", off.mode());
        assertNull(off.failure());
    }

    @Test
    public void notAgreeingToVoiceLeadsToTheSmallerQuestion() {
        Host h = new Host();
        CallsFlow f = flow(h);
        f.yes();
        f.no();
        assertEquals(CallsFlow.Step.NOTIFY, f.step());
        f.yes();
        f.no();
        assertEquals("off", f.mode());
        assertEquals("[set off]", h.did.toString());
    }

    @Test
    public void permissionsAreAskedAfterTheWhyAndARefusalIsSaid() {
        // Nothing granted, everything refused: off, and why.
        Host h = new Host();
        h.sees = false;
        h.bluetooth = false;
        CallsFlow f = flow(h);
        f.yes();
        f.agreed();
        assertEquals(CallsFlow.Step.PERMISSIONS, f.step());
        assertEquals("[ask voice]", h.did.toString());
        f.permissions();
        assertEquals("off", f.mode());
        assertEquals("no_permission", f.failure());
        assertFalse("nothing was set", h.did.contains("set voice"));

        // The phone permission given, Nearby devices refused: voice, the card and the buttons, no pairing.
        Host h2 = new Host();
        h2.sees = false;
        h2.bluetooth = false;
        h2.grantSees = true;
        CallsFlow g = flow(h2);
        g.yes();
        g.agreed();
        g.permissions();
        assertEquals("[ask voice, set voice]", h2.did.toString());
        assertEquals("voice", g.mode());
        assertEquals("no_permission", g.failure());
        assertFalse(g.voiceOk());

        // Both given: on to the pairing.
        Host h3 = new Host();
        h3.sees = false;
        h3.bluetooth = false;
        h3.grantSees = true;
        h3.grantBluetooth = true;
        CallsFlow k = flow(h3);
        k.yes();
        k.agreed();
        k.permissions();
        assertEquals(CallsFlow.Step.CONNECTING, k.step());
    }

    @Test
    public void theComputerIsWaitedForAndFailuresAreSaid() {
        Host h = new Host();
        h.connected = false;
        CallsFlow f = flow(h);
        f.yes();
        f.agreed();
        h.now += 2_000;
        f.tick();
        assertEquals("asked again until it connects", "[set voice, begin, begin]", h.did.toString());
        h.connected = true;
        f.tick();
        f.tick();
        assertEquals("once it heard, not again", 4, h.did.size());
        h.now += CallsFlow.CONNECT_MS;
        f.tick();
        assertEquals(CallsFlow.Step.DONE, f.step());
        assertEquals("the setting stays; only the pairing did not happen", "voice", f.mode());
        assertEquals("no_computer", f.failure());

        for (String reason : new String[] {"refused", "timeout", "no_hfp", "no_bluetooth", "mismatch"}) {
            Host hh = new Host();
            CallsFlow g = flow(hh);
            g.yes();
            g.agreed();
            g.bt("pairing", null);
            g.bt("failed", reason);
            assertEquals(reason, g.failure());
            assertEquals("voice", g.mode());
            assertFalse(g.voiceOk());
            g.bt("connected", null);
            assertFalse("what comes after the end changes nothing", g.voiceOk());
        }
    }

    @Test
    public void pairingAgainSkipsTheQuestions() {
        Host h = new Host();
        CallsFlow f = flow(h);
        f.pairAgain();
        assertEquals("[begin]", h.did.toString());
        f.bt("bonded", null);
        f.bt("connected", null);
        assertTrue(f.voiceOk());
    }
}
