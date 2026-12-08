// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The criteria of what this TV plays (PROTOCOL.md 5, hw.play) from faked decoders, and what is learned from drops. */
public class PlayCapsTest {
    static final String AVC = "video/avc", HEVC = "video/hevc", VP9 = "video/x-vnd.on2.vp9", AV1 = "video/av01";

    /** A decoder whose declared limit is a largest frame and a block rate (pixels × fps) at that frame. */
    static final class Fake implements PlayCaps.Decoder {
        final String name, mime;
        final boolean hw;
        final int maxW, maxH, maxFps;
        List<int[]> points;
        final Map<String, Double> measured = new HashMap<>();
        List<String> profiles = Collections.emptyList(), hdr = Collections.emptyList();

        Fake(String name, String mime, boolean hw, int maxW, int maxH, int maxFps) {
            this.name = name;
            this.mime = mime;
            this.hw = hw;
            this.maxW = maxW;
            this.maxH = maxH;
            this.maxFps = maxFps;
        }

        Fake points(int[]... p) {
            points = Arrays.asList(p);
            return this;
        }

        Fake measured(int w, int h, double upper) {
            measured.put(w + "x" + h, upper);
            return this;
        }

        Fake profiles(String... p) {
            profiles = Arrays.asList(p);
            return this;
        }

        Fake hdr(String... h) {
            hdr = Arrays.asList(h);
            return this;
        }

        @Override public String name() { return name; }
        @Override public String mime() { return mime; }
        @Override public boolean hardware() { return hw; }
        @Override public boolean sizeSupported(int w, int h) { return w <= maxW && h <= maxH; }

        @Override
        public Boolean points(int w, int h, int fps) {
            if (points == null) return null;
            for (int[] p : points) {
                if ((long) p[0] * p[1] >= (long) w * h && p[2] >= fps) return true;
            }
            return false;
        }

        @Override public Double measured(int w, int h) { return measured.get(w + "x" + h); }

        @Override
        public boolean declared(int w, int h, int fps) {
            return sizeSupported(w, h) && (long) w * h * fps <= (long) maxW * maxH * maxFps;
        }

        @Override public List<String> profiles() { return profiles; }
        @Override public List<String> hdr() { return hdr; }
    }

    /** SLG-W09 (LUCH-2S): VP9 in hardware to 1080p only, Android's own VP9 decoder no bigger than 2048x2048. */
    static List<PlayCaps.Decoder> slg() {
        List<PlayCaps.Decoder> d = new ArrayList<>();
        d.add(new Fake("OMX.hisi.video.decoder.avc", AVC, true, 3840, 2160, 30).profiles("high"));
        d.add(new Fake("OMX.hisi.video.decoder.hevc", HEVC, true, 3840, 2160, 60).profiles("main", "main10")
                .hdr("hdr10"));
        d.add(new Fake("OMX.hisi.video.decoder.vp9", VP9, true, 1920, 1088, 60).profiles("0"));
        d.add(new Fake("c2.android.vp9.decoder", VP9, false, 2048, 2048, 30).profiles("0", "2"));
        return d;
    }

    private static PlayCaps.Learned none() {
        return new PlayCaps.Learned("fp");
    }

