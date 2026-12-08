// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Test;

/** A later start in the same session (PROTOCOL.md 4): the receiver's log says what changed. */
public class StartAgainTest {
    private static JSONObject start(String codec, int w, int h) throws Exception {
        return new JSONObject().put("t", "start").put("mode", "mirror")
                .put("video", new JSONObject().put("codec", codec).put("width", w).put("height", h).put("fps", 60));
    }

    @Test
    public void aLaterStartSaysTheColourAsTheFirstDoes() throws Exception {
        // A step down the ladder to another codec says the picture's colour too, as the first start does.
        Sender.Plan p = new Sender.Plan("video/avc", 1920, 1080, true, true, false);
        JSONObject welcome = new JSONObject().put("t", "welcome");
        JSONObject video = Sender.videoSpec(p, welcome);
        assertEquals("video/avc", video.getString("codec"));
        assertEquals(1920, video.getInt("width"));
        assertEquals(1080, video.getInt("height"));
        assertEquals(Sender.color(welcome, "video/avc").toString(), video.getJSONObject("color").toString());
    }

    @Test
    public void theLogSaysTheOldAndTheNewCodecAndSize() throws Exception {
        assertEquals("start again in this session: video/hevc 1920x1080 -> video/avc 1920x1080; decoder reopened",
                MirrorSession.againLine(start("video/hevc", 1920, 1080), start("video/avc", 1920, 1080)));
        assertEquals("start again in this session: video/avc 1920x864 -> video/avc 864x1920; decoder reopened",
                MirrorSession.againLine(start("video/avc", 1920, 864), start("video/avc", 864, 1920)));
        // Sound only has no picture: said as such.
        assertEquals("start again in this session: no picture -> video/avc 1280x720; decoder reopened",
                MirrorSession.againLine(new JSONObject().put("t", "start").put("mode", "audio"),
                        start("video/avc", 1280, 720)));
    }
}
