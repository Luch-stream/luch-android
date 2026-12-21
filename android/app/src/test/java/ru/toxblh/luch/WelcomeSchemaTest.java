// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

/**
 * What this receiver sends is what protocol/schema says: the welcome as {@link Welcome} and {@link Caps} build it,
 * for a 4K TV, a phone and an Android 5 box, and the display message. The validator is also seen to agree with the
 * schema's own examples (protocol/check.py runs the same files in CI).
 */
public class WelcomeSchemaTest {
    private static void valid(String message, JSONObject m) throws Exception {
        assertEquals(m.toString(2), Collections.emptyList(), ProtocolSchema.errors(message, m.toString()));
    }

    /** A welcome of a device with these screen, decoders and Android version, the rest as ControlServer fills it. */
    private static Welcome device(int sdk, String type, JSONObject display, JSONObject volume, JSONObject bench)
            throws Exception {
        Welcome w = new Welcome();
        w.secure = true;
        w.tlsPort = 47802;
        w.id = "0b6f1c2a-5d1e-4c33-9a57-1f2e3d4c5b6a";
        w.name = "Living room TV";
        w.model = "Google TV Streamer";
        w.decoders = Arrays.asList("video/avc", "video/hevc", "video/av01");
        w.max = "4096x2304";
        w.modes = new JSONArray().put("mirror").put("photo").put("media").put("audio").put("doc").put("ink")
                .put("latency").put(LogShare.MODE).put(BleWake.MODE).put(Direct.MODE);
        w.apps = new JSONArray().put("youtube");
        w.mediaTypes = Arrays.asList(MediaLink.TYPES);
        w.imageTypes = ImageTypes.of(true, sdk >= 31);
        w.sleep = sdk >= 28 ? "on" : "no";
        w.volume = volume;
        w.sdk = sdk;
        w.limits = Caps.limits(sdk, 18816);
        w.sync = SyncSession.capabilities();
        JSONObject video = new JSONObject()
                .put("video/avc", Caps.decoder("c2.mtk.avc.decoder", 4096, 2304, true, true, true, true, false, false, true))
                .put("video/hevc", Caps.decoder("c2.mtk.hevc.decoder", 4096, 2304, true, false, true, true, false, true,
                        sdk >= 30));
        w.hw = new JSONObject()
                .put("video", video)
                .put("audio", Caps.soundFormats(new TreeSet<>(Arrays.asList("audio/opus", "audio/ac3",
                        "audio/mp4a-latm")), false))
                .put("audio_red", true)
                // hw.play as PlayCaps writes it, for a TV whose VP9 stops at 1080p with a software fallback
                .put("play", PlayCaps.of(PlayCapsTest.slg(), new PlayCaps.Learned("fp")).toJson())
                .put("display", display)
                .put("device", DeviceState.snapshot(null));
        w.input = new JSONArray().put("keyboard").put("mouse").put("gamepad");
        w.touchPoints = "tv".equals(type) ? 0 : 10;
        w.bench = bench;
        return w;
    }

    private static JSONObject bench() throws Exception {
        return new JSONObject()
                .put("video/avc", new JSONObject().put("ms", 6.1).put("p95", 7.4).put("frames", 115)
                        .put("decoder", "c2.mtk.avc.decoder"))
                .put("video/hevc", new JSONObject().put("error", "decoded 3 of 120").put("decoder", "c2.x.hevc"))
                .put("prefer", "video/avc").put("res", "1920x1080").put("key", "34/TP1A/0.6.2");
    }

    @Test
    public void aTvDrawingAt1080pOnA4kPanel() throws Exception {
        JSONObject display = Caps.display(Arrays.asList("3840x2160@60", "1920x1080@60"), "1920x1080@60",
                Caps.output(3840, 2160, 60f, 1920, 1080), 0, 2f, 60, "tv", new int[]{1, 2, 3, 4}, true);
        JSONObject volume = new JSONObject().put("level", 40).put("muted", false);
        JSONObject w = device(34, "tv", display, volume, bench()).json();
        valid("welcome", w);
        // hw.display.output (Android 6+): the panel's mode, which senders aim at (PROTOCOL.md 5).
        assertEquals("3840x2160@60", w.getJSONObject("hw").getJSONObject("display").getString("output"));
        assertEquals(new JSONArray().put("dolby_vision").put("hdr10").put("hlg").put("hdr10plus").toString(),
                display.getJSONArray("hdr").toString());
    }

