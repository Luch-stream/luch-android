// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

/**
 * The WFD words against luchd's own tests on real sinks' M3 answers (luchd wfd/tests.rs and proto.rs: the same
 * inputs, the same expected M4 strings), and an M4 request's bytes as luchd's proto.rs made them (ts_vectors.txt).
 */
public class WfdProtoTest {
    static final String[][] SAMSUNG = {
            {"wfd_video_formats", "40 00 01 10 000001e3 0f3fffff 00000fff 00 0000 00c8 01 none none"},
            {"wfd_audio_codecs", "LPCM 00000003 00, AAC 00000001 00"},
            {"wfd_content_protection", "HDCP2.1 port=9999"},
            {"wfd_uibc_capability", "input_category_list=GENERIC, HIDC; generic_cap_list=SingleTouch, MultiTouch; "
                    + "hidc_cap_list=Keyboard/USB, Keyboard/BT, MultiTouch/USB;port=none"},
            {"wfd_display_edid", "none"}, {"wfd2_video_formats", "none"}, {"wfd2_audio_codecs", "none"},
            {"microsoft_latency_management_capability", "supported"}};
    static final String SAMSUNG_AGENT = "SVDTZ6_5/SEC-UIBC3";
    static final String[][] LG_C2 = {
            {"wfd_video_formats", "40 00 01 10 000194FF 155575DF 00000555 00 0000 0000 1F none none"},
            {"wfd2_video_formats", "20 01 01 0040 0000000F97FF 0001555575DF 000000000555 00 0000 0000 1F, "
                    + "01 02 0040 0000000F97FF 0001555575DF 000000000555 00 0000 0000 1F, "
                    + "01 20 0040 0000000F97FF 0001555575DF 000000000555 00 0000 0000 1F 00"},
            {"wfd_audio_codecs", "LPCM 00000002 00"}, {"wfd_content_protection", "none"}};
    static final String[][] ROKU = {
            {"wfd_video_formats", "00 00 03 10 0001ffff 1fffffff 00000fff 00 0000 0000 11 none none"},
            {"wfd_audio_codecs", "LPCM 00000003 00, AAC 0000000f 00"}, {"wfd_content_protection", "none"}};
    static final String[][] MICROSOFT = {
            {"wfd_video_formats", "00 00 01 01 00000001 00000000 00000000 00 0000 0000 00 none none"},
            {"wfd_audio_codecs", "LPCM 00000003 00"}, {"microsoft_latency_management_capability", "supported"}};
    static final String[][] XGIMI_MOGO4 = {
            {"wfd_video_formats", "00 00 03 10 000000a1 00000000 00000000 00 0000 0000 00 none none"}};

    static WfdProto.Params params(String[][] caps) {
        WfdProto.Params p = new WfdProto.Params();
        for (String[] c : caps) p.set(c[0], c[1]);
        return p;
    }

    static WfdProto.Ours h264Only() {
        return new WfdProto.Ours(Collections.singletonList(WfdProto.H264), 1920, 1080, 60, false);
    }

    static WfdProto.Choice choose(String[][] caps, WfdProto.Ours ours) {
        WfdProto.Params p = params(caps);
        WfdProto.VideoFormats r1 = p.get("wfd_video_formats") == null ? null : WfdProto.videoFormats(p.get("wfd_video_formats"));
        WfdProto.VideoFormats r2 = p.get("wfd2_video_formats") == null ? null : WfdProto.wfd2VideoFormats(p.get("wfd2_video_formats"));
        return WfdProto.choose(r1, r2, ours);
    }

