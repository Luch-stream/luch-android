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
    public void aLaterStartIsTheFirstStartsShapeAndValidates() throws Exception {
        // The first start and every later one (a new size, a step down the ladder) are Sender.mirrorStart: a later
        // one in another codec says the picture's colour as the first does, and both validate.
        JSONObject welcome = new JSONObject().put("t", "welcome");
        for (Sender.Plan p : new Sender.Plan[]{new Sender.Plan("video/hevc", 1920, 1080, true, true, false),
                new Sender.Plan("video/avc", 1280, 720, false, false, true)}) {
            JSONObject start = Sender.mirrorStart(p, welcome);
            assertEquals(java.util.Collections.emptyList(), ProtocolSchema.errors("start", start.toString()));
            JSONObject video = start.getJSONObject("video");
            assertEquals(p.mime, video.getString("codec"));
            assertEquals(p.w, video.getInt("width"));
            assertEquals(p.h, video.getInt("height"));
            assertEquals(Sender.color(welcome, p.mime).toString(), video.getJSONObject("color").toString());
        }
    }

    @Test
    public void framesKeepGoingForwardAcrossAnEncoderGivingWay() {
        // The same codec and size go on with the next encoder and no new start: its timestamps come from the same
        // screen clock, and a first one no later than the last sent still goes out after it.
        assertEquals(2_000_000L, Sender.laterPts(1_000_000L, 2_000_000L));
        assertEquals(1_000_001L, Sender.laterPts(1_000_000L, 1_000_000L));
        assertEquals(1_000_001L, Sender.laterPts(1_000_000L, 400_000L));
        assertEquals(0L, Sender.laterPts(-1, 0));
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
