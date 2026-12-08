// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Collections;

/**
 * The cannot_decode refusal as the receiver sends it (PROTOCOL.md 4b) validates against protocol/schema/error.json:
 * the error ControlServer builds, and the format media_state carries, which is the same object.
 */
public class CannotDecodeSchemaTest {
    private static JSONObject src(int w, int h, double fps) throws Exception {
        JSONObject s = new JSONObject().put("url", "https://example.com/v.webm").put("mime", "video/webm")
                .put("codec", "vp9");
        if (w > 0) s.put("w", w);
        if (h > 0) s.put("h", h);
        if (fps > 0) s.put("fps", fps);
        return s;
    }

    private static void valid(JSONObject error) throws Exception {
        assertEquals(error.toString(), Collections.emptyList(), ProtocolSchema.errors("error", error.toString()));
    }

    @Test
    public void theRefusalControlServerSendsValidates() throws Exception {
        PlayCaps caps = PlayCaps.of(PlayCapsTest.slg(), new PlayCaps.Learned("fp"));
        JSONArray all = new JSONArray().put(src(3840, 2160, 30));
        JSONObject why = MediaLink.refusal(all, caps, 3840, 2160);
        JSONObject err = ControlServer.mediaFailed(new MediaCast.NoSource(why));
        assertEquals("cannot_decode", err.getString("why"));
        assertFalse("the detail is the error's, not the format's", err.getJSONObject("format").has("detail"));
        valid(err);
        valid(ControlServer.mediaFailed(new MediaCast.NoSource(null)));
    }

    @Test
    public void aSourceWithAWidthAloneIsRefusedWithoutASize() throws Exception {
        // AV1, which this TV has no decoder for, said with a width alone: refused, and the format has no h of 0.
        PlayCaps caps = PlayCaps.of(PlayCapsTest.slg(), new PlayCaps.Learned("fp"));
        JSONObject s = new JSONObject().put("url", "https://example.com/v.mp4").put("mime", "video/mp4")
                .put("codec", "av01.0.08M.08").put("w", 3840);
        JSONObject why = MediaLink.refusal(new JSONArray().put(s), caps, 3840, 2160);
        JSONObject err = ControlServer.mediaFailed(new MediaCast.NoSource(why));
        assertEquals("video/av01", err.getJSONObject("format").getString("codec"));
        assertFalse(err.getJSONObject("format").has("w"));
        assertFalse(err.getJSONObject("format").has("h"));
        valid(err);
    }

    @Test
    public void aSizeHalfKnownIsLeftOut() throws Exception {
        // A source with a width alone, or a player's format with no height (Format.NO_VALUE): no h of 0.
        JSONObject f = MediaLink.format("video/x-vnd.on2.vp9", 3840, 0, 0);
        assertFalse(f.has("w"));
        assertFalse(f.has("h"));
        assertFalse(f.has("fps"));
        f = MediaLink.format("video/x-vnd.on2.vp9", 3840, -1, -1f);
        assertFalse(f.has("w"));
        valid(new JSONObject().put("t", "error").put("code", "media_failed").put("why", "cannot_decode")
                .put("format", f));
        // the format media_state carries (MediaActivity), whole
        valid(new JSONObject().put("t", "error").put("code", "media_failed").put("why", "cannot_decode")
                .put("format", MediaLink.format("video/hevc", 7680, 4320, 59.94)));
    }
}
