// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** hw.play.audio (PROTOCOL.md 5): how each sound format plays, passthrough first, then the system's, then FFmpeg. */
public class PlaySoundTest {
    private static Set<String> set(String... s) {
        return new HashSet<>(Arrays.asList(s));
    }

    @Test
    public void passthroughThenSystemThenOwn() throws Exception {
        JSONObject m = PlaySound.json(set("audio/mp4a-latm", "audio/ac3", "audio/opus", "audio/raw"),
                set("audio/vnd.dts", "audio/ac3", "audio/true-hd"), set("audio/ac3", "audio/eac3"));
        assertEquals("passthrough", m.getJSONObject("audio/ac3").getString("by"));
        assertEquals("passthrough", m.getJSONObject("audio/eac3").getString("by"));
        assertEquals("decoder", m.getJSONObject("audio/mp4a-latm").getString("by"));
        assertEquals("ext", m.getJSONObject("audio/vnd.dts").getString("by"));
        assertEquals("ext", m.getJSONObject("audio/true-hd").getString("by"));
        assertEquals("decoder", m.getJSONObject("audio/raw").getString("by"));
    }

    @Test
    public void fdroidWithoutFfmpegOrHdmiListsNoDts() throws Exception {
        JSONObject m = PlaySound.json(set("audio/mp4a-latm", "audio/opus"), Collections.emptySet(),
                Collections.emptySet());
        assertFalse(m.has("audio/vnd.dts"));
        assertFalse(m.has("audio/true-hd"));
        assertEquals(2, m.length());
    }

    @Test
    public void onlyCastMediaFormats() throws Exception {
        // A session's own PCM (audio/pcm) is no cast media type; nor are vendor types outside audio/.
        JSONObject m = PlaySound.json(set("audio/pcm", "audio/mp4a-latm", "video/avc"), Collections.emptySet(),
                Collections.emptySet());
        assertFalse(m.has("audio/pcm"));
        assertFalse(m.has("video/avc"));
    }

    @Test
    public void ffmpegNamesAreAskedByMedia3Types() {
        // Every type the sender may ask about is one FFmpeg is asked for.
        assertEquals(true, Arrays.asList(PlaySound.TYPES).containsAll(Arrays.asList(
                "audio/ac3", "audio/eac3", "audio/vnd.dts", "audio/vnd.dts.hd", "audio/true-hd", "audio/flac",
                "audio/alac", "audio/mpeg", "audio/mp4a-latm", "audio/opus", "audio/vorbis")));
    }
}
