// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The mirroring bytes against luch-linux's screen.rs tests: tvpipe's vectors (crates/tvpipe/tests/vectors/
 * airplay-mirror/, cross-checked there with hashlib, openssl and ffmpeg) and luchd's own cases, value for value.
 */
public class AirPlayMirrorTest {
    static byte[] hex(String s) {
        String t = s.replaceAll("\\s", "");
        byte[] b = new byte[t.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(t.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    static long le64(byte[] b) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = v << 8 | (b[i] & 0xFF);
        return v;
    }

    private static final String SECRET = "404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f";

    @Test
    public void thePictureKeyComesFromThePairingAndTheStreamId() {
        byte[] s = hex(SECRET);
        assertArrayEquals(hex("5d664458f05910f73b85ca0e447b5de96ca5421dd54bbcdfe58f0b17c3aafd8b"),
                AirPlayMirror.pictureKey(s, 1794957874731085000L));
        assertArrayEquals(hex("743263973dd44a72ccba2b532f56f7c57d3eaa6213a02c1c6e2fb1894d161b93"),
                AirPlayMirror.pictureKey(s, 42));
        // the events connection's keys: the TV writes what the sender reads
        assertArrayEquals(hex("606e587efbcc23dd0b3bae773101dda7ecd5169f9de1b846259ee01997496c6f"),
                Hap.derive("Events-Salt", "Events-Write-Encryption-Key", s));
        assertArrayEquals(hex("d58f120c19a87e3897cc1bf7e34a3a8e39f0a032a3057317c4ebefc2c69ffae6"),
                Hap.derive("Events-Salt", "Events-Read-Encryption-Key", s));
    }

    private static final String VECTOR_H0 = "1c00000000100000382addc92b56120000000000000000000000000000000000"
            + "00000000000000000a0000feffccbbaa00000000000000000000000000000000"
            + "0000000000000000000000000000000000000000000000000000000000000000"
            + "0000000000000000000000000000000000000000000000000000000000000000";

    @Test
    public void framesAreSealedWithTheirHeaderAsAad() throws Exception {
        byte[] key = hex("5d664458f05910f73b85ca0e447b5de96ca5421dd54bbcdfe58f0b17c3aafd8b");
        AirPlayMirror.FrameSeal seal = new AirPlayMirror.FrameSeal(key);
        long t0 = le64(hex("382addc92b561200"));
        byte[] f0 = seal.frame(true, t0, hex("000000086588840033fffef6"));
        // the vector's header carries a PTP timeline at 40; with NTP it is 0
        byte[] h0 = hex(VECTOR_H0);
        Arrays.fill(h0, 40, 48, (byte) 0);
        assertArrayEquals(h0, Arrays.copyOf(f0, 128));
        // the sealing itself, with the vector's header as AAD
        assertArrayEquals(hex("d29472ada8bc096f4f49463fbc6b76a32b1f7d3cdede0bdf694ff898"),
                Hap.seal(key, Hap.counter(0), hex(VECTOR_H0), hex("000000086588840033fffef6")));
        assertArrayEquals(hex("5a8f3c428e5be4fd0ea71e8d7fe32d2dd8cc63e9d4a318d5fe"), Hap.seal(key, Hap.counter(1),
                hex("1900000000000000c0b265d22b56120000000000000000000000000000000000"
                        + "00000000000000000a0000feffccbbaa00000000000000000000000000000000"
                        + "0000000000000000000000000000000000000000000000000000000000000000"
                        + "0000000000000000000000000000000000000000000000000000000000000000"),
                hex("00000005419a3b118f")));
        // ours opens with our own header, and the counter moves on
        assertArrayEquals(hex("000000086588840033fffef6"),
                Hap.open(key, Hap.counter(0), Arrays.copyOf(f0, 128), Arrays.copyOfRange(f0, 128, f0.length)));
        byte[] f1 = seal.frame(false, t0 + 1, new byte[] {'x'});
        Hap.open(key, Hap.counter(1), Arrays.copyOf(f1, 128), Arrays.copyOfRange(f1, 128, f1.length));
    }

    @Test
    public void theCodecPacketAndTheHeartbeat() {
        byte[] sps = hex("67640028acb200f0044fcb8088000003000800000301e478c19240");
        byte[] pps = hex("68ebc3cb22c0");
        byte[] rec = AirPlayMirror.avcc(sps, pps);
        assertArrayEquals(hex("01640028ffe1001b67640028acb200f0044fcb8088000003000800000301e478"
                + "c1924001000668ebc3cb22c002000000"), rec);
        long t = le64(hex("382addc92b561200"));
        assertArrayEquals(hex("3000000001001601382addc92b5612000000f044000087440000000000000000"
                        + "00000000000000000000f0440000874400000000000000000000f04400008744"
                        + "0000000000000000000000000000000000000000000000000000000000000000"
                        + "0000000000000000000000000000000000000000000000000000000000000000"),
                AirPlayMirror.codecHeader(rec.length, t, 1920, 1080, AirPlayMirror.AVC));
        byte[] beat = new byte[128];
        beat[4] = 2;
        beat[6] = 0x1e;
        assertArrayEquals(beat, AirPlayMirror.heartbeat());
        byte[] fh = new byte[128];
        System.arraycopy(hex("0500000000000000382addc92b561200"), 0, fh, 0, 16);
        assertArrayEquals(fh, AirPlayMirror.frameHeader(5, false, t));
    }

    @Test
    public void theSoundPacketsAndSyncs() {
        byte[] key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f");
        assertArrayEquals(hex("8060000100000160000000000a7d388e1a7fc8ece5180fd488f0830546f9588a"
                        + "f74f0e190c3cd5f7c5b6ea8db153f4aee30000000000000000"),
                AirPlayMirror.audioPacket(1, 352, hex("202122232425262728292a2b2c2d2e2f3031323334"), key, 0));
        assertArrayEquals(hex("80600002000002c000000000b340265e2a2a71e35541bd762b58d5f44730fb09"
                        + "964de10100000000000000"),
                AirPlayMirror.audioPacket(2, 704, hex("50515253545556"), key, 1));
        int l = 3748;
        assertArrayEquals(hex("90d40004fffff2bc83bcd4ab72b020c400000160"),
                AirPlayMirror.sync(true, 352 - l, 0x83bcd4ab72b020c4L, 352));
        assertEquals(l, AirPlayMirror.Latency.pick("normal", false, false, true).audioSamples());
        // a resend request for 1..2 with 1 kept: it, then the expired answer for 2
        byte[] kept = hex("8060000100000160000000002b5e19a9ddc6ba09cf19a4b7a323f6db912e54010000000000000000");
        List<byte[]> a = AirPlayMirror.resendAnswers(hex("80d5000700010002"), 8, seq -> seq == 1 ? kept : null);
        assertEquals(2, a.size());
        assertArrayEquals(hex("80d600078060000100000160000000002b5e19a9ddc6ba09cf19a4b7a323f6db"
                + "912e54010000000000000000"), a.get(0));
        assertArrayEquals(hex("80d6000700020000"), a.get(1));
    }

    @Test
    public void aVerbatimAlacFrame() throws Exception {
        // L = 64 i - 11264, R = -3 i, big-endian as captured
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        for (int i = 0; i < 352; i++) {
            int l = 64 * i - 11264, r = -3 * i;
            pcm.write(l >> 8);
            pcm.write(l);
            pcm.write(r >> 8);
            pcm.write(r);
        }
        byte[] f = AirPlayMirror.alacVerbatim(pcm.toByteArray());
        assertEquals(1416, f.length);
        String want;
        try (InputStream in = AirPlayMirrorTest.class.getResourceAsStream("/airplay/alac_verbatim.hex")) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            want = new String(b.toByteArray(), StandardCharsets.US_ASCII);
        }
        // the whole frame, as ffmpeg's ALAC decoder took it in tvpipe's check
        assertArrayEquals(hex(want), f);
    }

    @Test
    public void annexBUnitsBecomeLengthPrefixedAndTheParameterSetsACodecPacket() {
        byte[] sps = {0x67, 0x64, 0x00, 0x28, (byte) 0xac};
        byte[] pps = {0x68, (byte) 0xeb, (byte) 0xc3};
        byte[] au = Hap.concat(new byte[] {0, 0, 0, 1, 0x09, (byte) 0xf0, 0, 0, 0, 1}, sps, new byte[] {0, 0, 1}, pps,
                new byte[] {0, 0, 1, 0x65, (byte) 0x88, (byte) 0x84, 0x00});
        AirPlayMirror.Packer p = new AirPlayMirror.Packer(AirPlayMirror.AVC, 1280, 720);
        AirPlayMirror.Packed first = p.pack(au);
        assertTrue(first.idr);
        assertArrayEquals(AirPlayMirror.avcc(sps, pps), first.config);
        assertArrayEquals(new byte[] {0, 0, 0, 3, 0x65, (byte) 0x88, (byte) 0x84}, first.unit);
        assertNull("the same parameter sets again: no new codec packet", p.pack(au).config);
        AirPlayMirror.Packed pf = p.pack(new byte[] {0, 0, 0, 1, 0x41, (byte) 0x9a, 0x3b});
        assertFalse(pf.idr);
        assertNull(pf.config);
        assertArrayEquals(new byte[] {0, 0, 0, 3, 0x41, (byte) 0x9a, 0x3b}, pf.unit);
        assertNull(new AirPlayMirror.Packer(AirPlayMirror.AVC, 8, 8).pack(new byte[] {0, 0, 1, 0x41, 1}));
    }

    @Test
    public void anotherEncodersParameterSetsMidShowGoOutInANewCodecPacket() {
        byte[] gs = {0x67, 0x64, 0x00, 0x28, (byte) 0xac}, gp = {0x68, (byte) 0xeb, (byte) 0xc3};
        byte[] cs = {0x67, 0x42, (byte) 0xc0, 0x28, (byte) 0xda}, cp = {0x68, (byte) 0xce, 0x3c, (byte) 0x80};
        AirPlayMirror.Packer p = new AirPlayMirror.Packer(AirPlayMirror.AVC, 1920, 1080);
        assertArrayEquals(AirPlayMirror.avcc(gs, gp), p.pack(au(gs, gp)).config);
        AirPlayMirror.Packed next = p.pack(au(cs, cp));
        assertTrue(next.idr);
        assertArrayEquals(AirPlayMirror.avcc(cs, cp), next.config);
        assertNull(p.pack(au(cs, cp)).config);
    }

    private static byte[] au(byte[] sps, byte[] pps) {
        return Hap.concat(new byte[] {0, 0, 0, 1}, sps, new byte[] {0, 0, 0, 1}, pps,
                new byte[] {0, 0, 0, 1, 0x65, (byte) 0x88, (byte) 0x84});
    }

    @Test
    public void hevcGoesAsAnHvc1SampleEntry() {
        byte[] vps = {0x40, 0x01, 0x0c, 0x01};
        byte[] sps = {0x42, 0x01, 0x01, 0x01, 0x60, 0, 0, 0, (byte) 0x90, 0, 0, 0, 0, 0, 0x5d, (byte) 0xa0};
        byte[] pps = {0x44, 0x01, (byte) 0xc1};
        byte[] au = Hap.concat(new byte[] {0, 0, 0, 1}, vps, new byte[] {0, 0, 0, 1}, sps, new byte[] {0, 0, 0, 1}, pps,
                new byte[] {0, 0, 0, 1, 0x26, 0x01, (byte) 0xaf});
        AirPlayMirror.Packed p = new AirPlayMirror.Packer(AirPlayMirror.HEVC, 1920, 1080).pack(au);
        assertTrue("IDR_W_RADL (19) is a keyframe", p.idr);
        byte[] c = p.config;
        assertEquals("hvc1", new String(c, 4, 4, StandardCharsets.US_ASCII));
        assertEquals(c.length, (c[0] & 0xFF) << 24 | (c[1] & 0xFF) << 16 | (c[2] & 0xFF) << 8 | (c[3] & 0xFF));
        assertEquals(1920, (c[32] & 0xFF) << 8 | (c[33] & 0xFF));
        int at = new String(c, StandardCharsets.ISO_8859_1).indexOf("hvcC") + 4;
        byte[] rec = Arrays.copyOfRange(c, at, c.length);
        assertEquals(1, rec[0]);
        assertArrayEquals(Arrays.copyOfRange(sps, 3, 15), Arrays.copyOfRange(rec, 1, 13));
        assertEquals("4-byte lengths", 3, rec[21] & 3);
        assertEquals("VPS, SPS, PPS", 3, rec[22]);
        assertArrayEquals(new byte[] {0, 0, 0, 3, 0x26, 0x01, (byte) 0xaf}, p.unit);
    }

    private static Map<String, Object> displays(Object... kv) {
        Map<String, Object> d = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) d.put((String) kv[i], kv[i + 1]);
        return Collections.<String, Object>singletonMap("displays", Collections.singletonList(d));
    }

