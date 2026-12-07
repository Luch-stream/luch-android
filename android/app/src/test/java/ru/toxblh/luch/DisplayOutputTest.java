// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Test;

/** hw.display.output (PROTOCOL.md 5): the mode the screen really shows, turned the way `current` stands. */
public class DisplayOutputTest {
    @Test
    public void aTvDrawingItsMenusAt1080pShows4k() {
        // A projector whose UI is 1920x1080 while the panel runs 3840x2160 (wm size override).
        assertEquals("3840x2160@60", Caps.output(3840, 2160, 60f, 1920, 1080));
    }

    @Test
    public void aTvWithoutAnOverrideSaysTheSameAsCurrent() {
        assertEquals("1920x1080@50", Caps.output(1920, 1080, 50f, 1920, 1080));
    }

    @Test
    public void aPhoneHeldUprightIsUpright() {
        // Physical sizes are in the natural orientation: a phone's is upright already.
        assertEquals("1344x2992@120", Caps.output(1344, 2992, 120f, 1008, 2244));
    }

    @Test
    public void aPhoneOnItsSideIsTurnedLikeCurrent() {
        assertEquals("2992x1344@120", Caps.output(1344, 2992, 120f, 2244, 1008));
    }

    @Test
    public void aTabletWhoseNaturalWayIsOnItsSideHeldUpright() {
        assertEquals("1600x2560@60", Caps.output(2560, 1600, 60f, 1600, 2560));
    }

    @Test
    public void theRateIsRounded() {
        assertEquals("3840x2160@60", Caps.output(3840, 2160, 59.94f, 1920, 1080));
    }

    @Test
    public void theWelcomeAndTheDisplayMessageCarryOutput() throws Exception {
        // One helper fills both: the welcome's hw.display and the `display` message (PROTOCOL.md 4a, 5).
        JSONObject welcome = Caps.stands(new JSONObject(), 1920, 1080, 60f, 0, 3840, 2160, 60f);
        assertEquals("1920x1080@60", welcome.getString("current"));
        assertEquals("3840x2160@60", welcome.getString("output"));
        assertEquals(0, welcome.getInt("rotation"));
        JSONObject message = Caps.stands(new JSONObject().put("t", "display"), 2244, 1008, 120f, 1, 1344, 2992, 120f);
        assertEquals("display", message.getString("t"));
        assertEquals("2244x1008@120", message.getString("current"));
        assertEquals("2992x1344@120", message.getString("output"));
        assertEquals(90, message.getInt("rotation"));
    }

    @Test
    public void withoutAModeThereIsNoOutput() throws Exception {
        // Android 5 has no Display.Mode: no output, and a sender aims at current.
        JSONObject old = Caps.stands(new JSONObject(), 1920, 1080, 60f, 0, 0, 0, 0f);
        assertEquals("1920x1080@60", old.getString("current"));
        assertEquals(false, old.has("output"));
    }
}
