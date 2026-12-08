// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The colour of a mirror's picture (PROTOCOL.md 4, start.video.color): the rule every sender follows (the rows of
 * luch-parity's spec/hdr.json) and what the receiver tells its decoder.
 */
public class StreamColorTest {
    private static final JSONObject COLORS = json("{\"sdr\": {\"primaries\": \"bt709\", \"transfer\": \"bt709\", \"matrix\": \"bt709\", \"range\": \"limited\", \"bits\": 8}, \"pq\": {\"primaries\": \"bt2020\", \"transfer\": \"pq\", \"matrix\": \"bt2020nc\", \"range\": \"limited\", \"bits\": 10}, \"hlg\": {\"primaries\": \"bt2020\", \"transfer\": \"hlg\", \"matrix\": \"bt2020nc\", \"range\": \"limited\", \"bits\": 10}}");

    /** id, codec, the sender's HDR transfers, its 10-bit codecs, the welcome, want, tone_map. */
    private static final Object[][] ROWS = {
            {"sdr-screen-hdr-tv", "video/hevc", Arrays.asList(), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\", \"hlg\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", false},
            {"sdr-screen-sdr-tv", "video/hevc", Arrays.asList(), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": []}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", false},
            {"pq-screen-hdr10-tv", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "pq", false},
            {"horizon-20-pro-like", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\", \"hlg\", \"hdr10plus\", \"dolby_vision\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "pq", false},
            {"pq-screen-tv-without-hdr", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": []}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"pq-screen-hlg-only-tv", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hlg\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"pq-and-hlg-screen-hlg-tv", "video/hevc", Arrays.asList("pq", "hlg"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hlg\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "hlg", false},
            {"sender-order-wins-pq", "video/hevc", Arrays.asList("pq", "hlg"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hlg\", \"hdr10\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "pq", false},
            {"sender-order-wins-hlg", "video/hevc", Arrays.asList("hlg", "pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\", \"hlg\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "hlg", false},
            {"hdr10plus-alone-takes-pq", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10plus\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "pq", false},
            {"dolby-vision-alone-no-pq", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"dolby_vision\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"android-number-only", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"5\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"mixed-list-keeps-the-strings", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\", 5]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "pq", false},
            {"old-receiver-true-is-hdr10", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": true}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "pq", false},
            {"old-receiver-false", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": false}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"no-hdr-key", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\"}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"hdr-not-a-list", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": \"hdr10\"}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"decoder-not-10bit", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": false}}}}", "sdr", true},
            {"decoder-says-nothing-of-10bit", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true}}}}", "sdr", true},
            {"decoder-10bit-as-a-string", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": \"true\"}}}}", "sdr", true},
            {"no-decoder-for-the-codec", "video/av01", Arrays.asList("pq"), Arrays.asList("video/hevc", "video/av01"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"avc-stays-sdr", "video/avc", Arrays.asList("pq"), Arrays.asList("video/hevc", "video/avc"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/avc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"encoder-without-10bit", "video/hevc", Arrays.asList("pq"), Arrays.asList(), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"encoder-10bit-other-codec", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/av01"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/hevc\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "sdr", true},
            {"av1-10bit-pq", "video/av01", Arrays.asList("pq"), Arrays.asList("video/av01"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hdr10\"]}, \"video\": {\"video/av01\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "pq", false},
            {"no-hw-at-all", "video/hevc", Arrays.asList("pq"), Arrays.asList("video/hevc"), "{}", "sdr", true},
            {"hlg-via-av1", "video/av01", Arrays.asList("hlg"), Arrays.asList("video/av01"), "{\"hw\": {\"display\": {\"type\": \"tv\", \"current\": \"1920x1080@60\", \"hdr\": [\"hlg\"]}, \"video\": {\"video/av01\": {\"max\": \"4096x2304\", \"1080p60\": true, \"2160p60\": true, \"10bit\": true}}}}", "hlg", false},
    };

    private static JSONObject json(String s) {
        try {
            return new JSONObject(s);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void everyRowOfTheParityTable() throws Exception {
        assertEquals("luch-parity spec/hdr.json has 27 rows", 27, ROWS.length);
        for (Object[] r : ROWS) {
            StreamColor.Choice c = StreamColor.choose(json((String) r[4]), (String) r[1], (List<String>) r[2],
                    (List<String>) r[3]);
            assertEquals(r[0] + ": colour", COLORS.getJSONObject((String) r[5]).toString(),
                    new JSONObject(c.color.json().toString()).toString());
            assertEquals(r[0] + ": tone_map", r[6], c.toneMap);
        }
    }

    @Test
    public void noColourIsTodaysBehaviour() throws Exception {
        assertNull(StreamColor.parse(null));
        assertNull(StreamColor.parse(new JSONObject().put("codec", "video/hevc")));
    }

    @Test
    public void sdrKeys() throws Exception {
        StreamColor c = StreamColor.parse(new JSONObject().put("color", COLORS.getJSONObject("sdr")));
        Map<String, Integer> k = c.formatKeys();
        assertEquals(Integer.valueOf(1), k.get("color-standard"));
        assertEquals(Integer.valueOf(3), k.get("color-transfer"));
        assertEquals(Integer.valueOf(2), k.get("color-range"));
        assertFalse(c.tenBit());
        assertNull(c.hdrStaticInfo());
    }

    @Test
    public void pqAndHlgKeys() throws Exception {
        StreamColor pq = StreamColor.parse(new JSONObject().put("color", COLORS.getJSONObject("pq")));
        assertEquals(Integer.valueOf(6), pq.formatKeys().get("color-standard"));
        assertEquals(Integer.valueOf(6), pq.formatKeys().get("color-transfer"));
        assertEquals(Integer.valueOf(2), pq.formatKeys().get("color-range"));
        assertTrue(pq.tenBit());
        StreamColor hlg = StreamColor.parse(new JSONObject().put("color", COLORS.getJSONObject("hlg")));
        assertEquals(Integer.valueOf(7), hlg.formatKeys().get("color-transfer"));
    }

    @Test
    public void unknownValuesLeaveTheirKeyOut() throws Exception {
        StreamColor c = StreamColor.parse(new JSONObject().put("color", new JSONObject()
                .put("primaries", "p3").put("transfer", "srgb").put("range", "full").put("bits", 8)));
        Map<String, Integer> k = c.formatKeys();
        assertFalse(k.containsKey("color-standard"));
        assertFalse(k.containsKey("color-transfer"));
        assertEquals(Integer.valueOf(1), k.get("color-range"));
    }

    @Test
    public void hdrStaticInfoIsCta861Type1LittleEndian() throws Exception {
        JSONObject meta = new JSONObject().put("max_cll", 1000).put("max_fall", 400).put("mastering", new JSONObject()
                .put("r", new org.json.JSONArray(Arrays.asList(0.708, 0.292)))
                .put("g", new org.json.JSONArray(Arrays.asList(0.170, 0.797)))
                .put("b", new org.json.JSONArray(Arrays.asList(0.131, 0.046)))
                .put("white", new org.json.JSONArray(Arrays.asList(0.3127, 0.3290)))
                .put("max_nits", 1000).put("min_nits", 0.0001));
        JSONObject color = new JSONObject(COLORS.getJSONObject("pq").toString()).put("hdr_meta", meta);
        byte[] got = StreamColor.parse(new JSONObject().put("color", color)).hdrStaticInfo();
        ByteBuffer b = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 0);
        b.putShort((short) 35400).putShort((short) 14600);   // R
        b.putShort((short) 8500).putShort((short) 39850);    // G
        b.putShort((short) 6550).putShort((short) 2300);     // B
        b.putShort((short) 15635).putShort((short) 16450);   // white
        b.putShort((short) 1000).putShort((short) 1);        // max cd/m2, min in 0.0001 cd/m2
        b.putShort((short) 1000).putShort((short) 400);      // MaxCLL, MaxFALL
        assertArrayEquals(b.array(), got);
    }

    @Test
    public void metadataWithoutMasteringStillCarriesLightLevels() throws Exception {
        JSONObject color = new JSONObject(COLORS.getJSONObject("pq").toString())
                .put("hdr_meta", new JSONObject().put("max_cll", 600));
        byte[] got = StreamColor.parse(new JSONObject().put("color", color)).hdrStaticInfo();
        assertEquals(25, got.length);
        ByteBuffer b = ByteBuffer.wrap(got).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(600, b.getShort(21));
        assertEquals(0, b.getShort(23));
    }

    @Test
    public void tenBitDecodersFirstForTenBitPictures() {
        List<String> names = Arrays.asList("a.8bit", "b.10bit", "c.8bit", "d.10bit");
        StreamColor.TenBit tb = name -> name.endsWith(".10bit");
        assertEquals(Arrays.asList("b.10bit", "d.10bit", "a.8bit", "c.8bit"), StreamColor.tenBitFirst(names, tb));
        assertEquals(names, StreamColor.tenBitFirst(names, name -> false));
        assertEquals(Collections.emptyList(), StreamColor.tenBitFirst(Collections.<String>emptyList(), tb));
    }

    @Test
    public void thePhoneSendsSdrEvenToAnHdrTv() throws Exception {
        JSONObject horizon = json((String) ROWS[3][4]);
        assertEquals(COLORS.getJSONObject("sdr").toString(),
                new JSONObject(Sender.color(horizon, "video/hevc").toString()).toString());
    }

    @Test
    public void aDecoderThatRefusesTheColourKeysIsStillTriedWithoutThem() {
        List<LowLatencyDecoder.Attempt> a = LowLatencyDecoder.attempts(3, true);
        assertEquals(5, a.size());
        assertEquals(3, a.get(0).keep);
        assertEquals(true, a.get(0).color);
        assertEquals(0, a.get(3).keep);
        assertEquals(true, a.get(3).color);
        LowLatencyDecoder.Attempt last = a.get(a.size() - 1);
        assertEquals(0, last.keep);
        assertEquals(false, last.color);
    }

    @Test
    public void withoutAColourNoAttemptIsAdded() {
        List<LowLatencyDecoder.Attempt> a = LowLatencyDecoder.attempts(2, false);
        assertEquals(3, a.size());
        for (LowLatencyDecoder.Attempt x : a) assertEquals(false, x.color);
    }
}
