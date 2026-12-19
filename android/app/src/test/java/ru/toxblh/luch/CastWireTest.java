// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Cast Streaming's wire formats, with the vectors of luchd's own tests (cast_stream/crypto.rs, rtp.rs, rtcp.rs,
 * offer.rs, aac.rs, mod.rs), which in turn are NIST SP 800-38A's and Open Screen's unit tests' bytes.
 */
public class CastWireTest {
    static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) b[i] = (byte) v[i];
        return b;
    }

    private static final byte[] KEY = hex("2b7e151628aed2a6abf7158809cf4f3c"), MASK = hex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff");

    // ---- crypto.rs ----

    /** NIST SP 800-38A, F.5.1 CTR-AES128.Encrypt: frame 0 leaves the mask as the initial counter block. */
    @Test
    public void frameZeroIsTheNistCounterModeVector() {
        CastCrypt c = new CastCrypt(KEY, MASK);
        byte[] plain = hex("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51"
                + "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710");
        byte[] want = hex("874d6191b620e3261bef6864990db6ce9806f66b7970fdff8617187bb9fffdff"
                + "5ae4df3edbd5d35e5b4f09020db03eab1e031dda2fbe03d1792170a0f3009cee");
        byte[] got = c.apply(0, plain);
        assertArrayEquals(want, got);
        // Block 2's counter (..fdff00) carried from the last byte into the one before: a 128-bit count.
        assertArrayEquals(plain, c.apply(0, got));
        // A part of a block (the last of a frame) uses the start of its key stream.
        assertArrayEquals(Arrays.copyOf(want, 20), c.apply(0, Arrays.copyOf(plain, 20)));
    }

    /** The frame id is XORed into bytes 8..12 of the mask (luchd's the_frame_id_moves_the_counter). */
    @Test
    public void theFrameIdMovesTheCounter() {
        byte[] moved = MASK.clone();
        moved[8] ^= 1;
        moved[9] ^= 2;
        moved[10] ^= 3;
        moved[11] ^= 4;
        byte[] a = new CastCrypt(KEY, MASK).apply(0x01020304, new byte[40]);
        assertArrayEquals(new CastCrypt(KEY, moved).apply(0, new byte[40]), a);
        assertFalse(Arrays.equals(a, new CastCrypt(KEY, MASK).apply(1, new byte[40])));
        // the key stream itself, from `openssl enc -aes-128-ctr` with the moved counter block
        assertArrayEquals(hex("705c9262f052840d4ba3b8dcf30f930f4c07ebaa71db098955e540717f37768c29b2cdcd6a9309ee"), a);
    }

    // ---- rtp.rs ----

    /**
     * Open Screen's rtp_packet_parser_unittest.cc, "ParsesPacketWithAdaptiveLatencyExtension": a key frame with its
     * reference and a new playout delay of 270 ms. The packetizer makes these very bytes, and reads them back.
     */
    @Test
    public void aPacketIsLaidOutAsOpenScreenTestsIt() {
        byte[] want = bytes(
                0b1000_0000, 96, 0xde, 0xad,
                2, 4, 6, 8,
                0, 0, 1, 1,
                0b1100_0001, 64, 0x0, 0x0, 0x0, 0xc, 64,
                4, 2, 1, 14,
                1, 3, 5, 7, 9, 11, 13, 15, 17, 19, 21, 23, 25, 27, 29);
        CastRtp.Packet p = CastRtp.parse(want, want.length);
        assertNotNull(p);
        assertEquals(96, p.payloadType);
        assertEquals(0xdead, p.seq);
        assertEquals(0x02040608, p.rtpTimestamp);
        assertEquals(0x101, p.ssrc);
        assertTrue(p.key);
        assertEquals(64, p.frame);
        assertEquals(64, p.referenced);
        assertEquals(0, p.packetId);
        assertEquals(12, p.lastPacketId);
        assertEquals(270, p.newDelayMs);
        assertArrayEquals(Arrays.copyOfRange(want, 23, want.length), p.payload);
        CastRtp.Frame f = new CastRtp.Frame(0x140, 0x140, true, 0x02040608, 270, Arrays.copyOfRange(want, 23, want.length));
        // Open Screen's packet is the first of 13; ours is a frame of one: its last, with the marker.
        byte[] got = f.packet(0, 96, 0x101, 0xdead);
        assertEquals((byte) (0x80 | 96), got[1]);
        assertEquals(0, got[16]);
        assertEquals(0, got[17]);
        got[1] = 96;
        got[17] = 0x0c;
        assertArrayEquals(want, got);
    }

    /** "ParsesPacketForNonKeyFrameWithoutReferenceFrameId": without the bit, the frame before is implied. */
    @Test
    public void aPacketWithoutAReferenceMeansTheFrameBefore() {
        byte[] b = bytes(0b1000_0000, 96, 0xde, 0xad, 2, 4, 6, 8, 0, 0, 1, 1, 0, 42, 0x0, 0xb, 0x0, 0xc, 1, 3, 5);
        CastRtp.Packet p = CastRtp.parse(b, b.length);
        assertFalse(p.key);
        assertEquals(42, p.frame);
        assertEquals(41, p.referenced);
        assertEquals(11, p.packetId);
        assertEquals(12, p.lastPacketId);
        assertArrayEquals(bytes(1, 3, 5), p.payload);
        b[15] = 13;   // packet 13 of a frame whose last is 12
        assertNull(CastRtp.parse(b, b.length));
    }

    @Test
    public void aFrameIsCutAtTheSamePlacesWithOrWithoutANewDelay() {
        byte[] data = new byte[CastRtp.MAX_PAYLOAD * 2 + 10];
        for (int i = 0; i < data.length; i++) data[i] = (byte) i;
        CastRtp.Frame f = new CastRtp.Frame(7, 6, false, 1, 60, data);
        assertEquals(3, f.packets());
        java.io.ByteArrayOutputStream joined = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < 3; i++) {
            byte[] raw = f.packet(i, 96, 9, 100 + i);
            assertTrue(raw.length <= CastRtp.MAX_PACKET);
            CastRtp.Packet p = CastRtp.parse(raw, raw.length);
            assertEquals(i == 0 ? 60 : 0, p.newDelayMs);
            assertEquals("the marker is on the last packet", i == 2, (raw[1] & 0x80) != 0);
            joined.write(p.payload, 0, p.payload.length);
        }
        assertArrayEquals(data, joined.toByteArray());
        CastRtp.Frame empty = new CastRtp.Frame(7, 6, false, 1, 60, new byte[0]);
        assertEquals(1, empty.packets());
        byte[] raw = empty.packet(0, 96, 9, 1);
        assertEquals(0, CastRtp.parse(raw, raw.length).payload.length);
    }

    // ---- rtcp.rs ----

    /** Open Screen's compound_rtcp_parser_unittest.cc, "ParsesFeedbackWithNacks" (receiver SSRC 2, sender 1). */
    @Test
    public void feedbackWithNacksReadsAsOpenScreenReadsIt() {
        byte[] b = bytes(
                0b1000_0000 | 15, 206, 0x00, 0x0b,
                0, 0, 0, 2, 0, 0, 0, 1,
                'C', 'A', 'S', 'T', 0x0a, 0x07, 0x02, 0x28,
                0x0b, 0x00, 0x03, 0b0000_0000,
                0x0b, 0x00, 0x07, 0b1000_1101,
                0x0d, 0xff, 0xff, 0b0000_0000,
                0x0b, 0x00, 0x0b, 0b0000_0000,
                0x0c, 0xff, 0xff, 0b0000_0000,
                0x0d, 0x00, 0x01, 0b0000_0000,
                0x0e, 0x00, 0x00, 0b0100_0010);
        List<CastRtcp.Item> items = CastRtcp.parse(b, b.length);
        assertEquals(1, items.size());
        CastRtcp.Item f = items.get(0);
        assertEquals(CastRtcp.Item.FEEDBACK, f.kind);
        assertEquals(1, f.ssrc);
        assertEquals(10, f.checkpoint);
        assertEquals(552, f.delayMs);
        assertTrue(f.acks.isEmpty());
        assertEquals(7, f.nacks.size());
        assertEquals(Arrays.asList(7, 8, 10, 11, 15), f.nacks.get(1).packets(100));
        assertEquals(Arrays.asList(0, 1, 2, 3), f.nacks.get(2).packets(3));
        assertEquals(Arrays.asList(0, 2, 7), f.nacks.get(6).packets(100));
        assertEquals("only packets the frame has", Arrays.asList(0, 2), f.nacks.get(6).packets(2));
    }

    /** "ParsesFeedbackWithAcks": the CST2 bit vector, its first bit the checkpoint plus two. */
    @Test
    public void acksReadAsOpenScreenReadsThem() {
        byte[] b = bytes(
                0b1000_0000 | 15, 206, 0x00, 0x08,
                0, 0, 0, 2, 0, 0, 0, 1,
                'C', 'A', 'S', 'T', 0x0a, 0x00, 0x01, 0x26,
                'C', 'S', 'T', '2', 0x99, 0x0a,
                0xff, 0xff, 0, 1, 0, 0, 0, 0, 0, 0x80);
        CastRtcp.Item f = CastRtcp.parse(b, b.length).get(0);
        assertEquals(294, f.delayMs);
        List<Integer> frames = new ArrayList<>();
        for (int a : f.acks) frames.add(10 + a);
        List<Integer> want = new ArrayList<>();
        for (int i = 12; i <= 27; i++) want.add(i);
        want.add(36);
        want.add(91);
        assertEquals(want, frames);
        // What the fake receiver builds reads back the same.
        byte[] built = CastRtcp.feedback(2, 1, 10, 294, Collections.<CastRtcp.Nack>emptyList(), f.acks);
        assertEquals(0, built.length % 4);
        assertEquals(f.acks, CastRtcp.parse(built, built.length).get(0).acks);
    }

    /** "ParsesPictureLossIndicatorMessage", and a Receiver Report's block. */
    @Test
    public void pictureLossAndReports() {
        byte[] pli = bytes(0b1000_0001, 206, 0, 2, 0, 0, 0, 2, 0, 0, 0, 1);
        List<CastRtcp.Item> one = CastRtcp.parse(pli, pli.length);
        assertEquals(1, one.size());
        assertEquals(CastRtcp.Item.PICTURE_LOSS, one.get(0).kind);
        assertEquals(1, one.get(0).ssrc);
        assertArrayEquals(pli, CastRtcp.pictureLoss(2, 1));
        byte[] rr = CastRtcp.receiverReport(2, 1, 0x12345678, 65_536);
        byte[] both = new byte[rr.length + pli.length];
        System.arraycopy(rr, 0, both, 0, rr.length);
        System.arraycopy(pli, 0, both, rr.length, pli.length);
        List<CastRtcp.Item> items = CastRtcp.parse(both, both.length);
        assertEquals(2, items.size());
        assertEquals(CastRtcp.Item.REPORT, items.get(0).kind);
        assertEquals(1, items.get(0).ssrc);
        assertEquals(0x12345678, items.get(0).lastReport);
        assertEquals(65_536, items.get(0).since);
        assertEquals(CastRtcp.Item.PICTURE_LOSS, items.get(1).kind);
        byte[] sr = CastRtcp.senderReport(7, 0x0102030405060708L, 99, 3, 4);
        assertArrayEquals(new long[]{7, 0x0102030405060708L, 99}, CastRtcp.parseSenderReport(sr, sr.length));
        assertEquals(0x03040506, CastRtcp.reportId(0x0102030405060708L));
        assertTrue(CastRtcp.parse(bytes(0xde, 0xad), 2).isEmpty());
    }

    @Test
    public void frameIdsComeBackFromTheirLowBits() {
        assertEquals(10, CastRtcp.expand(10, 42));
        assertEquals(0x20a, CastRtcp.expand(0x0a, 0x22a));
        assertEquals(0xff, CastRtcp.expand(0xff, 0x100));
        assertEquals(0x100, CastRtcp.expand(0x00, 0x100));
        assertEquals(0x20b, CastRtcp.after(0x0b, 0x20a));
        assertEquals(0x301, CastRtcp.after(0x01, 0x2ff));
        assertEquals(-1, CastRtcp.after(0x0a, 0x20a));
    }

    @Test
    public void ntpTimesAreSecondsSince1900AndAFraction() {
        // 1970-01-01 plus half a second: NTP's offset, and 2^31 for the half
        assertEquals(2_208_988_800L << 32 | 0x80000000L, CastRtcp.ntp(500_000));
        assertEquals(75, CastRtcp.roundTripUs(1000, 1000, 0));
        assertEquals(50_000, CastRtcp.roundTripUs(0, 1_050_000, 65_536));
    }

    // ---- offer.rs ----

    private static List<CastOffer.Stream> streams() {
        byte[] ab = new byte[16], cd = new byte[16], zero = new byte[16], one = new byte[16], two = new byte[16],
                three = new byte[16];
        Arrays.fill(ab, (byte) 0xab);
        Arrays.fill(cd, (byte) 0xcd);
        Arrays.fill(one, (byte) 1);
        Arrays.fill(two, (byte) 2);
        Arrays.fill(three, (byte) 3);
        return Arrays.asList(new CastOffer.Stream(0, "video/hevc", 11, ab, one),
                new CastOffer.Stream(1, "video/avc", 12, cd, two),
                new CastOffer.Stream(2, "audio/opus", 13, zero, three));
    }

    @Test
    public void theOfferNamesEveryStreamAsOpenScreenParsesIt() throws Exception {
        JSONObject o = CastOffer.offer(4, streams(), 1920, 1080, 60, 8000, 100);
        assertEquals("OFFER", o.getString("type"));
        assertEquals(4, o.getLong("seqNum"));
        assertEquals("mirroring", o.getJSONObject("offer").getString("castMode"));
        JSONArray s = o.getJSONObject("offer").getJSONArray("supportedStreams");
        assertEquals(3, s.length());
        assertEquals("hevc", s.getJSONObject(0).getString("codecName"));
        JSONObject v = s.getJSONObject(1);
        assertEquals("h264", v.getString("codecName"));
        assertEquals("video_source", v.getString("type"));
        assertEquals("cast", v.getString("rtpProfile"));
        assertEquals(96, v.getInt("rtpPayloadType"));
        assertEquals(12, v.getLong("ssrc"));
        assertEquals("1/90000", v.getString("timeBase"));
        assertEquals(100, v.getInt("targetDelay"));
        assertEquals(8_000_000, v.getLong("maxBitRate"));
        assertEquals("60000/1000", v.getString("maxFrameRate"));
        assertEquals(new String(new char[16]).replace("\0", "cd"), v.getString("aesKey"));
        assertEquals(new String(new char[16]).replace("\0", "02"), v.getString("aesIvMask"));
        assertEquals(1920, v.getJSONArray("resolutions").getJSONObject(0).getInt("width"));
        assertFalse(v.getBoolean("receiverRtcpEventLog"));
        assertEquals("adaptive_playout_delay", v.getJSONArray("rtpExtensions").getString(0));
        JSONObject a = s.getJSONObject(2);
        assertEquals("audio_source", a.getString("type"));
        assertEquals("opus", a.getString("codecName"));
        assertEquals(127, a.getInt("rtpPayloadType"));
        assertEquals("1/48000", a.getString("timeBase"));
        assertEquals(2, a.getInt("channels"));
        assertEquals(48_000, a.getInt("sampleRate"));
        assertEquals(128_000, a.getInt("bitRate"));
        assertEquals(5000, CastOffer.offer(1, streams(), 1920, 1080, 60, 8000, 9000).getJSONObject("offer")
                .getJSONArray("supportedStreams").getJSONObject(0).getInt("targetDelay"));
    }

    @Test
    public void anAnswerSaysWhatWasTakenAndTheLimits() throws Exception {
        JSONObject v = new JSONObject("{\"type\": \"ANSWER\", \"seqNum\": 4, \"result\": \"ok\", \"answer\": {"
                + "\"udpPort\": 47439, \"sendIndexes\": [1, 2], \"ssrcs\": [22, 23], \"castMode\": \"mirroring\","
                + "\"constraints\": {\"video\": {\"maxBitRate\": 5000000, \"maxDimensions\": {\"width\": 1280, \"height\": 720},"
                + "\"maxDelay\": 3000}, \"audio\": {\"maxBitRate\": 128000}}}}");
        CastOffer.Answer a = CastOffer.answer(v, 4);
        assertNull(a.refused);
        assertEquals(47439, a.udpPort);
        assertEquals(2, a.taken.size());
        assertArrayEquals(new long[]{1, 22}, a.taken.get(0));
        assertArrayEquals(new long[]{2, 23}, a.taken.get(1));
        assertEquals(5_000_000, a.maxBps);
        assertEquals(1280, a.maxWidth);
        assertEquals(720, a.maxHeight);
        assertEquals(3000, a.maxDelayMs);
        assertNull("the answer to another offer", CastOffer.answer(v, 5));
        JSONObject no = new JSONObject("{\"type\": \"ANSWER\", \"seqNum\": 1, \"result\": \"error\","
                + "\"error\": {\"code\": 2, \"description\": \"no supported streams\"}}");
        assertEquals("the TV refused the stream: no supported streams", CastOffer.answer(no, 1).refused);
    }

    /** mod.rs's a_picture_is_fitted_to_what_the_tv_takes. */
    @Test
    public void aPictureIsFittedToWhatTheTvTakes() {
        assertArrayEquals(new int[]{1920, 1080}, CastOffer.fit(1920, 1080, 0, 0));
        assertArrayEquals(new int[]{1280, 720}, CastOffer.fit(1920, 1080, 1280, 720));
        assertArrayEquals(new int[]{1152, 720}, CastOffer.fit(1728, 1080, 1280, 720));
        assertArrayEquals(new int[]{1280, 720}, CastOffer.fit(1280, 720, 1920, 1080));
    }

    /** mod.rs's the_sound_offered_is_opus_then_aac: here each only where the phone has its encoder. */
    @Test
    public void theSoundOfferedIsOpusThenAac() {
        assertEquals(Arrays.asList("audio/opus", "audio/aac"), CastOffer.soundOffer(true, true, true));
        assertEquals(Collections.singletonList("audio/opus"), CastOffer.soundOffer(true, true, false));
        assertEquals(Collections.singletonList("audio/aac"), CastOffer.soundOffer(true, false, true));
        assertTrue(CastOffer.soundOffer(false, true, true).isEmpty());
        assertEquals(Arrays.asList("video/avc", "video/hevc"),
                CastOffer.videoOffer(new java.util.LinkedHashSet<>(Arrays.asList("video/hevc", "video/av01", "video/avc"))));
        assertEquals(20_000, CastOffer.kbpsFor(1920, 1080));
        assertEquals(20_000, CastOffer.kbpsFor(1280, 720));
        assertEquals(40_000, CastOffer.kbpsFor(3840, 2160));
    }

    // ---- aac.rs ----

    /** The header as ISO/IEC 14496-3 lays it out, read back field by field (luchd's test). */
    @Test
    public void anAdtsHeaderSaysLc48kHzStereoAndTheLength() {
        byte[] h = CastAac.adts(371);
        long bits = 0;
        for (byte x : h) bits = bits << 8 | (x & 0xff);
        assertEquals(0xfff, field(bits, 0, 12));
        assertEquals("MPEG-4", 0, field(bits, 12, 1));
        assertEquals("no CRC", 1, field(bits, 15, 1));
        assertEquals("AAC-LC", 1, field(bits, 16, 2));
        assertEquals("48 kHz", 3, field(bits, 18, 4));
        assertEquals("stereo", 2, field(bits, 23, 3));
        assertEquals("the frame's length with its header", 378, field(bits, 30, 13));
        assertEquals(0x7ff, field(bits, 43, 11));
        assertEquals("one raw data block", 0, field(bits, 54, 2));
    }

    private static long field(long bits, int from, int n) {
        return bits >>> (56 - from - n) & ((1L << n) - 1);
    }
}
