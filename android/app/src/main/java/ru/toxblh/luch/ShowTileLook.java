// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * What the "Show screen on TV" tile ({@link ShowTile}) looks like and what a tap on it does, from what this device
 * is doing: like Screen Mirroring in an iPhone's Control Center, the tile is on and names the TV while this screen is
 * shown there, and a tap stops it; otherwise a tap opens the TV picker, after unlocking when the phone is locked.
 * Plain Java.
 */
final class ShowTileLook {
    /** android.service.quicksettings.Tile's states, by value (the JVM tests have no Android). */
    static final int UNAVAILABLE = 0, INACTIVE = 1, ACTIVE = 2;

    enum Click {
        /** The TV picker, then Android's question about the capture. */
        PICK,
        /** The same once the person has unlocked the phone (the picker and the question need it). */
        UNLOCK_THEN_PICK,
        /** Stop showing this screen. */
        STOP,
        /** Nothing: this device receives a screen itself and cannot show its own meanwhile. */
        NONE
    }

    final int state;
    /** The TV it shows on, null when it shows nowhere. */
    final String tv;
    /** The line under the label when there is no TV to name: a string resource, 0 for none. */
    final int subtitle;

    private ShowTileLook(int state, String tv, int subtitle) {
        this.state = state;
        this.tv = tv;
        this.subtitle = subtitle;
    }

    /** {@code tv}: the receiver this screen is shown on now, null when none. */
    static ShowTileLook of(String tv, boolean receiving) {
        if (tv != null) return new ShowTileLook(ACTIVE, tv, 0);
        if (receiving) return new ShowTileLook(UNAVAILABLE, null, R.string.show_tile_busy);
        return new ShowTileLook(INACTIVE, null, R.string.show_tile_pick);
    }

    /** Stopping needs no unlock (as on an iPhone); picking a TV does. */
    static Click click(boolean sending, boolean receiving, boolean locked) {
        if (sending) return Click.STOP;
        if (receiving) return Click.NONE;
        return locked ? Click.UNLOCK_THEN_PICK : Click.PICK;
    }
}
