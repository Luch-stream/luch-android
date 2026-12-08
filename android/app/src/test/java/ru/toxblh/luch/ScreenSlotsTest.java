// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** A show being opened and an open_app being opened each have a slot: one never cancels the other (ScreenOpener). */
public class ScreenSlotsTest {
    @Test
    public void anOpenAppLeavesTheShowBeingOpenedAlone() {
        ScreenSlots<String> s = new ScreenSlots<>();
        assertNull(s.put(false, "media"));
        assertNull("nothing of the show's to cancel", s.put(true, "open_app"));
        assertEquals("media", s.get(false));
        assertEquals("open_app", s.get(true));
    }

    @Test
    public void theSameKindReplacesItself() {
        ScreenSlots<String> s = new ScreenSlots<>();
        s.put(false, "media");
        assertEquals("the old show's plan is cancelled", "media", s.put(false, "photo"));
        s.put(true, "first app");
        assertEquals("first app", s.put(true, "second app"));
        assertEquals("photo", s.get(false));
    }

    @Test
    public void leavingClearsOnlyItsOwnSlotAndOnlyItself() {
        ScreenSlots<String> s = new ScreenSlots<>();
        s.put(false, "media");
        s.put(true, "open_app");
        s.leave(true, "an older app");
        assertEquals("a replaced one does not clear its successor", "open_app", s.get(true));
        s.leave(true, "open_app");
        assertNull(s.get(true));
        assertEquals("media", s.get(false));
        s.leave(false, "media");
        assertNull(s.get(false));
    }
}
