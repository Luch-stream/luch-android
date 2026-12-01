// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** When a mirroring session counts its sender as gone: the picture and the sender's own control connection both silent. */
public class SenderGoneTest {
    private static final long SILENT = MirrorSession.SILENCE_MS + 1;

    /** A control connection last heard at {@code at}. */
    private static MirrorSession.Control heardAt(long at) {
        return new MirrorSession.Control() {
            @Override
            public void send(JSONObject msg) {
            }

            @Override
            public long heardAt() {
                return at;
            }
        };
    }

    @Test
    public void aStillScreenWithItsSenderTalkingGoesOn() {
        long now = 100_000;
        assertFalse(MirrorSession.senderGone(now, now - SILENT, heardAt(now - 1_000)));
    }

    @Test
    public void pictureAndControlBothSilentIsGone() {
        long now = 100_000;
        assertTrue(MirrorSession.senderGone(now, now - SILENT, heardAt(now - SILENT)));
    }

    @Test
    public void pictureComingIsNeverGone() {
        long now = 100_000;
        assertFalse(MirrorSession.senderGone(now, now - 1_000, heardAt(now - SILENT)));
    }

    /** Two senders: one talking on its connection does not keep the other's silent session alive. */
    @Test
    public void anotherSendersTalkDoesNotKeepThisSessionAlive() {
        long now = 100_000;
        MirrorSession.Control talking = heardAt(now - 500);
        MirrorSession.Control dead = heardAt(now - SILENT);
        assertTrue(MirrorSession.senderGone(now, now - SILENT, dead));
        assertFalse(MirrorSession.senderGone(now, now - SILENT, talking));
    }

    @Test
    public void aConnectionThatNeverSaysWhenItWasHeardCountsAsSilent() {
        MirrorSession.Control plain = msg -> {
        };
        long now = 100_000;
        assertTrue(MirrorSession.senderGone(now, now - SILENT, plain));
    }
}
