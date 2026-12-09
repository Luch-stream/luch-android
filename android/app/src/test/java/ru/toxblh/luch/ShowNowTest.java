// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.media.session.PlaybackState;

import org.json.JSONObject;
import org.junit.Test;

/** The TV's shows as the system's media controls see them, and what their commands become (ShowNow). */
public class ShowNowTest {
    private static JSONObject j(String s) {
        try {
            return new JSONObject(s);
        } catch (org.json.JSONException e) {
            throw new AssertionError(e);
        }
    }

    private static void sameJson(String want, JSONObject got) {
        JSONObject w = j(want);
        assertTrue("got " + got, got != null && got.length() == w.length());
        for (java.util.Iterator<String> k = w.keys(); k.hasNext(); ) {
            String key = k.next();
            Object a = w.opt(key), b = got.opt(key);
            boolean same = a instanceof Number && b instanceof Number
                    ? ((Number) a).doubleValue() == ((Number) b).doubleValue() : a.equals(b);
            assertTrue(want + " got " + got, same);
        }
    }

    @Test
    public void mediaPlayingTakesPlaySeekAndStop() {
        ShowNow n = ShowNow.media(j("{\"t\":\"media_state\",\"state\":\"playing\",\"pos\":12.5,\"dur\":3600,"
                + "\"rate\":1.5,\"live\":false}"), "Big Buck Bunny", null, "http://192.168.1.2/p.jpg");
        assertEquals(ShowNow.Kind.MEDIA, n.kind);
        assertEquals("Big Buck Bunny", n.title);
        assertEquals("", n.subtitle);
        assertEquals("http://192.168.1.2/p.jpg", n.art);
        assertEquals(PlaybackState.STATE_PLAYING, n.state);
        assertEquals(12_500, n.posMs);
        assertEquals(3_600_000, n.durMs);
        assertEquals(1.5f, n.speed, 0);
        for (ShowNow.Cmd c : new ShowNow.Cmd[] {ShowNow.Cmd.PLAY, ShowNow.Cmd.PAUSE, ShowNow.Cmd.TOGGLE,
                ShowNow.Cmd.SEEK, ShowNow.Cmd.FORWARD, ShowNow.Cmd.BACK, ShowNow.Cmd.STOP}) {
            assertTrue(c.name(), n.takes(c));
        }
        assertFalse(n.takes(ShowNow.Cmd.NEXT));
        assertFalse(n.takes(ShowNow.Cmd.PREV));
        sameJson("{\"t\":\"media_cmd\",\"do\":\"pause\"}", n.message(ShowNow.Cmd.PAUSE, 0));
        sameJson("{\"t\":\"media_cmd\",\"do\":\"play\"}", n.message(ShowNow.Cmd.PLAY, 0));
        sameJson("{\"t\":\"media_cmd\",\"do\":\"toggle\"}", n.message(ShowNow.Cmd.TOGGLE, 0));
        // Assistant's "rewind 30 seconds" is a seek to the position less 30 s
        sameJson("{\"t\":\"media_cmd\",\"do\":\"seek\",\"pos\":42.5}", n.message(ShowNow.Cmd.SEEK, 42_500));
        sameJson("{\"t\":\"media_cmd\",\"do\":\"seek\",\"pos\":0}", n.message(ShowNow.Cmd.SEEK, -5000));
        sameJson("{\"t\":\"media_cmd\",\"do\":\"skip\",\"by\":10}", n.message(ShowNow.Cmd.FORWARD, 0));
        sameJson("{\"t\":\"media_cmd\",\"do\":\"skip\",\"by\":-10}", n.message(ShowNow.Cmd.BACK, 0));
        sameJson("{\"t\":\"stop\"}", n.message(ShowNow.Cmd.STOP, 0));
        assertNull(n.message(ShowNow.Cmd.NEXT, 0));
    }

    @Test
    public void mediaStates() {
        assertEquals(PlaybackState.STATE_PAUSED, ShowNow.media(j("{\"state\":\"paused\",\"dur\":10}"), "", null, null).state);
        assertEquals(0f, ShowNow.media(j("{\"state\":\"paused\",\"dur\":10,\"rate\":2}"), "", null, null).speed, 0);
        assertEquals(PlaybackState.STATE_BUFFERING, ShowNow.media(j("{\"state\":\"loading\"}"), "", null, null).state);
        assertEquals(PlaybackState.STATE_BUFFERING, ShowNow.media(null, "", null, null).state);
        assertEquals(PlaybackState.STATE_STOPPED, ShowNow.media(j("{\"state\":\"ended\"}"), "", null, null).state);
        ShowNow error = ShowNow.media(j("{\"state\":\"error\"}"), "", null, null);
        assertEquals(PlaybackState.STATE_ERROR, error.state);
        assertFalse(error.takes(ShowNow.Cmd.PLAY));
        assertTrue(error.takes(ShowNow.Cmd.STOP));
    }