    @Test
    public void theCanvasAndTheSizeSent() {
        AirPlayMirror.Canvas c = AirPlayMirror.Canvas.of(displays("widthPixels", 1280L, "heightPixels", 720L,
                "widthPixelsMax", 3840L, "heightPixelsMax", 2160L, "maxFPS", 60L), 0);
        assertEquals(1280, c.width);
        assertEquals(720, c.height);
        assertEquals(60, c.maxFps);
        assertArrayEquals("a 4K decoder keeps the 720p canvas", new int[] {1280, 720}, c.size(0, 0));
        assertArrayEquals("scaled into it", new int[] {1280, 720}, c.size(1920, 1080));
        assertArrayEquals(new int[] {1000, 600}, c.size(1000, 600));
        assertArrayEquals(new int[] {1920, 1080}, AirPlayMirror.Canvas.of(displays("width", 1280L, "height", 720L,
                "widthPixelsMax", 1920L, "heightPixelsMax", 1080L), 0).size(0, 0));
        Map<String, Object> none = Collections.emptyMap();
        assertArrayEquals(new int[] {1920, 1080}, AirPlayMirror.Canvas.of(none, 1L << 28).size(0, 0));
        assertArrayEquals(new int[] {1280, 720}, AirPlayMirror.Canvas.of(none, 0).size(0, 0));
    }

