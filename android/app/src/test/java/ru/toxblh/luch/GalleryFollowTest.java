// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class GalleryFollowTest {
    @Test
    public void eachTurnOfTheTvIsFollowedOnce() {
        GalleryFollow f = new GalleryFollow();
        f.reset(0);
        assertEquals(5, f.follow(1, 5, 4, false));
        // the same state told again (a video's clock, the notification): the phone has turned already
        assertEquals(-1, f.follow(1, 5, 5, false));
        // the person swiped back to 4 meanwhile: no new turn of the TV's, the phone stays
        assertEquals(-1, f.follow(1, 5, 4, false));
        assertEquals(6, f.follow(2, 6, 4, false));
    }

    @Test
    public void notUnderAMovingFinger() {
        GalleryFollow f = new GalleryFollow();
        f.reset(0);
        assertEquals(-1, f.follow(1, 5, 4, true));
        // the turn was seen while dragging: the phone's own turn, sent when the finger lets go, wins
        assertEquals(-1, f.follow(1, 5, 4, false));
    }

    @Test
    public void nothingToDoWhenAlreadyThereOrNotInTheList() {
        GalleryFollow f = new GalleryFollow();
        f.reset(0);
        assertEquals(-1, f.follow(1, 4, 4, false));
        assertEquals(-1, f.follow(2, -1, 4, false));
    }

    @Test
    public void whatTheTvDidBeforeTheViewLookedIsNotFollowed() {
        GalleryFollow f = new GalleryFollow();
        assertEquals(-1, f.follow(3, 7, 2, false));
        assertEquals(8, f.follow(4, 8, 2, false));
        // a new show counts from 0 again
        assertEquals(-1, f.follow(0, 1, 2, false));
        assertEquals(3, f.follow(1, 3, 2, false));
    }
}