    @Test
    public void liveStreamHasNoSeekBar() {
        ShowNow n = ShowNow.media(j("{\"state\":\"playing\",\"pos\":100,\"dur\":null,\"live\":true}"), "News", null, null);
        assertEquals(-1, n.durMs);
        assertFalse(n.takes(ShowNow.Cmd.SEEK));
        assertFalse(n.takes(ShowNow.Cmd.FORWARD));
        assertTrue(n.takes(ShowNow.Cmd.PAUSE));
        assertNull(n.message(ShowNow.Cmd.SEEK, 5000));
    }

    @Test
    public void episodesAreNextAndPrevious() {
        EpisodeNav nav = EpisodeNav.parse(j("{\"show\":\"Show\",\"season\":1,\"episode\":5,\"title\":\"Five\","
                + "\"next\":{\"season\":1,\"episode\":6}}"));
        ShowNow n = ShowNow.media(j("{\"state\":\"playing\",\"pos\":1,\"dur\":1500}"), "Show 1x5", nav, null);
        assertTrue(n.takes(ShowNow.Cmd.NEXT));
        assertFalse(n.takes(ShowNow.Cmd.PREV));
        assertEquals("Show 1x5", n.title);
        assertEquals("Show · S1 E5 · Five", n.subtitle);
        sameJson("{\"t\":\"media_go\",\"to\":\"next\"}", n.message(ShowNow.Cmd.NEXT, 0));
        assertNull(n.message(ShowNow.Cmd.PREV, 0));
        EpisodeNav both = EpisodeNav.parse(j("{\"prev\":{\"episode\":4},\"next\":{\"episode\":6}}"));
        sameJson("{\"t\":\"media_go\",\"to\":\"prev\"}",
                ShowNow.media(j("{\"state\":\"paused\"}"), "x", both, null).message(ShowNow.Cmd.PREV, 0));
        // no title from the sender: the episode's line is the title
        ShowNow untitled = ShowNow.media(j("{\"state\":\"playing\"}"), "", nav, null);
        assertEquals("Show · S1 E5 · Five", untitled.title);
        assertEquals("", untitled.subtitle);
    }

    @Test
    public void photosTurnOneEitherWay() {
        ShowNow first = ShowNow.photo(0, 3, "IMG_1.jpg", "Photo 1 of 3");
        assertEquals("IMG_1.jpg", first.title);
        assertEquals("Photo 1 of 3", first.subtitle);
        assertEquals(PlaybackState.STATE_PLAYING, first.state);
        assertEquals(0f, first.speed, 0);
        assertFalse(first.takes(ShowNow.Cmd.PREV));
        assertFalse(first.takes(ShowNow.Cmd.PAUSE));
        assertFalse(first.takes(ShowNow.Cmd.SEEK));
        sameJson("{\"t\":\"photo_index\",\"index\":1}", first.message(ShowNow.Cmd.NEXT, 0));
        assertNull(first.message(ShowNow.Cmd.PAUSE, 0));
        ShowNow last = ShowNow.photo(2, 3, "", "Photo 3 of 3");
        assertEquals("Photo 3 of 3", last.title);
        assertEquals("", last.subtitle);
        assertFalse(last.takes(ShowNow.Cmd.NEXT));
        sameJson("{\"t\":\"photo_index\",\"index\":1}", last.message(ShowNow.Cmd.PREV, 0));
        sameJson("{\"t\":\"stop\"}", last.message(ShowNow.Cmd.STOP, 0));
    }

    @Test
    public void pagesTurnBeforeTheyAreCounted() {
        ShowNow loading = ShowNow.doc(0, -1, "Slides.pdf", "Page 1");
        assertTrue(loading.takes(ShowNow.Cmd.NEXT));
        sameJson("{\"t\":\"doc_page\",\"page\":1}", loading.message(ShowNow.Cmd.NEXT, 0));
        ShowNow mid = ShowNow.doc(4, 10, "Slides.pdf", "Page 5 of 10");
        sameJson("{\"t\":\"doc_page\",\"page\":3}", mid.message(ShowNow.Cmd.PREV, 0));
        assertFalse(ShowNow.doc(9, 10, "", "Page 10 of 10").takes(ShowNow.Cmd.NEXT));
    }