    @Test
    public void aSamsungGetsFullHdAt60InConstrainedBaseline() {
        WfdProto.Params p = params(SAMSUNG);
        WfdProto.VideoFormats vf = WfdProto.videoFormats(p.get("wfd_video_formats"));
        assertEquals(0x40, vf.nativeMode);
        assertEquals(1, vf.formats.size());
        assertEquals(MpegTs.CBP, vf.formats.get(0).profiles);
        assertEquals(0x10, vf.formats.get(0).level);
        WfdProto.Choice c = choose(SAMSUNG, h264Only());
        assertEquals("1920x1080p60", c.mode.toString());
        assertEquals(MpegTs.CBP, c.profile);
        assertEquals(42, c.level);
        assertFalse(c.r2);
        assertEquals("00 00 01 10 00000100 00000000 00000000 00 0000 0000 00 none none", c.m4());
        assertTrue(WfdProto.playsLpcm(WfdProto.audioCodecs(p.get("wfd_audio_codecs"))));
        assertTrue(WfdProto.hasHdcp(p.get("wfd_content_protection")));
        assertEquals(Arrays.asList("GENERIC", "HIDC"), WfdProto.uibcCategories(p.get("wfd_uibc_capability")));
        assertNull(WfdProto.wfd2VideoFormats("none"));
        WfdProto.Quirks q = WfdProto.quirks(SAMSUNG_AGENT, "[TV] Samsung BU8000", p);
        assertTrue(q.secLowLatency && q.secUnasked && q.secFullView && q.baselineOnly && q.keepalive);
        assertEquals(Arrays.asList("samsung-sec", "samsung-agent", "samsung-cbp", "microsoft-latency"), q.rules);
    }

    @Test
    public void anLgC2Gets1080p60ThroughItsR2Formats() {
        WfdProto.Choice c = choose(LG_C2, h264Only());
        assertEquals("1920x1080p60", c.mode.toString());
        assertEquals(WfdProto.H264, c.codec);
        assertEquals(MpegTs.CHP, c.profile);
        assertEquals(42, c.level);
        assertTrue(c.r2);
        assertEquals("00 01 02 0010 000000000100 000000000000 000000000000 00 0000 0000 00 00", c.m4());
        String[][] r1Only = {LG_C2[0], LG_C2[2], LG_C2[3]};
        c = choose(r1Only, h264Only());
        assertEquals("1366x768p60", c.mode.toString());
        assertEquals(WfdProto.VESA, c.mode.table);
        assertEquals(MpegTs.CBP, c.profile);
        assertEquals("00 00 01 10 00000000 00002000 00000000 00 0000 0000 00 none none", c.m4());
        WfdProto.Ours big = new WfdProto.Ours(Arrays.asList(WfdProto.H264, WfdProto.H265), 3840, 2160, 60, false);
        assertEquals("1920x1080p60", choose(LG_C2, big).mode.toString());
        // the phone's own choice: Constrained Baseline everywhere
        assertEquals(MpegTs.CBP, choose(LG_C2, h264Only().baselineOnly(true)).profile);
    }

    @Test
    public void aRokuNamingTwoProfilesInOneTupleGetsBaseline() {
        WfdProto.Choice c = choose(ROKU, h264Only());
        assertEquals("1920x1080p60", c.mode.toString());
        assertEquals(MpegTs.CBP, c.profile);
        assertEquals(42, c.level);
        WfdProto.Ours small = new WfdProto.Ours(Collections.singletonList(WfdProto.H264), 1280, 720, 60, false);
        assertEquals("1280x720p60", choose(ROKU, small).mode.toString());
    }

    @Test
    public void microsoftsExampleGetsTheOneModeItHasAndLowLatency() {
        WfdProto.Choice c = choose(MICROSOFT, h264Only());
        assertEquals("640x480p60", c.mode.toString());
        assertEquals(31, c.level);
        assertEquals("00 00 01 01 00000001 00000000 00000000 00 0000 0000 00 none none", c.m4());
        WfdProto.Quirks q = WfdProto.quirks("", "", params(MICROSOFT));
        assertTrue(q.msLowLatency && q.keepalive);
        assertEquals(Collections.singletonList("microsoft-latency"), q.rules);
        assertFalse(WfdProto.quirks("", "Microsoft Wireless Display Adapter", new WfdProto.Params()).keepalive);
    }

    @Test
    public void aSinkWithOnly480pAt60GetsIts1080p30() {
        WfdProto.Choice c = choose(XGIMI_MOGO4, h264Only());
        assertEquals("1920x1080p30", c.mode.toString());
        assertEquals(MpegTs.CBP, c.profile);
        assertEquals(40, c.level);
        assertEquals("00 00 01 04 00000080 00000000 00000000 00 0000 0000 00 none none", c.m4());
        WfdProto.Ours small = new WfdProto.Ours(Collections.singletonList(WfdProto.H264), 1280, 720, 60, false);
        assertEquals("1280x720p30", choose(XGIMI_MOGO4, small).mode.toString());
    }

