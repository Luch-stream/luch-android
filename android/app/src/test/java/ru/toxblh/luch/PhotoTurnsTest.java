// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class PhotoTurnsTest {
    @Test
    public void theTvSayingBackTheFirstPhotoIsAnEcho() {
        PhotoTurns t = new PhotoTurns(0);
        t.reset(2, 0);
        assertEquals(PhotoTurns.Heard.ECHO, t.heard(2, 100));
        assertEquals(2, t.index());
    }

    @Test
    public void theRemotesTurnIsTheTvsOwn() {
        PhotoTurns t = new PhotoTurns(0);
        t.reset(2, 0);
        t.heard(2, 100);
        assertEquals(PhotoTurns.Heard.TV, t.heard(3, 5_000));
        assertEquals(3, t.index());
    }

    @Test
    public void swipesSaidBackInTurnAreEchoes() {
        PhotoTurns t = new PhotoTurns(0);
        t.reset(0, 0);
        t.heard(0, 10);
        t.sent(1, 100);
        t.sent(2, 150);
        t.sent(3, 200);
        // the receiver skipped saying 2: 1, then 3
        assertEquals(PhotoTurns.Heard.ECHO, t.heard(1, 250));
        assertEquals(PhotoTurns.Heard.ECHO, t.heard(3, 300));
        assertEquals(3, t.index());
        // nothing of the phone's is on its way any more: the next one is the remote's, however soon
        assertEquals(PhotoTurns.Heard.TV, t.heard(4, 350));
    }

    /**
     * The remote pressed just before the phone's turn reached the TV: its photo_index comes first, then the echo of
     * the phone's. The phone must end on the phone's turn, which is where the TV ends too, not on the remote's.
     */
    @Test
    public void aRemoteTurnCrossingThePhonesIsStale() {
        PhotoTurns t = new PhotoTurns(0);
        t.reset(0, 0);
        t.heard(0, 10);
        t.sent(3, 1_000);
        assertEquals(PhotoTurns.Heard.STALE, t.heard(1, 1_050));
        assertEquals(3, t.index());
        assertEquals(PhotoTurns.Heard.ECHO, t.heard(3, 1_100));
        assertEquals(3, t.index());
    }

    /** An older receiver says nothing back for a turn to the photo already up: the phone does not wait for it forever. */
    @Test
    public void aTurnNeverSaidBackStopsCountingAfterAWhile() {
        PhotoTurns t = new PhotoTurns(0);
        t.reset(0, 0);
        t.heard(0, 10);
        t.sent(1, 1_000);
        assertEquals(PhotoTurns.Heard.TV, t.heard(5, 1_000 + PhotoTurns.IN_FLIGHT_MS + 1));
        assertEquals(5, t.index());
    }

    @Test
    public void aVideoInsteadOfPhotosWaitsForNothing() {
        PhotoTurns t = new PhotoTurns(0);
        t.reset(4, 0);
        t.reset(-1, 10);
        assertEquals(PhotoTurns.Heard.TV, t.heard(2, 20));
    }
}
