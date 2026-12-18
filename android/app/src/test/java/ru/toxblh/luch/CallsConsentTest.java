// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** Every computer is off until set to notify or voice, each by its certificate; a forgotten pairing is off again. */
public class CallsConsentTest {
    @Test
    public void offUntilSwitchedOnAndKept() {
        CallsFakes.Memory m = new CallsFakes.Memory();
        CallsConsent c = new CallsConsent(m);
        assertFalse(c.on("aa"));
        assertFalse(c.any());
        assertFalse(c.who());
        assertFalse(c.voice());
        assertEquals("off", c.mode("aa"));
        c.set("aa", "voice");
        c.set("dd", "notify");
        c.set("ee", "everything");
        c.setAdapter("aa", "00:1A:7D:DA:71:13");
        c.setWho(true);
        assertTrue(c.on("aa"));
        assertEquals("voice", c.mode("aa"));
        assertEquals("notify", c.mode("dd"));
        assertEquals("a setting nobody knows is off", "off", c.mode("ee"));
        assertFalse("another computer stays off", c.on("bb"));
        assertFalse(c.on(null));
        assertEquals("off", c.mode(null));
        CallsConsent again = new CallsConsent(m);
        assertTrue(again.on("aa"));
        assertEquals("notify", again.mode("dd"));
        assertEquals("00:1A:7D:DA:71:13", again.adapter("aa"));
        again.set("aa", "off");
        assertNull("off: the adapter it paired with is forgotten too", new CallsConsent(m).adapter("aa"));
        again.set("aa", "voice");
        assertTrue(again.who());
        assertFalse(again.voice());
    }

    @Test
    public void forgettingAPairingForgetsItsSwitch() {
        CallsFakes.Memory m = new CallsFakes.Memory();
        CallsConsent c = new CallsConsent(m);
        c.set("aa", "voice");
        c.set("bb", "notify");
        assertTrue(c.keep(Arrays.asList("bb", "cc")));
        assertFalse(c.on("aa"));
        assertTrue(c.on("bb"));
        assertFalse(c.keep(Arrays.asList("bb")));
        c.keep(Collections.<String>emptyList());
        assertFalse(new CallsConsent(m).any());
    }

    @Test
    public void anUnreadableStoreSwitchesNobodyOn() {
        CallsFakes.Memory m = new CallsFakes.Memory();
        m.json = "{\"modes\":{\"aa\":\"voice\"},";
        assertFalse(new CallsConsent(m).on("aa"));
    }

    /** What an earlier build of this branch kept (a list of the computers switched on) turns nobody on. */
    @Test
    public void onlyTheThreeSettingsCount() {
        CallsFakes.Memory m = new CallsFakes.Memory();
        m.json = "{\"on\":[\"aa\"],\"modes\":{\"bb\":\"loud\",\"cc\":\"notify\"}}";
        CallsConsent c = new CallsConsent(m);
        assertFalse(c.on("aa"));
        assertFalse(c.on("bb"));
        assertTrue(c.on("cc"));
        assertEquals(2, CallsConsent.rank("voice"));
        assertEquals(1, CallsConsent.rank("notify"));
        assertEquals(0, CallsConsent.rank("off"));
        assertEquals(0, CallsConsent.rank(null));
    }
}
