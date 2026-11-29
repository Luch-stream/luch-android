// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Which codec the phone sends in: what both ends have in hardware, the receiver's measured best first. */
public class SenderCodecTest {
    private static final Set<String> ALL = new HashSet<>(Arrays.asList("video/av01", "video/hevc", "video/avc"));
    private static final Set<String> NO_AV1 = new HashSet<>(Arrays.asList("video/hevc", "video/avc"));

    private static JSONObject welcome(String prefer, String... decoders) throws Exception {
        JSONObject w = new JSONObject().put("decoders", new JSONArray(Arrays.asList(decoders)));
        if (prefer != null) w.put("bench", new JSONObject().put("prefer", prefer));
        return w;
    }

    @Test
    public void av1WhenBothEndsHaveIt() throws Exception {
        assertEquals("video/av01", Sender.chooseCodec(welcome(null, "video/avc", "video/hevc", "video/av01"), "auto", ALL));
        assertEquals("video/av01", Sender.chooseCodec(welcome("video/av01", "video/avc", "video/hevc", "video/av01"), "auto", ALL));
    }

    @Test
    public void notWithoutAHardwareEncoderOrDecoder() throws Exception {
        assertEquals("video/hevc", Sender.chooseCodec(welcome("video/av01", "video/avc", "video/hevc", "video/av01"), "auto", NO_AV1));
        assertEquals("video/hevc", Sender.chooseCodec(welcome(null, "video/avc", "video/hevc"), "auto", ALL));
        assertEquals("video/hevc", Sender.chooseCodec(welcome(null, "video/avc", "video/hevc"), "av1", ALL));
    }

    @Test
    public void theReceiversMeasuredBestComesFirst() throws Exception {
        // an AV1 decoder measured slower than HEVC by more than the tie: the bench says HEVC
        assertEquals("video/hevc", Sender.chooseCodec(welcome("video/hevc", "video/avc", "video/hevc", "video/av01"), "auto", ALL));
        assertEquals("video/avc", Sender.chooseCodec(welcome("video/avc", "video/avc", "video/hevc", "video/av01"), "auto", ALL));
        // VP9 is not sent: the next best that is
        assertEquals("video/av01", Sender.chooseCodec(welcome("video/x-vnd.on2.vp9", "video/avc", "video/av01", "video/x-vnd.on2.vp9"), "auto", ALL));
    }

    @Test
    public void aChoiceOfThePersonWinsWhenBothEndsHaveIt() throws Exception {
        JSONObject w = welcome("video/hevc", "video/avc", "video/hevc", "video/av01");
        assertEquals("video/av01", Sender.chooseCodec(w, "av1", ALL));
        assertEquals("video/avc", Sender.chooseCodec(w, "avc", ALL));
    }

    @Test
    public void anOlderReceiverWithoutTheListTakesH264() throws Exception {
        assertEquals("video/avc", Sender.chooseCodec(new JSONObject(), "auto", ALL));
        assertEquals("video/avc", Sender.chooseCodec(new JSONObject(), "hevc", ALL));
    }
}