    @Test
    public void vp9In4kIsDeclaredUnplayableOnTheSlgW09() throws Exception {
        PlayCaps c = PlayCaps.of(slg(), none());
        assertEquals(PlayCaps.Level.NO, c.fit(VP9, 3840, 2160, 0).level);
        assertEquals(PlayCaps.Level.HARDWARE, c.fit(VP9, 1920, 1080, 60).level);
        assertEquals("OMX.hisi.video.decoder.vp9", c.fit(VP9, 1920, 1080, 60).decoder);
        assertEquals(PlayCaps.Level.HARDWARE, c.fit(HEVC, 3840, 2160, 60).level);
        assertEquals(PlayCaps.Level.UNKNOWN, c.fit("video/mpeg2", 720, 576, 25).level);

        JSONObject v = c.toJson().getJSONObject("video").getJSONObject(VP9);
        assertEquals("OMX.hisi.video.decoder.vp9", v.getString("decoder"));
        assertTrue(v.getBoolean("hw"));
        assertEquals("1920x1080", v.getString("max"));
        assertEquals(60, v.getInt("max_fps"));
        assertEquals(0, v.getJSONObject("fps").getInt("2160"));
        assertEquals(60, v.getJSONObject("fps").getInt("1080"));
        assertEquals("declared", v.getString("by"));
        JSONObject sw = v.getJSONObject("fallback");
        assertEquals("c2.android.vp9.decoder", sw.getString("decoder"));
        assertFalse(sw.getBoolean("hw"));
        assertEquals("1920x1080", sw.getString("max"));
        assertEquals(1, c.toJson().getInt("v"));
    }

    @Test
    public void tenBitAndHdrComeFromTheProfiles() throws Exception {
        JSONObject video = PlayCaps.of(slg(), none()).toJson().getJSONObject("video");
        assertTrue(video.getJSONObject(HEVC).getBoolean("10bit"));
        assertEquals("hdr10", video.getJSONObject(HEVC).getJSONArray("hdr").getString(0));
        assertFalse(video.getJSONObject(AVC).getBoolean("10bit"));
        assertEquals(0, video.getJSONObject(AVC).getJSONArray("hdr").length());
        assertEquals("high", video.getJSONObject(AVC).getJSONArray("profiles").getString(0));
        // The hardware VP9 decoder has no profile 2; only the software one does: 10-bit VP9 is not the hardware's.
        assertFalse(video.getJSONObject(VP9).getBoolean("10bit"));
    }

    @Test
    public void performancePointsOverrideWhatTheDecoderDeclares() throws Exception {
        List<PlayCaps.Decoder> d = Collections.singletonList(
                new Fake("hw.hevc", HEVC, true, 3840, 2160, 60).points(new int[]{3840, 2160, 30},
                        new int[]{1920, 1080, 120}));
        PlayCaps c = PlayCaps.of(d, none());
        JSONObject v = c.toJson().getJSONObject("video").getJSONObject(HEVC);
        assertEquals(30, v.getJSONObject("fps").getInt("2160"));
        assertEquals(60, v.getJSONObject("fps").getInt("1080"));
        assertEquals("points", v.getString("by"));
        assertEquals(PlayCaps.Level.NO, c.fit(HEVC, 3840, 2160, 60).level);
        assertEquals(PlayCaps.Level.HARDWARE, c.fit(HEVC, 3840, 2160, 24).level);
    }

    @Test
    public void measuredRatesOverrideTheDeclaredOnesWithoutPoints() throws Exception {
        List<PlayCaps.Decoder> d = Collections.singletonList(new Fake("hw.avc", AVC, true, 3840, 2160, 60)
                .measured(1920, 1080, 58).measured(3840, 2160, 20));
        PlayCaps c = PlayCaps.of(d, none());
        JSONObject fps = c.toJson().getJSONObject("video").getJSONObject(AVC).getJSONObject("fps");
        assertEquals(60, fps.getInt("1080"));   // 58 measured is a 60 fps decoder
        assertEquals(0, fps.getInt("2160"));    // 20 measured: not even 24
        assertEquals(60, fps.getInt("1440"));   // not measured: as declared
        assertEquals("2560x1440", c.toJson().getJSONObject("video").getJSONObject(AVC).getString("max"));
        // "by" is where the largest size's rate came from: 1440p was not measured.
        assertEquals("declared", c.toJson().getJSONObject("video").getJSONObject(AVC).getString("by"));
    }

