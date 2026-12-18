// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** Calls are off for every computer until switched on, each by its certificate; a forgotten pairing is off again. */
public class CallsConsentTest {
    @Test
    public void offUntilSwitchedOnAndKept() {
        CallsFakes.Memory m = new CallsFakes.Memory();
        CallsConsent c = new CallsConsent(m);
        assertFalse(c.on("aa"));
        assertFalse(c.any());
        assertFalse(c.who());
        assertFalse(c.voice());
        c.set("aa", true);
        c.setWho(true);
        assertTrue(c.on("aa"));
        assertFalse("another computer stays off", c.on("bb"));
        assertFalse(c.on(null));
        CallsConsent again = new CallsConsent(m);
        assertTrue(again.on("aa"));
        assertTrue(again.who());
        assertFalse(again.voice());
    }

    @Test
    public void forgettingAPairingForgetsItsSwitch() {
        CallsFakes.Memory m = new CallsFakes.Memory();
        CallsConsent c = new CallsConsent(m);
        c.set("aa", true);
        c.set("bb", true);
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
        m.json = "{\"on\":[\"aa\",";
        assertFalse(new CallsConsent(m).on("aa"));
    }
}
