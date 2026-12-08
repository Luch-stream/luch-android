// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

/** The wire of CASTV2 and the messages, as luchd's castv2 tests have them. */
public class CastV2Test {
    /** A length past the message, or past an int, is a broken message (IOException), never a crash of the app. */
    @Test
    public void hostileLengthsAreRefused() {
        byte[][] bad = {
                {0x12, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x0f, 'a'},          // 2^32-1
                {0x12, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x08, 'a'},          // 2^31
                {0x12, 0x05, 'a'},                                                                 // past the end
        };
        for (byte[] b : bad) {
            try {
                CastV2.Message.decode(b);
                throw new AssertionError("taken: " + java.util.Arrays.toString(b));
            } catch (java.io.IOException expected) {
                // refused
            }
        }
    }

    @Test
    public void aMessageIsTheProtobufLuchdWrites() throws Exception {
        CastV2.Message m = new CastV2.Message("sender-luch", "receiver-0", CastV2.NS_CONNECTION, "{\"type\":\"CONNECT\"}");
        byte[] b = m.encode();
        // version 0, source, destination, namespace, payload type 0, the payload
        assertEquals(0x08, b[0]);
        assertEquals(0x00, b[1]);
        assertEquals(0x12, b[2]);
        assertEquals("sender-luch".length(), b[3]);
        CastV2.Message back = CastV2.Message.decode(b);
        assertEquals("sender-luch", back.source);
        assertEquals("receiver-0", back.destination);
        assertEquals(CastV2.NS_CONNECTION, back.namespace);
        assertEquals("CONNECT", back.body().getString("type"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CastV2.write(out, m);
        byte[] frame = out.toByteArray();
        assertEquals(b.length, ((frame[0] & 0xFF) << 24) | ((frame[1] & 0xFF) << 16) | ((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF));
        assertEquals("CONNECT", CastV2.read(new ByteArrayInputStream(frame)).body().getString("type"));
    }

    @Test
    public void aLoadSaysWhatItIs() throws Exception {
        JSONObject v = CastV2.load(new OtherLink.Item("http://192.168.1.10:1/a/0/Holiday.mp4", "video/mp4", "Holiday", false, true), "s-1");
        assertEquals("LOAD", v.getString("type"));
        assertEquals("s-1", v.getString("sessionId"));
        assertEquals(false, v.getBoolean("autoplay"));
        JSONObject media = v.getJSONObject("media");
        assertEquals("BUFFERED", media.getString("streamType"));
        assertEquals(0, media.getJSONObject("metadata").getInt("metadataType"));
        JSONObject photo = CastV2.load(new OtherLink.Item("http://x/p.jpg", "", "p", true, false), "s-1").getJSONObject("media");
        assertEquals("image/jpeg", photo.getString("contentType"));
        assertEquals("NONE", photo.getString("streamType"));
        assertEquals(4, photo.getJSONObject("metadata").getInt("metadataType"));
    }

    @Test
    public void theVolumeOfAStatusIsLuchs() throws Exception {
        JSONObject v = CastV2.volume(new JSONObject("{\"volume\":{\"level\":0.355,\"muted\":true}}"));
        assertEquals(35.5, v.getDouble("level"), 1e-9);
        assertTrue(v.getBoolean("muted"));
        assertEquals(null, CastV2.volume(new JSONObject("{}")));
    }
}
