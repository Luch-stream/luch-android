// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

public class MediaTracksTest {
    private static final String STATE = "{\"t\":\"media_state\",\"state\":\"playing\",\"pos\":1,\"dur\":60,\"rate\":1,"
            + "\"w\":3840,\"h\":2160,"
            + "\"tracks\":{\"audio\":[{\"id\":\"a0\",\"lang\":\"en\",\"label\":\"\"},{\"id\":\"a1\",\"lang\":\"ru\",\"label\":\"Commentary\"}],"
            + "\"sub\":[{\"id\":\"s1\",\"lang\":\"en\",\"label\":\"English\"}]},"
            + "\"sel\":{\"audio\":\"a1\",\"sub\":null}}";

    @Test
    public void readsTheTracksTheChoiceAndTheSize() throws Exception {
        MediaTracks t = MediaTracks.of(new JSONObject(STATE), MediaTracks.NONE);
        assertEquals(2, t.audio.size());
        assertEquals(1, t.subs.size());
        assertEquals("a1", t.audioId);
        assertNull("subtitles off", t.subId);
        assertEquals(3840, t.w);
        assertEquals(2160, t.h);
        assertEquals(1, MediaTracks.indexOf(t.audio, "a1"));
        assertEquals(-1, MediaTracks.indexOf(t.subs, null));
        assertEquals("Commentary", t.audio.get(1).name(1));
        assertEquals("#3", new MediaTracks.Track("x", "und", "").name(2));
    }

    @Test
    public void aStateWithoutTracksKeepsTheOnesKnown() throws Exception {
        MediaTracks t = MediaTracks.of(new JSONObject(STATE), MediaTracks.NONE);
        MediaTracks later = MediaTracks.of(new JSONObject("{\"t\":\"media_state\",\"state\":\"playing\",\"pos\":6}"), t);
        assertEquals(2, later.audio.size());
        assertEquals("a1", later.audioId);
        assertEquals(3840, later.w);
    }

    @Test
    public void speeds() {
        assertEquals(2, MediaTracks.rateIndex(1.0));
        assertEquals(4, MediaTracks.rateIndex(1.4));
        assertEquals("1×", MediaTracks.rateLabel(1));
        assertEquals("1.5×", MediaTracks.rateLabel(1.5));
        assertEquals("0.75×", MediaTracks.rateLabel(0.75));
    }
}