    private static String mode(long cea) {
        String f = String.format("00 00 01 10 %08x 00000000 00000000 00 0000 0000 00 none none", cea);
        return choose(new String[][] {{"wfd_video_formats", f}}, h264Only()).mode.toString();
    }

    @Test
    public void sixtyFramesWinFrom720pUpAndALowerRateOnlyBelowIt() {
        assertEquals("1280x720p60", mode(1 | 1 << 6 | 1 << 7));
        assertEquals("1920x1080p60", mode(0x1ff));
        assertEquals("1280x720p50", mode(1 | 1 << 11));
        assertEquals("1920x1080p50", mode(1 | 1 << 7 | 1 << 13));
        assertEquals("640x480p60", mode(1 | 1 << 12 | 1 << 16));
        assertEquals("640x480p60", mode(1 | 1 << 9));
    }

    @Test
    public void a4kSinkWithH265InR2Gets4k60InH265OnlyWhenWeEncodeIt() {
        String[][] caps = {{"wfd2_video_formats", "00 02 01 0010 000000200100 000000000000 000000000000 00 0000 0000 00, "
                + "01 01 0010 000000000100 000000000000 000000000000 00 0000 0000 00 00"}};
        WfdProto.Ours big = new WfdProto.Ours(Arrays.asList(WfdProto.H264, WfdProto.H265), 3840, 2160, 60, false);
        WfdProto.Choice c = choose(caps, big);
        assertEquals(WfdProto.H265, c.codec);
        assertEquals("3840x2160p60", c.mode.toString());
        assertEquals(51, c.level);
        assertEquals("00 02 01 0010 000000200000 000000000000 000000000000 00 0000 0000 00 00", c.m4());
        c = choose(caps, h264Only());
        assertEquals(WfdProto.H264, c.codec);
        assertEquals("1920x1080p60", c.mode.toString());
    }

    @Test
    public void theSpecsExampleAndOddAnswersParse() throws Exception {
        WfdProto.Decoder d = new WfdProto.Decoder();
        String body = "wfd_video_formats: 00 00 01 01 00000001 00000000 00000000 00 0000 0000 00 none none\r\n"
                + "wfd_audio_codecs: LPCM 00000003 00\r\nwfd_3d_video_formats: none\r\nwfd_content_protection: none\r\n"
                + "wfd_display_edid: none\r\nwfd_coupled_sink: none\r\n"
                + "wfd_client_rtp_ports: RTP/AVP/UDP;unicast 1028 0 mode=play\r\n";
        d.feed(("RTSP/1.0 200 OK\r\nCSeq: 2\r\nContent-Length: " + body.length() + "\r\nContent-Type: text/parameters\r\n\r\n"
                + body).getBytes(StandardCharsets.UTF_8));
        WfdProto.Message m = d.next();
        WfdProto.Params p = WfdProto.Params.parse(m.body);
        assertEquals(1028, WfdProto.rtpPort(p.get("wfd_client_rtp_ports")));
        assertFalse(WfdProto.hasHdcp(p.get("wfd_content_protection")));
        assertEquals(-1, WfdProto.rtpPort("RTP/AVP/TCP;unicast 19000 0 mode=play"));
        assertEquals(-1, WfdProto.rtpPort("RTP/AVP/UDP;unicast 0 0 mode=play"));
        assertNull(WfdProto.videoFormats("none"));
        assertNull(WfdProto.videoFormats("00 00"));
        assertTrue(WfdProto.audioCodecs("AAC 00000001").isEmpty());
        assertFalse(WfdProto.playsLpcm(WfdProto.audioCodecs("AAC 00000001 00")));
    }

