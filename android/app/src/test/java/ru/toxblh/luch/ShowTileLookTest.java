// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** The "Show screen on TV" tile: on with the TV's name while showing, the picker otherwise, unlocking first. */
public class ShowTileLookTest {
    @Test
    public void tileValuesAreAndroidsOwn() {
        assertEquals(android.service.quicksettings.Tile.STATE_UNAVAILABLE, ShowTileLook.UNAVAILABLE);
        assertEquals(android.service.quicksettings.Tile.STATE_INACTIVE, ShowTileLook.INACTIVE);
        assertEquals(android.service.quicksettings.Tile.STATE_ACTIVE, ShowTileLook.ACTIVE);
    }

    @Test
    public void showingTheTileIsOnAndNamesTheTv() {
        ShowTileLook l = ShowTileLook.of("Living room TV", false);
        assertEquals(ShowTileLook.ACTIVE, l.state);
        assertEquals("Living room TV", l.tv);
        assertEquals(ShowTileLook.Click.STOP, ShowTileLook.click(true, false, false));
        assertEquals("stopping needs no unlock", ShowTileLook.Click.STOP, ShowTileLook.click(true, false, true));
    }

    @Test
    public void idleTheTileOffersThePicker() {
        ShowTileLook l = ShowTileLook.of(null, false);
        assertEquals(ShowTileLook.INACTIVE, l.state);
        assertNull(l.tv);
        assertEquals(R.string.show_tile_pick, l.subtitle);
        assertEquals(ShowTileLook.Click.PICK, ShowTileLook.click(false, false, false));
        assertEquals(ShowTileLook.Click.UNLOCK_THEN_PICK, ShowTileLook.click(false, false, true));
    }

    @Test
    public void receivingAScreenHereTheTileRests() {
        ShowTileLook l = ShowTileLook.of(null, true);
        assertEquals(ShowTileLook.UNAVAILABLE, l.state);
        assertEquals(R.string.show_tile_busy, l.subtitle);
        assertEquals(ShowTileLook.Click.NONE, ShowTileLook.click(false, true, false));
    }
}