    private static String p(String a, boolean w, boolean lg, boolean au) {
        AirPlayMirror.Latency l = AirPlayMirror.Latency.pick(a, w, lg, au);
        return l.name + " " + l.videoMs + " " + l.audioMs + " " + l.fixedAudio;
    }

    @Test
    public void latencyProfiles() {
        assertEquals("normal 75 85 false", p("", false, false, true));
        assertEquals("wireless 100 170 false", p("auto", true, false, true));
        assertEquals("lg 300 300 true", p("", true, true, true));
        assertEquals("wireless 100 170 true", p("", true, true, false));
        assertEquals("low 40 50 false", p("low", true, false, true));
        assertEquals("fixed 2000 2000 false", p("9000", false, false, true));
        assertEquals(7497, AirPlayMirror.Latency.pick("wireless", false, false, true).audioSamples());
        assertEquals(13230, AirPlayMirror.Latency.pick("", true, true, true).audioSamples());
    }

    private static Map<String, Object> fmt(long m) {
        return Collections.<String, Object>singletonMap("supportedFormats",
                Collections.<String, Object>singletonMap("screenStream", m));
    }

    @Test
    public void soundFormatsAndTheVolumeAtTheStart() {
        Map<String, Object> none = Collections.emptyMap();
        assertEquals(AirPlayMirror.ALAC, AirPlayMirror.sound(fmt(0x1440800), 0));
        assertEquals(AirPlayMirror.PCM, AirPlayMirror.sound(fmt(0x800), 0));
        assertNull("AAC-ELD only", AirPlayMirror.sound(fmt(0x1000000), 0));
        assertEquals(AirPlayMirror.PCM, AirPlayMirror.sound(none, 1L << 18));
        assertEquals(AirPlayMirror.ALAC, AirPlayMirror.sound(none, 0));
        assertNull(AirPlayMirror.startVolume("AppleTV6,2", "Apple Inc.", 0, 0.0));
        assertEquals(-27.0, AirPlayMirror.startVolume("AppleTV6,2", "Apple Inc.", 0, -30.0), 0);
        assertEquals(-20.0, AirPlayMirror.startVolume("AppleTV6,2", "Apple Inc.", 0, null), 0);
        long lg = 1L << 49 | 1L << 51;
        assertEquals(-144.0, AirPlayMirror.startVolume("OLED65C5", "LG", lg, -144.0), 0);
        assertNull(AirPlayMirror.startVolume("OLED65C5", "LG", lg, -10.0));
        assertEquals(-20.0, AirPlayMirror.startVolume("Frame", "Samsung", 0, 0.0), 0);
        assertEquals(-12.0, AirPlayMirror.startVolume("Frame", "Samsung", 0, -12.0), 0);
        assertEquals(-27.0, AirPlayMirror.startVolume("Frame", "Samsung", 0, -144.0), 0);
    }