    @Test
    public void aMessageGoesOutAndComesBackTheSame() throws Exception {
        WfdProto.Message m = WfdProto.Message.request("SET_PARAMETER", "rtsp://localhost/wfd1.0").header("CSeq", "3")
                .body("wfd_trigger_method: SETUP\r\n");
        byte[] bytes = m.toBytes();
        WfdProto.Decoder d = new WfdProto.Decoder();
        d.feed(bytes, 0, 10);
        assertNull(d.next());
        d.feed(bytes, 10, bytes.length - 10);
        WfdProto.Message back = d.next();
        assertEquals("SET_PARAMETER", back.method);
        assertEquals(3, back.cseq());
        assertEquals("wfd_trigger_method: SETUP\r\n", back.body);
        assertEquals("27", back.get("content-length"));
        assertNull(d.next());
    }

    @Test
    public void sinksThatEndLinesWithABareLfAreRead() throws Exception {
        WfdProto.Decoder d = new WfdProto.Decoder();
        d.feed(("RTSP/1.0 200 OK\nCseq: 1\nPublic: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER\n\nOPTIONS * RTSP/1.0\r\n"
                + "CSeq: 1\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        WfdProto.Message a = d.next();
        assertEquals(200, a.code);
        assertEquals(1, a.cseq());
        assertEquals("OPTIONS", d.next().method);
        assertNull(d.next());
        WfdProto.Decoder bad = new WfdProto.Decoder();
        bad.feed("HTTP/1.1 200 OK\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        try {
            bad.next();
            org.junit.Assert.fail("HTTP taken for RTSP");
        } catch (java.io.IOException expected) {
            // refused
        }
        assertEquals("6B8B4567", WfdProto.Message.response(200, "OK").header("Session", "6B8B4567;timeout=30").session());
    }

    @Test
    public void theTablesAreWhatTheSpecLists() {
        assertEquals("1366x768p60", WfdProto.VESA_MODES[13].toString());
        assertEquals("1920x1200p30", WfdProto.VESA_MODES[28].toString());
        assertEquals("960x540p60", WfdProto.HH_MODES[9].toString());
        assertEquals("1920x1080p60", WfdProto.CEA_MODES[8].toString());
        assertEquals("3840x2160p60", WfdProto.CEA_MODES[21].toString());
    }

    @Test
    public void levelsFollowThePicture() {
        assertEquals(42, WfdProto.neededLevel(WfdProto.H264, new WfdProto.Mode(0, 0, 1920, 1080, 60, false)));
        assertEquals(40, WfdProto.neededLevel(WfdProto.H264, new WfdProto.Mode(0, 0, 1920, 1080, 30, false)));
        assertEquals(32, WfdProto.neededLevel(WfdProto.H264, new WfdProto.Mode(0, 0, 1280, 720, 60, false)));
        assertEquals(51, WfdProto.neededLevel(WfdProto.H264, new WfdProto.Mode(0, 0, 3840, 2160, 30, false)));
        assertEquals(51, WfdProto.neededLevel(WfdProto.H265, new WfdProto.Mode(0, 0, 3840, 2160, 60, false)));
        assertEquals(41, WfdProto.neededLevel(WfdProto.H265, new WfdProto.Mode(0, 0, 1920, 1080, 60, false)));
    }

    /** An M4 request as luchd's proto.rs writes it (ts_vectors.txt rtsp_m4). */
    @Test
    public void anM4IsLuchdsByteForByte() throws Exception {
        WfdProto.Params m4 = new WfdProto.Params()
                .set("wfd_video_formats", "00 00 01 10 00000100 00000000 00000000 00 0000 0000 00 none none")
                .set("wfd_audio_codecs", WfdProto.LPCM_48K)
                .set("wfd_presentation_URL", "rtsp://192.168.49.1/wfd1.0/streamid=0 none")
                .set("wfd_client_rtp_ports", "RTP/AVP/UDP;unicast 19000 0 mode=play")
                .set("wfd_content_protection", "none");
        WfdProto.Message msg = WfdProto.Message.request("SET_PARAMETER", "rtsp://localhost/wfd1.0").header("CSeq", "3")
                .body(m4.body());
        assertArrayEquals(MpegTsTest.vectors().get("rtsp_m4"), msg.toBytes());
    }
}
