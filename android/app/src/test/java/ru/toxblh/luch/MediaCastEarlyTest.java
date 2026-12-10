// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

/**
 * A media_cmd that comes before the player is up waits for it, and keeps who sent it (PROTOCOL.md 4o): the cast's
 * own sender's says "sender", another paired device's "receiver", so the media_state after it says the same.
 */
public class MediaCastEarlyTest {
    @Test
    public void earlyCommandsKeepWhoSentThem() throws Exception {
        MediaCast m = new MediaCast(null, "192.168.1.20", new JSONObject().put("title", "Big Buck Bunny"),
                "http://192.168.1.20:8080/v.mp4");
        m.give(new JSONObject().put("t", "media_cmd").put("do", "pause"), "sender");
        m.give(new JSONObject().put("t", "media_cmd").put("do", "skip").put("by", 10), "receiver");
        m.give(new JSONObject().put("t", "media_cmd").put("do", "play"), "sender");

        List<MediaCast.Early> early = m.attach(null);
        assertEquals(3, early.size());
        assertEquals("pause", early.get(0).cmd.getString("do"));
        assertEquals("sender", early.get(0).by);
        assertEquals("skip", early.get(1).cmd.getString("do"));
        assertEquals("receiver", early.get(1).by);
        assertEquals("sender", early.get(2).by);
        // Taken once: a second player finds none waiting.
        assertEquals(0, m.attach(null).size());
    }
}
