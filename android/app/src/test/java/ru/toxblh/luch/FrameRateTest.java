// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * A mirror's frame rate (PROTOCOL.md 5, "Frame rate"): luch-parity's spec/fps.json (copied into resources/parity/),
 * the same answers as luch-proto's rate::pick_fps; the receiver's fastest mode; the phone's plans carrying the rate.
 */
public class FrameRateTest {
    private static String resource(String name) throws Exception {
        try (InputStream in = FrameRateTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static JSONObject welcome(JSONObject c) throws Exception {
        JSONObject hw = new JSONObject();
        if (!c.isNull("display")) hw.put("display", c.getJSONObject("display"));
        if (!c.isNull("video")) hw.put("video", new JSONObject().put("video/hevc", c.getJSONObject("video")));
        return new JSONObject().put("t", "welcome").put("v", 1).put("id", "x").put("name", "TV").put("hw", hw);
    }

    @Test
    public void everyParityRow() throws Exception {
        JSONArray cases = new JSONObject(resource("/parity/fps.json")).getJSONArray("cases");
        assertTrue(cases.length() >= 20);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            JSONObject s = c.getJSONObject("sender");
            String[] size = c.getString("size").split("x");
            int got = FrameRate.pick(welcome(c), "video/hevc", Integer.parseInt(size[0]), Integer.parseInt(size[1]),
                    s.isNull("screen_hz") ? 0 : s.getInt("screen_hz"), s.getInt("encoder_max"),
                    s.isNull("chosen") ? 0 : s.getInt("chosen"));
            assertEquals(c.getString("id"), c.getInt("want"), got);
        }
    }

    @Test
    public void ratesOfModes() {
        assertEquals(60, FrameRate.hzOf("1920x1080@60"));
        assertEquals(60, FrameRate.hzOf("1920x1080@59.94"));
        assertEquals(144, FrameRate.hzOf("2560x1440@143.98"));
        assertEquals(0, FrameRate.hzOf("1920x1080"));
        assertEquals(0, FrameRate.hzOf("1920x1080@fast"));
        assertEquals(0, FrameRate.hzOf(null));
    }

    @Test
    public void theBitRateGrowsByTheSquareRootAbove60() {
        assertEquals(12_000_000, FrameRate.bitRateAt(12_000_000, 30));
        assertEquals(12_000_000, FrameRate.bitRateAt(12_000_000, 60));
        assertEquals(16_970_563, FrameRate.bitRateAt(12_000_000, 120));
        assertEquals(24_000_000, FrameRate.bitRateAt(12_000_000, 240));
    }

    /** The receiver switches to the panel's fastest mode of its own size, never to a faster one of another size. */
    @Test
    public void theFastestModeOfThePanelsSize() {
        int[][] modes = {{1, 3840, 2160, 60}, {2, 1920, 1080, 120}, {3, 3840, 2160, 120}, {4, 3840, 2160, 50}};
        assertEquals(3, FrameRate.fastestMode(modes, 3840, 2160));
        assertEquals(2, FrameRate.fastestMode(modes, 1920, 1080));
        assertEquals(-1, FrameRate.fastestMode(modes, 1280, 720));
        assertEquals(-1, FrameRate.fastestMode(new int[0][], 1920, 1080));
    }

    /**
     * Every plan of the ladder gets its own rate: the software rung at 60, a 120 Hz tablet's picture at 120, and the
     * encoder held to it only when the phone's screen draws faster.
     */
    @Test
    public void plansCarryTheirRate() throws Exception {
        JSONObject tablet = new JSONObject().put("hw", new JSONObject()
                .put("display", new JSONObject().put("current", "2560x1600@120").put("refresh", 120))
                .put("video", new JSONObject().put("video/hevc", new JSONObject().put("1080p120", true))
                        .put("video/avc", new JSONObject().put("1080p120", true))));
        List<Sender.Plan> plans = Sender.rated(
                Sender.ladder("video/hevc", Arrays.asList("video/hevc", "video/avc"), 1920, 1080), tablet, 120, 0,
                p -> p.software ? 60 : 240);
        for (Sender.Plan p : plans) {
            assertEquals(p.toString(), p.software ? 60 : 120, p.fps);
            assertEquals(p.toString(), p.software ? 60 : 0, p.cap);
        }
        // A 60 Hz TV from a 120 Hz phone: 60, and the encoder given no more.
        JSONObject tv = new JSONObject().put("hw", new JSONObject()
                .put("display", new JSONObject().put("current", "1920x1080@60").put("refresh", 60)));
        for (Sender.Plan p : Sender.rated(Sender.ladder("video/hevc", Arrays.asList("video/hevc"), 1920, 1080), tv,
                120, 0, p -> 240)) {
            assertEquals(60, p.fps);
            assertEquals(60, p.cap);
        }
        // The person's 30, and an older receiver that says nothing: 60.
        assertEquals(30, Sender.rated(Sender.ladder("video/hevc", Arrays.asList("video/hevc"), 1920, 1080), tablet,
                120, 30, p -> 240).get(0).fps);
        assertEquals(60, Sender.rated(Sender.ladder("video/hevc", Arrays.asList("video/hevc"), 1920, 1080),
                new JSONObject(), 120, 0, p -> 240).get(0).fps);
    }

    /** The start says the plan's rate. */
    @Test
    public void theStartSaysTheRate() throws Exception {
        Sender.Plan p = new Sender.Plan("video/hevc", 1920, 1080, true);
        p.fps = 120;
        assertEquals(120, Sender.mirrorStart(p, new JSONObject()).getJSONObject("video").getInt("fps"));
        assertEquals(60, Sender.mirrorStart(new Sender.Plan("video/hevc", 1920, 1080, true), new JSONObject())
                .getJSONObject("video").getInt("fps"));
    }
}
