// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.media.AudioManager;
import android.media.session.PlaybackState;

import org.json.JSONObject;
import org.junit.Test;

/** The phone's media notification for a show on a TV (CastNow): what it says, what its buttons and volume send. */
public class CastNowTest {
    private static final String ON = "Showing on “Living room TV”";

    @Test
    public void aVideo() throws Exception {
        ShowNow n = CastNow.show(SharePlan.Kind.MEDIA, 0, 1, "playing", false, 30, 600, 1, "Holiday.mp4", "", ON);
        assertEquals("Holiday.mp4", n.title);
        assertEquals(ON, n.subtitle);
        assertEquals(PlaybackState.STATE_PLAYING, n.state);
        assertEquals(30_000, n.posMs);
        assertEquals(600_000, n.durMs);
        assertTrue(n.takes(ShowNow.Cmd.SEEK));
        assertFalse(n.takes(ShowNow.Cmd.NEXT));   // a file from the phone has no episodes
        JSONObject seek = n.message(ShowNow.Cmd.SEEK, 90_000);
        assertEquals("media_cmd", seek.getString("t"));
        assertEquals("seek", seek.getString("do"));
        assertEquals(90.0, seek.getDouble("pos"), 0);
        assertEquals("pause", n.message(ShowNow.Cmd.PAUSE, 0).getString("do"));
        assertEquals("stop", n.message(ShowNow.Cmd.STOP, 0).getString("t"));
        // the phone's pause shows before the TV answers
        assertEquals(PlaybackState.STATE_PAUSED,
                CastNow.show(SharePlan.Kind.MEDIA, 0, 1, "playing", true, 30, 600, 1, "x", "", ON).state);
        assertEquals(PlaybackState.STATE_PLAYING,
                CastNow.show(SharePlan.Kind.MEDIA, 0, 1, "paused", false, 30, 600, 1, "x", "", ON).state);
        // nothing heard yet: loading, no seek bar
        ShowNow early = CastNow.show(SharePlan.Kind.MEDIA, 0, 1, "", false, 0, 0, 1, "x", "", ON);
        assertEquals(PlaybackState.STATE_BUFFERING, early.state);
        assertFalse(early.takes(ShowNow.Cmd.SEEK));
    }

    @Test
    public void photosAndPages() throws Exception {
        ShowNow p = CastNow.show(SharePlan.Kind.PHOTOS, 1, 5, "", false, 0, 0, 1, "IMG_2.jpg", "Photo 2 of 5", ON);
        assertEquals("IMG_2.jpg", p.title);
        assertEquals("Photo 2 of 5 · " + ON, p.subtitle);
        assertEquals(2, p.message(ShowNow.Cmd.NEXT, 0).getInt("index"));
        assertEquals(0, p.message(ShowNow.Cmd.PREV, 0).getInt("index"));
        assertFalse(p.takes(ShowNow.Cmd.PAUSE));
        ShowNow one = CastNow.show(SharePlan.Kind.PHOTOS, 0, 1, "", false, 0, 0, 1, "IMG_1.jpg", "Photo 1 of 1", ON);
        assertEquals("IMG_1.jpg", one.title);
        assertFalse(one.takes(ShowNow.Cmd.NEXT));
        assertFalse(one.takes(ShowNow.Cmd.PREV));
        ShowNow doc = CastNow.show(SharePlan.Kind.DOC, 0, 0, "", false, 0, 0, 1, "Slides.pdf", "Page 1", ON);
        assertTrue(doc.takes(ShowNow.Cmd.NEXT));   // not counted yet
        assertEquals(1, doc.message(ShowNow.Cmd.NEXT, 0).getInt("page"));
        assertFalse(CastNow.show(SharePlan.Kind.DOC, 2, 3, "", false, 0, 0, 1, "S.pdf", "Page 3 of 3", ON)
                .takes(ShowNow.Cmd.NEXT));
    }

    @Test
    public void volumeKeysAreTheTvsVolume() throws Exception {
        assertEquals(40, CastNow.volumeTo(40).getInt("level"));
        assertEquals(100, CastNow.volumeTo(140).getInt("level"));
        assertEquals("volume", CastNow.volumeTo(0).getString("t"));
        assertEquals(1, CastNow.volumeKey(AudioManager.ADJUST_RAISE, false).getInt("step"));
        assertEquals(-1, CastNow.volumeKey(AudioManager.ADJUST_LOWER, false).getInt("step"));
        assertTrue(CastNow.volumeKey(AudioManager.ADJUST_MUTE, false).getBoolean("muted"));
        assertFalse(CastNow.volumeKey(AudioManager.ADJUST_UNMUTE, true).getBoolean("muted"));
        assertTrue(CastNow.volumeKey(AudioManager.ADJUST_TOGGLE_MUTE, false).getBoolean("muted"));
        assertFalse(CastNow.volumeKey(AudioManager.ADJUST_TOGGLE_MUTE, true).getBoolean("muted"));
        assertNull(CastNow.volumeKey(AudioManager.ADJUST_SAME, false));
    }
}