    @Test
    public void timesAreOurClockWithoutTheNtpEraPlusTheLead() {
        AirPlayMirror.Clock c = new AirPlayMirror.Clock(1_000_000_000L, 1_700_000_000_000L);
        // 1.5 s later: 1.5 in 32.32 more; less 1900..1970 and plus a 75 ms lead
        long t = AirPlayMirror.pictureTime(c, 2_500_000_000L, 75);
        long want = AirPlayMirror.Clock.ntp(1_700_000_001L, 500_000_000L) + AirPlayMirror.Clock.ntp(0, 75_000_000L);
        assertEquals((double) want, (double) t, 2);
        assertEquals(c.at(1_000_000_000L) - AirPlayMirror.Clock.dur(2_000_000_000L), c.at(-1_000_000_000L));
    }

    @Test
    public void heardFollowsTheEarliestArrivals() {
        AirPlayMirror.Heard h = new AirPlayMirror.Heard();
        long t0 = 5_000_000_000L;
        long[] lateUs = {0, 3000, 1000, 4000, 2000};
        for (int i = 0; i < lateUs.length; i++) {
            long n = i * 352L;
            h.arrived(n, t0 + n * 1_000_000_000L / 44100 + lateUs[i] * 1000);
        }
        assertEquals(1_000_000_000L, h.when(44100) - t0, 1000);
    }
}