    @Test
    public void mirrorAndSoundGoToTheSendersPlayer() {
        ShowNow quiet = ShowNow.remote(false, null, "Linux Laptop");
        assertEquals(ShowNow.Kind.MIRROR, quiet.kind);
        assertEquals("Linux Laptop", quiet.title);
        assertEquals(PlaybackState.STATE_PLAYING, quiet.state);
        // a sender that says nothing gets play/pause, next and previous (as NowPlayingActivity's keys), no seek bar
        assertTrue(quiet.takes(ShowNow.Cmd.PAUSE));
        assertTrue(quiet.takes(ShowNow.Cmd.NEXT));
        assertFalse(quiet.takes(ShowNow.Cmd.SEEK));
        assertFalse(quiet.takes(ShowNow.Cmd.FORWARD));
        sameJson("{\"t\":\"media_key\",\"key\":\"pause\"}", quiet.message(ShowNow.Cmd.PAUSE, 0));
        sameJson("{\"t\":\"media_key\",\"key\":\"play\"}", quiet.message(ShowNow.Cmd.PLAY, 0));
        sameJson("{\"t\":\"media_key\",\"key\":\"play_pause\"}", quiet.message(ShowNow.Cmd.TOGGLE, 0));
        sameJson("{\"t\":\"media_key\",\"key\":\"next\"}", quiet.message(ShowNow.Cmd.NEXT, 0));
        sameJson("{\"t\":\"media_key\",\"key\":\"previous\"}", quiet.message(ShowNow.Cmd.PREV, 0));
        // stop is the sender's player's, as the remote's stop key there: Back ends the mirror
        sameJson("{\"t\":\"media_key\",\"key\":\"stop\"}", quiet.message(ShowNow.Cmd.STOP, 0));
        assertNull(quiet.message(ShowNow.Cmd.SEEK, 1000));

        ShowNow song = ShowNow.remote(true, j("{\"t\":\"now_playing\",\"title\":\"Song\",\"artist\":\"Band\","
                + "\"album\":\"LP\",\"app\":\"Spotify\",\"art\":\"http://192.168.1.2/a.jpg\",\"state\":\"paused\","
                + "\"pos\":12,\"dur\":215,\"can\":[\"play_pause\",\"seek\"]}"), "Sound from the computer");
        assertEquals(ShowNow.Kind.SOUND, song.kind);
        assertEquals("Song", song.title);
        assertEquals("Band · LP", song.subtitle);
        assertEquals("http://192.168.1.2/a.jpg", song.art);
        assertEquals(PlaybackState.STATE_PAUSED, song.state);
        assertEquals(12_000, song.posMs);
        assertEquals(215_000, song.durMs);
        assertEquals(0f, song.speed, 0);
        assertFalse(song.takes(ShowNow.Cmd.NEXT));
        sameJson("{\"t\":\"media_key\",\"key\":\"seek_forward\"}", song.message(ShowNow.Cmd.FORWARD, 0));
        sameJson("{\"t\":\"media_key\",\"key\":\"seek_back\"}", song.message(ShowNow.Cmd.BACK, 0));

        ShowNow appOnly = ShowNow.remote(true, j("{\"app\":\"Spotify\",\"state\":\"playing\",\"pos\":1,\"dur\":10,"
                + "\"can\":[]}"), "Sound from the computer");
        assertEquals("Sound from the computer", appOnly.title);
        assertEquals("Spotify", appOnly.subtitle);
        assertEquals(1f, appOnly.speed, 0);
        assertFalse(appOnly.takes(ShowNow.Cmd.PAUSE));
        assertTrue(appOnly.takes(ShowNow.Cmd.STOP));
    }

    @Test
    public void sameSaysWhenNothingChanged() {
        ShowNow a = ShowNow.photo(1, 3, "a", "Photo 2 of 3");
        assertTrue(a.same(ShowNow.photo(1, 3, "a", "Photo 2 of 3")));
        assertFalse(a.same(ShowNow.photo(2, 3, "a", "Photo 3 of 3")));
        assertFalse(a.same(null));
    }
}
