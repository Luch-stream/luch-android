// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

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
}
