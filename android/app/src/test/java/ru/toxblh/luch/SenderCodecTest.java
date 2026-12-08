// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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

    private static java.util.List<String> plans(java.util.List<Sender.Plan> l) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Sender.Plan p : l) out.add(p.toString());
        return out;
    }

    @Test
    public void aRefusedEncoderFallsBackToPlainerThenSmallerThenAnotherCodec() {
        // The S20 FE's HEVC encoder refused 864x1920 with the low-latency keys: the plain format, a smaller one, H.264.
        java.util.List<String> l = plans(Sender.ladder("video/hevc", Arrays.asList("video/hevc", "video/avc"), 864, 1920));
        assertEquals(Arrays.asList(
                "video/hevc 864x1920", "video/hevc 864x1920 without the colour keys",
                "video/hevc 864x1920 without the optional keys",
                "video/hevc 576x1280 without the optional keys",
                "video/avc 864x1920", "video/avc 864x1920 without the colour keys",
                "video/avc 864x1920 without the optional keys",
                "video/avc 576x1280 without the optional keys", "video/avc 576x1280 in software"), l);
    }

    @Test
    public void softwareH264OnlyAfterEveryHardwareWayFailed() {
        // A phone whose hardware encoders all refuse still shows its screen: Android's own H.264 encoder, last.
        java.util.List<String> l = plans(Sender.ladder("video/hevc", Arrays.asList("video/hevc", "video/avc"), 864, 1920));
        assertEquals("video/avc 576x1280 in software", l.get(l.size() - 1));
        for (int i = 0; i < l.size() - 1; i++) assertFalse(l.get(i), l.get(i).endsWith("in software"));
    }

    @Test
    public void aSmallScreenIsNotMadeSmallerAndARotationKeepsItsCodec() {
        assertEquals(Arrays.asList("video/avc 1280x720", "video/avc 1280x720 without the colour keys",
                        "video/avc 1280x720 without the optional keys",
                        "video/avc 1280x720 in software"),
                plans(Sender.ladder("video/avc", java.util.Collections.singletonList("video/avc"), 1280, 720)));
    }

    @Test
    public void theFallbackCodecsAreThoseBothEndsHave() throws Exception {
        assertEquals(Arrays.asList("video/hevc", "video/avc"),
                Sender.usable(welcome(null, "video/avc", "video/hevc", "video/av01"), NO_AV1));
        // an older receiver without the list takes H.264
        assertEquals(java.util.Collections.singletonList("video/avc"), Sender.usable(new JSONObject(), ALL));
    }

    @Test
    public void shrinkKeepsTheProportionsInSixteens() {
        assertEquals("[576, 1280]", Arrays.toString(Sender.shrink(864, 1920, 1280)));
        assertEquals("[1280, 576]", Arrays.toString(Sender.shrink(1920, 864, 1280)));
        assertEquals("[1280, 720]", Arrays.toString(Sender.shrink(1280, 720, 1280)));
    }

    @Test
    public void theColourIsItsOwnStepSoARefusalKeepsTheLowLatencyKeys() {
        java.util.List<Sender.Plan> l = Sender.ladder("video/hevc", java.util.Collections.singletonList("video/hevc"),
                1920, 1080);
        assertTrue(l.get(0).extras && l.get(0).color);
        assertTrue(l.get(1).extras && !l.get(1).color);
        assertTrue(!l.get(2).extras && !l.get(2).color);
        for (Sender.Plan p : l) assertTrue(p.toString(), !p.color || p.extras);
    }
}