    @Test
    public void softwareIsTheFallbackWhenTheHardwareCannot() {
        List<PlayCaps.Decoder> d = new ArrayList<>();
        d.add(new Fake("hw.av1", AV1, true, 1920, 1080, 60));
        d.add(new Fake("c2.android.av1.decoder", AV1, false, 3840, 2160, 30));
        PlayCaps c = PlayCaps.of(d, none());
        PlayCaps.Fit f = c.fit(AV1, 3840, 2160, 30);
        assertEquals(PlayCaps.Level.SOFTWARE, f.level);
        assertEquals("c2.android.av1.decoder", f.decoder);
        assertEquals(PlayCaps.Level.HARDWARE, c.fit(AV1, 1920, 1080, 30).level);
    }

    @Test
    public void dropsLowerTheCriteriaAndASmoothPlayRaisesThemAgain() throws Exception {
        List<PlayCaps.Decoder> d = Collections.singletonList(new Fake("hw.hevc", HEVC, true, 3840, 2160, 60));
        PlayCaps.Learned l = none();
        assertTrue(l.learn(HEVC, "hw.hevc", 3840, 2160, 60, PlayFacts.Outcome.DROPS));
        PlayCaps c = PlayCaps.of(d, l);
        assertEquals(PlayCaps.Level.LOWERED, c.fit(HEVC, 3840, 2160, 60).level);
        assertEquals(PlayCaps.Level.HARDWARE, c.fit(HEVC, 3840, 2160, 30).level);
        JSONObject v = c.toJson().getJSONObject("video").getJSONObject(HEVC);
        assertEquals(50, v.getJSONObject("fps").getInt("2160"));
        assertEquals(60, v.getJSONObject("lowered").getInt("2160"));   // what was declared there

        // A smooth play smaller than the limit says nothing about it.
        assertFalse(l.learn(HEVC, "hw.hevc", 1920, 1080, 60, PlayFacts.Outcome.SMOOTH));
        assertEquals(PlayCaps.Level.LOWERED, PlayCaps.of(d, l).fit(HEVC, 3840, 2160, 60).level);
        // Kept across starts, for this firmware only.
        PlayCaps.Learned back = PlayCaps.Learned.fromJson(l.toJson().toString(), "fp");
        assertEquals(PlayCaps.Level.LOWERED, PlayCaps.of(d, back).fit(HEVC, 3840, 2160, 60).level);
        PlayCaps.Learned updated = PlayCaps.Learned.fromJson(l.toJson().toString(), "fp-new-firmware");
        assertEquals(PlayCaps.Level.HARDWARE, PlayCaps.of(d, updated).fit(HEVC, 3840, 2160, 60).level);
        // Played smoothly at the limit (a sender that had nothing smaller): the limit goes.
        assertTrue(l.learn(HEVC, "hw.hevc", 3840, 2160, 60, PlayFacts.Outcome.SMOOTH));
        assertEquals(PlayCaps.Level.HARDWARE, PlayCaps.of(d, l).fit(HEVC, 3840, 2160, 60).level);
        assertNull(PlayCaps.of(d, l).toJson().getJSONObject("video").getJSONObject(HEVC).optJSONObject("lowered"));
    }

    @Test
    public void aLoweredHardwareDecoderStillBeatsNothingButLosesToSoftwareThatCan() {
        List<PlayCaps.Decoder> d = new ArrayList<>();
        d.add(new Fake("hw.vp9", VP9, true, 3840, 2160, 60));
        d.add(new Fake("c2.android.vp9.decoder", VP9, false, 3840, 2160, 30));
        PlayCaps.Learned l = none();
        l.learn(VP9, "hw.vp9", 3840, 2160, 30, PlayFacts.Outcome.DROPS);
        PlayCaps c = PlayCaps.of(d, l);
        assertEquals(PlayCaps.Level.SOFTWARE, c.fit(VP9, 3840, 2160, 30).level);
        assertEquals(PlayCaps.Level.LOWERED, c.fit(VP9, 3840, 2160, 60).level);
        assertTrue(PlayCaps.Level.HARDWARE.rank < PlayCaps.Level.SOFTWARE.rank);
        assertTrue(PlayCaps.Level.SOFTWARE.rank < PlayCaps.Level.LOWERED.rank);
    }

