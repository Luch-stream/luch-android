// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The muxer and RTP packetizer byte for byte against luchd's: resources/wfd/ts_vectors.txt was made by luchd's own
 * wfd/ts.rs and proto.rs (the same calls as here, run from a scratch crate), and the layout test is its
 * the_stream_is_laid_out_as_aosp_and_annex_d_say.
 */
public class MpegTsTest {
    static Map<String, byte[]> vectors() throws Exception {
        Map<String, byte[]> out = new HashMap<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                MpegTsTest.class.getResourceAsStream("/wfd/ts_vectors.txt"), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) {
                if (l.startsWith("#") || l.isEmpty()) continue;
                int sp = l.indexOf(' ');
                out.put(l.substring(0, sp), unhex(l.substring(sp + 1)));
            }
        }
        return out;
    }

    static byte[] unhex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** luchd's tests.rs au(): SPS, PPS and an IDR slice, or a P slice; {@code n} bytes of slice data. */
    static byte[] au(boolean idr, int n) {
        byte[] head = idr ? new byte[] {0, 0, 0, 1, 0x67, 0x42, (byte) 0xc0, 0x2a, (byte) 0x95, (byte) 0xa8, 0, 0, 0, 1, 0x68,
                (byte) 0xce, 0x3c, (byte) 0x80, 0, 0, 0, 1, 0x65} : new byte[] {0, 0, 0, 1, 0x41};
        byte[] b = Arrays.copyOf(head, head.length + n);
        for (int i = 0; i < n; i++) b[head.length + i] = (byte) (0x10 + i % 200);
        return b;
    }

    private static MpegTs.Mux cbp42(boolean lpcm) {
        return new MpegTs.Mux(false, MpegTs.CBP, 42, lpcm, false);
    }

    /** The layout test's stream: tables, a PCR, sizes around the packet boundaries, two LPCM PES, nulls. */
    static byte[] layout() {
        MpegTs.Mux mux = cbp42(true);
        MpegTs.Out out = new MpegTs.Out();
        mux.tables(out);
        mux.pcr(27_000_000L, out);
        int[] sizes = {20_000, 184 - 14 - 6 - 5, 184 - 14 - 6 - 6, 184 - 14 - 6 - 4, 1};
        for (int i = 0; i < sizes.length; i++) {
            byte[] a = au(i == 0, sizes[i]);
            mux.video(a, 0, a.length, 90_000 + i * 1500L, out);
        }
        byte[] pcm = new byte[MpegTs.LPCM_BYTES];
        Arrays.fill(pcm, (byte) 0x12);
        mux.lpcm(pcm, 0, pcm.length, 90_000, out);
        mux.lpcm(pcm, 0, pcm.length, 90_900, out);
        MpegTs.Mux.nulls(3, out);
        byte[] a = au(false, 10);
        mux.video(a, 0, a.length, 99_000, out);
        return out.bytes();
    }

    @Test
    public void tablesAreLuchds() throws Exception {
        Map<String, byte[]> v = vectors();
        MpegTs.Out o = new MpegTs.Out();
        cbp42(true).tables(o);
        assertArrayEquals(v.get("tables_cbp42_lpcm"), o.bytes());
        o = new MpegTs.Out();
        new MpegTs.Mux(false, MpegTs.CHP, 42, false, true).tables(o);
        assertArrayEquals(v.get("tables_chp42_aac"), o.bytes());
        o = new MpegTs.Out();
        new MpegTs.Mux(true, MpegTs.CBP, 51, false, false).tables(o);
        assertArrayEquals(v.get("tables_hevc_none"), o.bytes());
    }

    @Test
    public void aWholeStreamIsLuchdsByteForByte() throws Exception {
        assertArrayEquals(vectors().get("layout"), layout());
    }

    @Test
    public void aacAndHevcPiecesAreLuchds() throws Exception {
        Map<String, byte[]> v = vectors();
        MpegTs.Out o = new MpegTs.Out();
        byte[] adts = {(byte) 0xff, (byte) 0xf1, 0x4c, (byte) 0x80, 0x01, 0x7f, (byte) 0xfc, 1, 2, 3, 4};
        new MpegTs.Mux(false, MpegTs.CHP, 42, false, true).aac(adts, 0, adts.length, 123_456, o);
        assertArrayEquals(v.get("aac"), o.bytes());
        o = new MpegTs.Out();
        byte[] h = {0, 0, 0, 1, 0x40, 0x01, 0x0c, 0, 0, 0, 1, 0x26, 0x01, (byte) 0xaf};
        new MpegTs.Mux(true, MpegTs.CBP, 51, false, false).video(h, 0, h.length, (1L << 33) | 5, o);
        assertArrayEquals(v.get("hevc"), o.bytes());
    }

    @Test
    public void rtpIsLuchds() throws Exception {
        Map<String, byte[]> v = vectors();
        byte[] ts = layout();
        MpegTs.Rtp rtp = new MpegTs.Rtp(0x12345678, 65534);
        List<byte[]> got = new java.util.ArrayList<>();
        rtp.packets(ts, 0, 188 * 9, 0xdeadbeef, (p, len) -> got.add(Arrays.copyOf(p, len)));
        assertEquals(2, got.size());
        assertArrayEquals(v.get("rtp0"), got.get(0));
        assertArrayEquals(v.get("rtp1"), got.get(1));
        assertEquals(0, rtp.seq);   // wrapped, as luchd's
    }

    @Test
    public void ptsPcrAndCrcAreLuchds() throws Exception {
        Map<String, byte[]> v = vectors();
        assertArrayEquals(v.get("pts_8589934591"), MpegTs.ptsBytes((1L << 33) - 1));
        assertArrayEquals(v.get("pts_123456789"), MpegTs.ptsBytes(123_456_789L));
        assertArrayEquals(v.get("pcr_27000299"), MpegTs.pcrBytes(27_000_299L));
        assertArrayEquals(v.get("pcr_987654321012"), MpegTs.pcrBytes(987_654_321_012L));
        byte[] check = "123456789".getBytes(StandardCharsets.US_ASCII);
        assertEquals(0x0376e6e7, MpegTs.crc32(check, 0, check.length));
    }

    /** luchd's the_stream_is_laid_out_as_aosp_and_annex_d_say, through the strict sink's analyser. */
    @Test
    public void theStreamIsLaidOutAsAospAndAnnexDSay() {
        byte[] ts = layout();
        TsCheck t = new TsCheck();
        new MpegTs.Rtp(7, 65530).packets(ts, 0, ts.length, 0, t::rtp);
        t.finish();
        assertTrue(t.errors.toString(), t.errors.isEmpty());
        assertEquals(Integer.valueOf(MpegTs.PCR_PID), t.pcrPid);
        assertEquals(2, t.pmt.size());
        assertEquals(MpegTs.ST_H264, t.pmt.get(0)[0]);
        assertEquals(MpegTs.VIDEO_PID, t.pmt.get(0)[1]);
        assertArrayEquals(new byte[] {0x28, 4, 66, (byte) 0xc0, 42, 0x3f, 0x2a, 2, 0x7e, 0x1f}, (byte[]) t.pmt.get(0)[2]);
        assertEquals(MpegTs.ST_LPCM, t.pmt.get(1)[0]);
        assertEquals(Arrays.asList(1, 1), t.psiVersions);
        assertEquals(3, t.nulls);
        int[] sizes = {20_000, 184 - 14 - 6 - 5, 184 - 14 - 6 - 6, 184 - 14 - 6 - 4, 1};
        assertEquals(sizes.length + 1, t.video.size());
        for (int i = 0; i < sizes.length; i++) {
            TsCheck.Pes p = t.video.get(i);
            assertEquals(0xe0, p.streamId);
            assertEquals(90_000 + i * 1500L, p.pts);
            assertEquals(Integer.valueOf(9), p.nals().get(0));
            assertEquals(6 + au(i == 0, sizes[i]).length, p.payload.length);
        }
        assertEquals(Arrays.asList(9, 7, 8, 5), t.video.get(0).nals());
        assertEquals(2, t.audio.size());
        for (int i = 0; i < 2; i++) {
            TsCheck.Pes a = t.audio.get(i);
            assertEquals(0xbd, a.streamId);
            assertEquals(1934, a.declaredLen);
            assertEquals(90_000 + 900L * i, a.pts);
            assertArrayEquals(new byte[] {(byte) 0xa0, 0x06, 0x00, 0x11}, Arrays.copyOf(a.payload, 4));
            assertEquals(4 + MpegTs.LPCM_BYTES, a.payload.length);
        }
    }

    @Test
    public void anAccessUnitGetsADelimiterOnlyWhenItHasNone() {
        byte[] a = {0, 0, 0, 1, 0x67};
        assertEquals(6, MpegTs.aud(false, a, 0, a.length).length);
        byte[] b = {0, 0, 0, 1, 0x09, (byte) 0xf0};
        assertEquals(0, MpegTs.aud(false, b, 0, b.length).length);
        byte[] c = {0, 0, 1, 0x46, 0x01, 0x50};
        assertEquals(0, MpegTs.aud(true, c, 0, c.length).length);
        byte[] d = {0, 0, 1, 0x40, 0x01};
        assertEquals(7, MpegTs.aud(true, d, 0, d.length).length);
    }
}
