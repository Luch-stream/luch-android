// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * {@link Fmp4}: the init piece and the pieces of a converted file, made from what a demuxer and the encoders give
 * (parameter sets in Annex B, an AudioSpecificConfig, an AC-3 frame), read back by {@link Convert#initCodecs} as the
 * same RFC 6381 names luch-parity's spec/codecs.json says for the real files' init pieces.
 */
public class Fmp4Test {
    private static JSONObject row(String id) throws Exception {
        try (InputStream in = Fmp4Test.class.getResourceAsStream("/parity/codecs.json")) {
            JSONArray rows = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getJSONArray("rows");
            for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).getString("id").equals(id)) return rows.getJSONObject(i);
        }
        throw new AssertionError("no row " + id);
    }

    /** The body of the first box {@code type} anywhere in {@code d} (searched by its name). */
    private static byte[] body(byte[] d, String type) {
        byte[] t = type.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 4; i + 4 <= d.length; i++) {
            if (d[i] == t[0] && d[i + 1] == t[1] && d[i + 2] == t[2] && d[i + 3] == t[3]) {
                int size = ByteBuffer.wrap(d, i - 4, 4).getInt();
                if (size >= 8 && i - 4 + size <= d.length) return Arrays.copyOfRange(d, i + 4, i - 4 + size);
            }
        }
        return null;
    }

    private static byte[] annexB(byte[]... nals) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] n : nals) {
            o.write(0);
            o.write(0);
            o.write(0);
            o.write(1);
            o.write(n, 0, n.length);
        }
        return o.toByteArray();
    }

    /** The parameter sets of an avcC record, as one Annex B buffer each: {SPS, PPS}. */
    private static byte[][] avcSets(byte[] c) {
        ByteBuffer b = ByteBuffer.wrap(c);
        b.position(5);
        int nSps = b.get() & 0x1f;
        List<byte[]> sps = new ArrayList<>(), pps = new ArrayList<>();
        for (int i = 0; i < nSps; i++) {
            byte[] n = new byte[b.getShort() & 0xffff];
            b.get(n);
            sps.add(n);
        }
        int nPps = b.get() & 0xff;
        for (int i = 0; i < nPps; i++) {
            byte[] n = new byte[b.getShort() & 0xffff];
            b.get(n);
            pps.add(n);
        }
        return new byte[][]{annexB(sps.toArray(new byte[0][])), annexB(pps.toArray(new byte[0][]))};
    }

    /** The NAL units of an hvcC record as one Annex B buffer. */
    private static byte[] hevcSets(byte[] c) {
        ByteBuffer b = ByteBuffer.wrap(c);
        b.position(22);
        int arrays = b.get() & 0xff;
        List<byte[]> all = new ArrayList<>();
        for (int a = 0; a < arrays; a++) {
            b.get();
            int n = b.getShort() & 0xffff;
            for (int k = 0; k < n; k++) {
                byte[] nal = new byte[b.getShort() & 0xffff];
                b.get(nal);
                all.add(nal);
            }
        }
        return annexB(all.toArray(new byte[0][]));
    }

    /** The AudioSpecificConfig in an esds (its descriptor of tag 5). */
    private static byte[] asc(byte[] esds) {
        for (int i = 0; i + 2 < esds.length; i++) {
            if (esds[i] == 5) {
                int j = i + 1, len = 0;
                while (j < esds.length && (esds[j] & 0x80) != 0) len = (len << 7) | (esds[j++] & 0x7f);
                len = (len << 7) | (esds[j++] & 0x7f);
                if (len > 0 && len < 8 && j + len <= esds.length) return Arrays.copyOfRange(esds, j, j + len);
            }
        }
        return null;
    }

    private static List<String> names(Fmp4.Track... tracks) {
        return Convert.initCodecs(Fmp4.init(Arrays.asList(tracks)));
    }

    @Test
    public void anH264AndAacInitIsNamedAsTheRealOne() throws Exception {
        for (String id : new String[]{"avc-copied-aac"}) {
            JSONObject r = row(id);
            byte[] init = Base64.getDecoder().decode(r.getString("init"));
            byte[][] sets = avcSets(body(init, "avcC"));
            byte[] asc = asc(body(init, "esds"));
            assertNotNull(id, asc);
            Fmp4.Track v = new Fmp4.Track(true, "avc1", Fmp4.avcC(sets[0], sets[1]), 320, 180, 0, 0, 90000);
            Fmp4.Track a = new Fmp4.Track(false, "mp4a", Fmp4.esds(0x40, asc, 128000), 0, 0, 2, 48000, 48000);
            List<String> want = new ArrayList<>();
            for (int i = 0; i < r.getJSONArray("want").length(); i++) want.add(r.getJSONArray("want").getString(i));
            assertEquals(id, want, names(v, a));
        }
    }

    @Test
    public void heAacKeepsItsObjectType() throws Exception {
        byte[] init = Base64.getDecoder().decode(row("avc-he-aac").getString("init"));
        Fmp4.Track a = new Fmp4.Track(false, "mp4a", Fmp4.esds(0x40, asc(body(init, "esds")), 64000), 0, 0, 2, 48000,
                48000);
        assertEquals(Collections.singletonList("mp4a.40.5"), names(a));
    }

    @Test
    public void anHevcInitIsNamedAsTheRealOne() throws Exception {
        JSONObject r = row("hevc-copied-aac");
        byte[] init = Base64.getDecoder().decode(r.getString("init"));
        byte[] sets = hevcSets(body(init, "hvcC"));
        Fmp4.Track v = new Fmp4.Track(true, "hvc1", Fmp4.hvcC(sets), 320, 180, 0, 0, 90000);
        assertEquals(Collections.singletonList("hvc1.1.6.L60.90"), names(v));
        Fmp4.HevcSps s = null;
        for (byte[] n : Fmp4.nals(sets)) if (((n[0] >> 1) & 0x3f) == 33) s = Fmp4.hevcSps(n);
        assertNotNull(s);
        assertEquals(8, s.lumaBits);
        assertEquals(1, s.chroma);
    }

    @Test
    public void ac3AndOpusAndFlacEntriesAreNamed() {
        // an AC-3 frame's start: 48 kHz, 448 kbit/s, 3/2 with LFE
        byte[] ac3 = {0x0b, 0x77, 0, 0, (byte) 0x1c, 0x40, (byte) 0xe1, 0x40, 0, 0};
        byte[] dac3 = Fmp4.dac3(ac3);
        assertNotNull(dac3);
        Fmp4.Track a = new Fmp4.Track(false, "ac-3", dac3, 0, 0, 6, 48000, 48000);
        byte[] head = new byte[19];
        System.arraycopy("OpusHead".getBytes(StandardCharsets.ISO_8859_1), 0, head, 0, 8);
        head[8] = 1;
        head[9] = 2;
        head[12] = (byte) 0x80;
        head[13] = (byte) 0xbb;
        Fmp4.Track o = new Fmp4.Track(false, "Opus", Fmp4.dOps(head), 0, 0, 2, 48000, 48000);
        byte[] flac = new byte[4 + 4 + 34];
        System.arraycopy("fLaC".getBytes(StandardCharsets.ISO_8859_1), 0, flac, 0, 4);
        flac[7] = 34;
        Fmp4.Track f = new Fmp4.Track(false, "fLaC", Fmp4.dfLa(flac), 0, 0, 2, 44100, 44100);
        assertEquals(Arrays.asList("ac-3", "Opus", "fLaC"), names(a, o, f));
        assertNull("not an AC-3 frame", Fmp4.dac3(new byte[10]));
    }

    @Test
    public void annexBBecomesLengthPrefixedWithoutDelimiters() {
        byte[] aud = {9, (byte) 0xf0}, sps = {0x67, 0x64, 0, 0x1f}, idr = {0x65, 1, 2, 0, 0, 3, 0};
        byte[] au = annexB(aud, sps, idr);
        byte[] lp = Fmp4.lengthPrefixed(au, false);
        ByteBuffer b = ByteBuffer.wrap(lp);
        assertEquals(4, b.getInt());
        byte[] n = new byte[4];
        b.get(n);
        assertArrayEquals(sps, n);
        assertEquals("a trailing zero of the unit is no start code's", 6, b.getInt());
        assertEquals(4 + 4 + 4 + 6, lp.length);
        byte[] already = {0, 0, 0, 2, 0x65, 1};
        assertArrayEquals(already, Fmp4.lengthPrefixed(already, false));
    }

    @Test
    public void aPieceSaysWhereItsDataIsAndWhenItStarts() {
        Fmp4.Track v = new Fmp4.Track(true, "avc1", null, 2, 2, 0, 0, 90000);
        Fmp4.Track a = new Fmp4.Track(false, "mp4a", null, 0, 0, 2, 48000, 48000);
        List<Fmp4.Sample> vs = Arrays.asList(new Fmp4.Sample(new byte[]{1, 2, 3}, 360000, 3000, 3000, true),
                new Fmp4.Sample(new byte[]{4}, 363000, 3000, -3000, false));
        List<Fmp4.Sample> as = Collections.singletonList(new Fmp4.Sample(new byte[]{9, 9}, 192000, 1024, 0, true));
        byte[] p = Fmp4.fragment(3, Arrays.asList(v, a), Arrays.asList(vs, as));
        byte[] moof = body(p, "moof");
        assertNotNull(moof);
        int mdat = 8 + moof.length;
        assertEquals("mdat", new String(p, mdat + 4, 4, StandardCharsets.ISO_8859_1));
        assertArrayEquals(new byte[]{1, 2, 3, 4, 9, 9}, Arrays.copyOfRange(p, mdat + 8, p.length));
        // the first trun's data offset: past the moof and the mdat's header
        byte[] trun = body(p, "trun");
        ByteBuffer t = ByteBuffer.wrap(trun);
        assertEquals(1, t.get());
        t.position(4);
        assertEquals(2, t.getInt());
        assertEquals(mdat + 8, t.getInt());
        byte[] tfdt = body(p, "tfdt");
        assertEquals(360000L, ByteBuffer.wrap(tfdt, 4, 8).getLong());
    }

    @Test
    public void aTurnedPictureCarriesItsMatrix() {
        Fmp4.Track v = new Fmp4.Track(true, "avc1", new byte[]{1, 0x64, 0, 0x1f, (byte) 0xff, (byte) 0xe0, 0}, 1080, 1920,
                0, 0, 90000);
        v.rotation = 90;
        byte[] tkhd = body(Fmp4.init(Collections.singletonList(v)), "tkhd");
        // version 0: flags 4, times 8, track 4, reserved 4, duration 4, reserved 8, layer 2, group 2, volume 2, 2
        ByteBuffer m = ByteBuffer.wrap(tkhd, 4 + 8 + 4 + 4 + 4 + 8 + 8, 36);
        assertEquals(0, m.getInt());
        assertEquals(0x10000, m.getInt());
        m.getInt();
        assertEquals(-0x10000, m.getInt());
        assertEquals(0, m.getInt());
    }

    @Test
    public void surroundComesDownToStereoInRange() {
        float[] lr = ConvertJob.Downmix.stereo(new float[]{1, 1, 1, 1, 1, 1}, 6);
        assertTrue(lr[0] <= 1.0001f && lr[0] > 0.99f);
        lr = ConvertJob.Downmix.stereo(new float[]{0, 0, 0, 1, 0, 0}, 6);
        assertEquals("the LFE left out", 0f, lr[0], 0f);
        assertEquals(48000, ConvertJob.Resample.outRate(96000));
        assertEquals(44100, ConvertJob.Resample.outRate(88200));
        assertEquals(44100, ConvertJob.Resample.outRate(44100));
        ConvertJob.Resample r = new ConvertJob.Resample();
        r.reset(96000, 48000);
        int out = 0;
        for (int k = 0; k < 10; k++) out += r.run(new short[2 * 960]).length / 2;
        assertTrue("half as many frames: " + out, Math.abs(out - 4800) <= 1);
    }
}