    @Test
    public void thePlayerIsGivenTheDecoderTheCriteriaPicked() {
        // The player takes the first decoder that says it can: a lowered hardware one would drop frames again while
        // the criteria counted on the software one. That one goes first; the rest stay behind it, in their order.
        List<PlayCaps.Decoder> d = new ArrayList<>();
        d.add(new Fake("hw.vp9", VP9, true, 3840, 2160, 60));
        d.add(new Fake("c2.android.vp9.decoder", VP9, false, 3840, 2160, 30));
        PlayCaps.Learned l = none();
        l.learn(VP9, "hw.vp9", 3840, 2160, 30, PlayFacts.Outcome.DROPS);
        PlayCaps c = PlayCaps.of(d, l);
        // By index: the same decoder may be listed twice, under another MIME type (Dolby Vision's HEVC, say).
        List<String> system = Arrays.asList("hw.vp9", "c2.android.vp9.decoder", "hw.vp9", "c2.android.vp9.decoder");
        assertEquals(Arrays.asList(1, 0, 2, 3), c.order(VP9, 3840, 2160, 30, system));
        // where the hardware one is not lowered, or the format is beyond both, the system's order stands
        assertEquals(Arrays.asList(0, 1, 2, 3), c.order(VP9, 1920, 1080, 30, system));
        assertEquals(Arrays.asList(0, 1, 2, 3), c.order(VP9, 3840, 2160, 60, system));
        assertEquals(Arrays.asList(0, 1, 2, 3), c.order(VP9, 0, 0, 0, system));
        assertEquals(Arrays.asList(0), c.order("video/unknown", 3840, 2160, 30, Arrays.asList("x")));
    }

    @Test
    public void namesForPeople() {
        assertEquals("VP9 2160p", PlayCaps.describe(VP9, 3840, 2160, 0));
        assertEquals("VP9 2160p", PlayCaps.describe(VP9, 3840, 2160, 30));
        assertEquals("HEVC 2160p60", PlayCaps.describe(HEVC, 3840, 2160, 59.94));
        assertEquals("AV1 1080p", PlayCaps.describe(AV1, 1920, 1080, 24));
        assertEquals("H.264 1080p", PlayCaps.describe(AVC, 1080, 1920, -1));   // portrait: the short side
        assertEquals("VP9", PlayCaps.describe(VP9, 0, 0, 0));
        assertEquals("this TV cannot decode VP9 2160p", PlayCaps.cannotDecodeDetail(VP9, 3840, 2160, -1));
    }

    @Test
    public void aDecoderFailureIsTheTvsLimitOnlyWhenTheFormatWasBeyondIt() {
        // LUCH-2S: the player went past the decoders' capabilities and the init failed: not Luch's fault.
        assertTrue(PlayCaps.cannotDecode("ERROR_CODE_DECODER_INIT_FAILED", false, PlayCaps.Level.NO));
        assertTrue(PlayCaps.cannotDecode("ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES", true, PlayCaps.Level.NO));
        assertTrue(PlayCaps.cannotDecode("ERROR_CODE_DECODING_FORMAT_UNSUPPORTED", false, PlayCaps.Level.UNKNOWN));
        assertTrue(PlayCaps.cannotDecode("ERROR_CODE_DECODER_INIT_FAILED", false, PlayCaps.Level.HARDWARE));
        // A decoder that said it can, and failed: a report.
        assertFalse(PlayCaps.cannotDecode("ERROR_CODE_DECODER_INIT_FAILED", true, PlayCaps.Level.HARDWARE));
        assertFalse(PlayCaps.cannotDecode("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", false, PlayCaps.Level.NO));
    }
}
