// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The receiver's tile is on only while the receiver runs; after Quit a tap starts it again, its switch kept. */
public class ReceiverTileTest {
    @Test
    public void runningTheTileIsOnAndATapSwitchesItOff() {
        assertTrue(ReceiverTile.on(true, true));
        assertEquals(ReceiverTile.Click.TOGGLE, ReceiverTile.click(false, true, true));
    }

    @Test
    public void quitTheTileIsOffAndATapStartsIt() {
        assertFalse(ReceiverTile.on(true, false));
        assertEquals(ReceiverTile.Click.START, ReceiverTile.click(false, true, false));
    }

    @Test
    public void switchedOffATapSwitchesItOn() {
        assertFalse(ReceiverTile.on(false, false));
        assertEquals(ReceiverTile.Click.TOGGLE, ReceiverTile.click(false, false, false));
    }

    @Test
    public void whileAPictureComesATapOpensIt() {
        assertEquals(ReceiverTile.Click.OPEN_SHOW, ReceiverTile.click(true, true, true));
    }
}