    @Test
    public void aPhoneOnItsSideWithAnHdrTypeNotNamedYet() throws Exception {
        JSONObject display = Caps.display(Arrays.asList("1344x2992@120", "1344x2992@60"), "2404x1080@120",
                Caps.output(1344, 2992, 120f, 2404, 1080), 90, 2.4375f, 120, "phone", new int[]{2, 3, 4, 5}, false);
        JSONObject w = device(36, "phone", display, null, null).json();
        valid("welcome", w);
        // No bench yet: left out, not null (PROTOCOL.md 5).
        assertFalse(w.has("bench"));
    }

    /** A TV where apps may not set the volume: the welcome leaves volume out (PROTOCOL.md 4e), never null. */
    @Test
    public void aVolumeAppsMayNotSetIsLeftOut() throws Exception {
        JSONObject display = Caps.display(Collections.singletonList("1920x1080@60"), "1920x1080@60",
                "1920x1080@60", 0, 2f, 60, "tv", new int[0], false);
        JSONObject w = device(30, "tv", display, null, bench()).json();
        valid("welcome", w);
        assertFalse(w.has("volume"));
    }

    @Test
    public void anAndroid5BoxWithoutModesOrHdrInfo() throws Exception {
        JSONObject display = Caps.display(Collections.singletonList("1920x1080@60"), "1920x1080@60", null, 0, 1.5f,
                60, "tv", new int[0], null);
        JSONObject w = device(21, "tv", display, null, null).json();
        valid("welcome", w);
        assertTrue(w.getJSONObject("limits").getJSONArray("limits").toString().contains("audio_lag"));
        assertFalse(display.has("output"));
        assertFalse(display.has("game_mode"));
    }

    @Test
    public void theDisplayMessage() throws Exception {
        // As MirrorActivity sends it: a phone upright (Android 6+, with output), and an Android 5 box (no mode, none).
        valid("display", Caps.stands(new JSONObject().put("t", "display"), 1080, 2404, 120f, 0, 1344, 2992, 120f));
        valid("display", Caps.stands(new JSONObject().put("t", "display"), 1920, 1080, 60f, 0, 0, 0, 0f));
        assertFalse(Caps.stands(new JSONObject().put("t", "display"), 1920, 1080, 60f, 0, 0, 0, 0f).has("output"));
        // A welcome or display message whose output is not WxH@Hz is refused.
        assertFalse(ProtocolSchema.errors("display",
                "{\"t\":\"display\",\"current\":\"1920x1080@60\",\"output\":\"3840x2160\"}").isEmpty());
    }

    /** The validator here and protocol/check.py read the schema the same way: every example in, every wrong one out. */
    @Test
    public void theSenderStats() throws Exception {
        // As the phone's sender sends it once a second: a picture going, a shared app hidden, the screen off.
        valid("sender_stats", Sender.senderStats(4.2, 6.1, 60, 8.4, "c2.qti.avc.encoder", "880x1920", "screen"));
        valid("sender_stats", Sender.senderStats(3, 0, 0, 0, "c2.qti.avc.encoder", "880x1920", "app_hidden"));
        valid("sender_stats", Sender.senderStats(0, 0, 0, 0, "c2.android.avc.encoder", "1920x880", "screen_off"));
    }

    @Test
    public void theSchemasOwnExamples() throws Exception {
        int seen = 0;
        for (String message : new String[]{"welcome", "hello", "display", "start", "error", "sender_stats"}) {
            for (File f : list(new File(ProtocolSchema.DIR, "examples/" + message))) {
                assertEquals(f.getPath(), Collections.emptyList(), ProtocolSchema.errors(message, text(f)));
                seen++;
            }
            for (String kind : new String[]{"invalid", "legacy"}) {
                for (File f : list(new File(ProtocolSchema.DIR, kind + "/" + message))) {
                    assertFalse(f.getPath(), ProtocolSchema.errors(message, text(f)).isEmpty());
                    seen++;
                }
            }
        }
        assertTrue("found the examples at " + ProtocolSchema.DIR, seen > 20);
    }

    private static List<File> list(File dir) {
        File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
        if (files == null) return Collections.emptyList();
        Arrays.sort(files);
        return Arrays.asList(files);
    }

    private static String text(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
