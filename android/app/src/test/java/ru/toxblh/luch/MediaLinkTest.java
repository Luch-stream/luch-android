// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class MediaLinkTest {
    private static final List<String> AVC_HEVC = Arrays.asList("video/avc", "video/hevc");

    /** A resolver that answers every name with one fixed address. */
    private static MediaLink.Resolver to(String ip) {
        return host -> new InetAddress[]{InetAddress.getByName(ip)};
    }

    private static void refused(String url, String sender, boolean direct, MediaLink.Resolver dns) {
        try {
            MediaLink.check(url, sender, direct, dns);
            fail("should refuse " + url);
        } catch (MediaLink.BadLink expected) {
            // refused
        }
    }

    @Test
    public void senderLinksOnlyToTheSenderOverHttp() throws Exception {
        MediaLink.check("http://192.168.1.20:47810/t/0", "192.168.1.20", false, to("8.8.8.8"));
        refused("http://192.168.1.21:47810/t/0", "192.168.1.20", false, to("8.8.8.8"));
        refused("https://192.168.1.20/t/0", "192.168.1.20", false, to("8.8.8.8"));
        refused("http://example.com/v.mp4", "192.168.1.20", false, to("8.8.8.8"));
    }

    /** An IPv6 sender's links name it in brackets, without a zone (PROTOCOL.md 2); its own zone does not count. */
    @Test
    public void ipv6SenderLinks() throws Exception {
        MediaLink.check("http://[2001:db8::20]:47810/t/0", "2001:db8::20", false, to("8.8.8.8"));
        MediaLink.check("http://[fe80::1c2b:3cff:fe4d:5e6f]:47810/t/0", "fe80::1c2b:3cff:fe4d:5e6f%wlan0", false,
                to("8.8.8.8"));
        refused("http://[2001:db8::21]:47810/t/0", "2001:db8::20", false, to("8.8.8.8"));
        refused("http://[fe80::2]:47810/t/0", "fe80::1%wlan0", false, to("8.8.8.8"));
        // a sender's own address among a name's in a direct link
        MediaLink.check("http://sender.example/v.mp4", "2001:db8::20", true, to("2001:db8:0:0::20"));
    }

    @Test
    public void directLinksMayNotReachIntoTheNetwork() throws Exception {
        MediaLink.check("https://cdn.example.com/v.m3u8", "192.168.1.20", true, to("93.184.216.34"));
        MediaLink.check("http://cdn.example.com/v.mp4", "192.168.1.20", true, to("93.184.216.34"));
        // The sender itself is fine, it may relay.
        MediaLink.check("http://192.168.1.20:8080/v.mp4", "192.168.1.20", true, to("192.168.1.20"));
        refused("http://router.lan/admin", "192.168.1.20", true, to("192.168.1.1"));
        refused("http://127.0.0.1:47800/", "192.168.1.20", true, to("127.0.0.1"));
        refused("http://evil.example/", "192.168.1.20", true, to("10.0.0.5"));
        refused("http://evil.example/", "192.168.1.20", true, to("172.20.0.1"));
        refused("http://evil.example/", "192.168.1.20", true, to("169.254.1.1"));
        refused("http://evil.example/", "192.168.1.20", true, to("100.64.0.1"));
        refused("http://evil.example/", "192.168.1.20", true, to("::1"));
        refused("http://evil.example/", "192.168.1.20", true, to("fd00::1"));
        refused("file:///sdcard/x.mp4", "192.168.1.20", true, to("93.184.216.34"));
        refused("rtsp://cam.example/", "192.168.1.20", true, to("93.184.216.34"));
        refused("http://nowhere.invalid/", "192.168.1.20", true, host -> {
            throw new UnknownHostException(host);
        });
    }

    @Test
    public void cgnatBoundaries() throws Exception {
        assertTrue(MediaLink.local(InetAddress.getByName("100.127.255.255")));
        assertFalse(MediaLink.local(InetAddress.getByName("100.128.0.1")));
        assertFalse(MediaLink.local(InetAddress.getByName("100.63.255.255")));
    }

    private static JSONObject src(String url, String mime, int w, int h, String codec) throws Exception {
        JSONObject o = new JSONObject().put("url", url).put("mime", mime);
        if (w > 0) o.put("w", w).put("h", h);
        if (codec != null) o.put("codec", codec);
        return o;
    }

    @Test
    public void picksTheBiggestThatFitsTheScreen() throws Exception {
        JSONArray s = new JSONArray()
                .put(src("8k", "video/mp4", 7680, 4320, "hevc"))
                .put(src("4k", "video/mp4", 3840, 2160, "hevc"))
                .put(src("1080", "video/mp4", 1920, 1080, "avc1.640028"));
        assertEquals("4k", MediaLink.pick(s, AVC_HEVC, 3840, 2160).optString("url"));
        assertEquals("1080", MediaLink.pick(s, AVC_HEVC, 1920, 1080).optString("url"));
        assertEquals("8k", MediaLink.pick(s, AVC_HEVC, 7680, 4320).optString("url"));
    }

    @Test
    public void dolbyVisionByTheCriteria() throws Exception {
        // The criteria (hw.play) list no Dolby Vision; a TV with its decoder plays every profile, one without plays a
        // profile with a base layer as that layer (HEVC here, by HEVC's own criteria), and the rest is beyond it.
        PlayCaps noDv = PlayCaps.of(PlayCapsTest.slg(), new PlayCaps.Learned("fp"));
        PlayCaps dv = PlayCaps.of(PlayCapsTest.slg(), new PlayCaps.Learned("fp"), true);
        JSONArray p8 = new JSONArray().put(src("p8", "video/mp4", 3840, 2160, "dvh1.08.04"));
        assertEquals("p8", MediaLink.choices(p8, noDv, 3840, 2160).get(0).optString("url"));
        assertEquals("p8", MediaLink.choices(p8, dv, 3840, 2160).get(0).optString("url"));
        JSONArray p5 = new JSONArray().put(src("p5", "video/mp4", 3840, 2160, "dvhe.05.06"));
        assertTrue(MediaLink.choices(p5, noDv, 3840, 2160).isEmpty());
        assertEquals("video/dolby-vision", MediaLink.refusal(p5, noDv, 3840, 2160).getString("codec"));
        assertEquals("p5", MediaLink.choices(p5, dv, 3840, 2160).get(0).optString("url"));
        // Profile 10's base layer is AV1, which this TV does not decode.
        JSONArray p10 = new JSONArray().put(src("p10", "video/mp4", 1920, 1080, "dav1.10.06"));
        assertTrue(MediaLink.choices(p10, noDv, 3840, 2160).isEmpty());
        // A base layer beyond its decoder is beyond it: AVC stops at 30 fps at 2160p here.
        JSONArray p9 = new JSONArray().put(new JSONObject(src("p9", "video/mp4", 3840, 2160, "dva1.09.04").toString())
                .put("fps", 60));
        assertTrue(MediaLink.choices(p9, noDv, 3840, 2160).isEmpty());
    }

    @Test
    public void dolbyVisionPlaysOnItsDecoderOrItsBaseLayer() throws Exception {
        List<String> withDv = Arrays.asList("video/avc", "video/hevc", "video/dolby-vision");
        // A TV with a Dolby Vision decoder takes every profile (the Horizon 20 Pro played dvh1.08.04 as Dolby Vision).
        assertTrue(MediaLink.decodes("dvh1.08.04", withDv));
        assertTrue(MediaLink.decodes("dvhe.05.06", withDv));
        assertTrue(MediaLink.decodes("video/dolby-vision", withDv));
        // Without one: a profile with a base layer of its own plays that (8 HDR10/HLG/SDR on HEVC, 9 on AVC, 10 on AV1).
        assertTrue(MediaLink.decodes("dvh1.08.04", AVC_HEVC));
        assertTrue(MediaLink.decodes("dvhe.08.09", AVC_HEVC));
        assertTrue("profile 4 as media3 1.8 plays it: HEVC", MediaLink.decodes("dvhe.04.06", AVC_HEVC));
        assertTrue(MediaLink.decodes("dva1.09.04", AVC_HEVC));
        assertTrue(MediaLink.decodes("dav1.10.06", Arrays.asList("video/av01")));
        assertFalse(MediaLink.decodes("dav1.10.06", AVC_HEVC));
        // Profile 5 (IPTPQc2) and 7 (an enhancement layer) are Dolby Vision only.
        assertFalse(MediaLink.decodes("dvhe.05.06", AVC_HEVC));
        assertFalse(MediaLink.decodes("dvhe.07.06", AVC_HEVC));
        assertFalse(MediaLink.decodes("dvh1", AVC_HEVC));
        JSONArray s = new JSONArray().put(src("dv", "video/mp4", 1920, 1080, "dvh1.08.04"));
        assertEquals("dv", MediaLink.pick(s, withDv, 3840, 2160).optString("url"));
        assertEquals("dv", MediaLink.pick(s, AVC_HEVC, 3840, 2160).optString("url"));
    }

    @Test
    public void skipsCodecsAndTypesItCannotPlay() throws Exception {
        JSONArray s = new JSONArray()
                .put(src("av1", "video/mp4", 3840, 2160, "av01.0.12M.10"))
                .put(src("flv", "video/x-flv", 3840, 2160, null))
                .put(src("vp9", "video/webm", 2560, 1440, "vp9"))
                .put(src("avc", "video/mp4", 1920, 1080, "avc"));
        assertEquals("avc", MediaLink.pick(s, AVC_HEVC, 3840, 2160).optString("url"));
        List<String> withVp9 = Arrays.asList("video/avc", "video/x-vnd.on2.vp9");
        assertEquals("vp9", MediaLink.pick(s, withVp9, 3840, 2160).optString("url"));
        assertNull(MediaLink.pick(new JSONArray().put(src("f", "video/x-flv", 0, 0, null)), AVC_HEVC, 3840, 2160));
        // DASH plays since the player is Media3.
        assertEquals("d", MediaLink.pick(new JSONArray().put(src("d", "application/dash+xml", 0, 0, null)), AVC_HEVC, 3840, 2160).optString("url"));
    }

    @Test
    public void portraitFitsByItsLongSide() throws Exception {
        JSONArray s = new JSONArray()
                .put(src("tall4k", "video/mp4", 2160, 3840, "hevc"))
                .put(src("tall", "video/mp4", 1080, 1920, "hevc"));
        assertEquals("tall4k", MediaLink.pick(s, AVC_HEVC, 3840, 2160).optString("url"));
        assertEquals("tall", MediaLink.pick(s, AVC_HEVC, 1920, 1080).optString("url"));
    }

    @Test
    public void aPlaylistOrAnUnknownSizeIsTaken() throws Exception {
        JSONArray s = new JSONArray().put(src("hls", "application/vnd.apple.mpegurl", 0, 0, null));
        assertEquals("hls", MediaLink.pick(s, AVC_HEVC, 3840, 2160).optString("url"));
        JSONArray bare = new JSONArray().put(new JSONObject().put("url", "x"));
        assertEquals("x", MediaLink.pick(bare, AVC_HEVC, 1920, 1080).optString("url"));
        assertTrue(MediaLink.playable("video/mp4; codecs=\"avc1\""));
        assertTrue(MediaLink.playable("application/dash+xml"));
        assertFalse(MediaLink.playable("application/pdf"));
    }

    @Test
    public void qualitiesAreTheFittingOnesBiggestFirstOnePerSize() throws Exception {
        JSONArray s = new JSONArray()
                .put(src("360", "video/mp4", 640, 360, "avc"))
                .put(src("4k", "video/mp4", 3840, 2160, "hevc"))
                .put(src("1080", "video/mp4", 1920, 1080, "avc"))
                .put(src("1080b", "video/mp4", 1920, 1080, "avc"))
                .put(src("av1", "video/mp4", 1280, 720, "av01.0.08M.08"));
        List<JSONObject> q = MediaLink.choices(s, AVC_HEVC, 1920, 1080);
        assertEquals(2, q.size());
        assertEquals("1080", q.get(0).optString("url"));
        assertEquals("360", q.get(1).optString("url"));
        assertEquals("the pick is the first", "1080", MediaLink.pick(s, AVC_HEVC, 1920, 1080).optString("url"));
    }

    @Test
    public void qualityLabels() throws Exception {
        assertEquals("720p", MediaLink.qualityLabel(src("x", "video/mp4", 1280, 720, null)));
        assertEquals("1080p", MediaLink.qualityLabel(src("x", "video/mp4", 1080, 1920, null)));
        assertEquals("HD", MediaLink.qualityLabel(src("x", "video/mp4", 1280, 720, null).put("label", "HD")));
        assertEquals("Auto", MediaLink.qualityLabel(src("x", "application/vnd.apple.mpegurl", 0, 0, null)));
    }

    @Test
    public void onlyAllowedHeadersGoAlong() throws Exception {
        Map<String, String> h = MediaLink.headers(new JSONObject()
                .put("referer", "https://site.example/")
                .put("Cookie", "a=1")
                .put("Host", "other.example")
                .put("X-Forwarded-For", "1.2.3.4")
                .put("User-Agent", "bad\r\nInjected: 1"));
        assertEquals("https://site.example/", h.get("Referer"));
        assertEquals("a=1", h.get("Cookie"));
        assertEquals(2, h.size());
    }

    @Test
    public void streamsAndSubtitlesAreNamedForThePlayer() {
        assertEquals("application/x-mpegURL", MediaLink.streamMime("application/vnd.apple.mpegurl"));
        assertEquals("application/dash+xml", MediaLink.streamMime("application/dash+xml"));
        assertEquals("application/vnd.ms-sstr+xml", MediaLink.streamMime("application/vnd.ms-sstr+xml"));
        assertNull(MediaLink.streamMime("video/mp4"));
        assertNull(MediaLink.streamMime(""));
        assertEquals("text/vtt", MediaLink.subtitleMime("text/vtt", "http://192.168.1.2:47810/t/en.vtt"));
        assertEquals("application/x-subrip", MediaLink.subtitleMime("", "https://cdn.example/s/ep1.srt?x=1"));
        assertEquals("text/x-ssa", MediaLink.subtitleMime("", "https://cdn.example/s/ep1.ass"));
        // A link that says nothing about itself: the web's own kind.
        assertEquals("text/vtt", MediaLink.subtitleMime(null, "https://cdn.example/s?id=1"));
    }

    @Test
    public void aLiveStreamShowsHowLongItHasPlayedHere() {
        long t = MediaLink.played(0, -1, 1_000, true); // the first count only starts the clock
        assertEquals(0, t);
        t = MediaLink.played(t, 1_000, 8_000, true);
        assertEquals(7_000, t);
        t = MediaLink.played(t, 8_000, 20_000, false); // paused or waiting for data: not counted
        assertEquals(7_000, t);
        assertEquals(9_500, MediaLink.played(t, 20_000, 22_500, true));
    }

    @Test
    public void theCriteriaPickASizeTheDecodersCanPlay() throws Exception {
        // SLG-W09 (LUCH-2S): VP9 in hardware to 1080p, Android's software VP9 to 2048x2048.
        PlayCaps tv = PlayCaps.of(PlayCapsTest.slg(), new PlayCaps.Learned("fp"));
        JSONArray s = new JSONArray()
                .put(src("vp9-4k", "video/webm", 3840, 2160, "vp9"))
                .put(src("vp9-1080", "video/webm", 1920, 1080, "vp09.00.40.08"));
        List<JSONObject> c = MediaLink.choices(s, tv, 3840, 2160);
        assertEquals(1, c.size());
        assertEquals("vp9-1080", c.get(0).optString("url"));
        assertNull(MediaLink.refusal(s, tv, 3840, 2160));

        JSONArray only4k = new JSONArray().put(src("vp9-4k", "video/webm", 3840, 2160, "vp9"));
        assertTrue(MediaLink.choices(only4k, tv, 3840, 2160).isEmpty());
        JSONObject why = MediaLink.refusal(only4k, tv, 3840, 2160);
        assertEquals("this TV cannot decode VP9 2160p", why.getString("detail"));
        assertEquals("video/x-vnd.on2.vp9", why.getString("codec"));
        assertEquals(3840, why.getInt("w"));
        assertEquals(2160, why.getInt("h"));

        // A source that says neither codec nor size is the player's to find out.
        JSONArray bare = new JSONArray().put(new JSONObject().put("url", "x").put("mime", "video/webm"));
        assertEquals("x", MediaLink.choices(bare, tv, 3840, 2160).get(0).optString("url"));
        // The source's own rate counts: VP9 1080p at 120 is beyond the hardware's 60.
        JSONArray fast = new JSONArray().put(src("vp9-120", "video/webm", 1920, 1080, "vp9").put("fps", 120));
        assertTrue(MediaLink.choices(fast, tv, 3840, 2160).isEmpty());
    }

    @Test
    public void aSizeThatDroppedFramesHereComesAfterOnesThatDoNot() throws Exception {
        List<PlayCaps.Decoder> d = java.util.Collections.singletonList(
                new PlayCapsTest.Fake("hw.hevc", "video/hevc", true, 3840, 2160, 60));
        PlayCaps.Learned l = new PlayCaps.Learned("fp");
        l.learn("video/hevc", "hw.hevc", 3840, 2160, 30, PlayFacts.Outcome.DROPS);
        PlayCaps tv = PlayCaps.of(d, l);
        JSONArray s = new JSONArray()
                .put(src("4k", "video/mp4", 3840, 2160, "hevc"))
                .put(src("1080", "video/mp4", 1920, 1080, "hevc"));
        List<JSONObject> c = MediaLink.choices(s, tv, 3840, 2160);
        assertEquals("1080", c.get(0).optString("url"));
        assertEquals("4k", c.get(1).optString("url"));   // still in the quality menu
    }
}
