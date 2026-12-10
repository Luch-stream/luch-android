// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The fMP4 of a converted file's HLS pieces (PROTOCOL.md 4b): its init piece (ftyp, moov with mvex) and its pieces
 * (moof, mdat), from the tracks' formats and samples as the phone's demuxer and encoders give them (H.264 and HEVC in
 * Annex B, their parameter sets apart). HEVC goes as {@code hvc1}, as Apple's players take it. Plain Java, for JVM
 * tests; {@code ConvertJob} feeds it.
 */
final class Fmp4 {
    private Fmp4() {
    }

    /** A track of the pieces. */
    static final class Track {
        /** {@code vide} or {@code soun}. */
        final boolean video;
        /** The sample entry's type: avc1, hvc1, av01, vp09, mp4a, ac-3, ec-3, Opus, fLaC, alac. */
        final String entry;
        /** The configuration box (avcC, hvcC, av1C, vpcC, esds, dac3, dec3, dOps, dfLa, alac) whole; may be null. */
        final byte[] config;
        final int width, height, channels, sampleRate, timescale;
        /** A colr box (nclx) whole, for a picture whose colours are said; null when not. */
        byte[] colr;
        /** Its language (ISO 639-2, three letters) or null. */
        String lang;
        /** A picture to be turned by 90, 180 or 270 degrees when shown (its width and height are as coded). */
        int rotation;

        Track(boolean video, String entry, byte[] config, int width, int height, int channels, int sampleRate,
              int timescale) {
            this.video = video;
            this.entry = entry;
            this.config = config;
            this.width = width;
            this.height = height;
            this.channels = channels;
            this.sampleRate = sampleRate;
            this.timescale = timescale;
        }
    }

    /** One sample of a piece: its data as it goes into mdat, its times in its track's timescale. */
    static final class Sample {
        final byte[] data;
        final long dts;
        final int duration, cto;
        final boolean sync;

        Sample(byte[] data, long dts, int duration, int cto, boolean sync) {
            this.data = data;
            this.dts = dts;
            this.duration = duration;
            this.cto = cto;
            this.sync = sync;
        }
    }

    // ---- boxes ----

    private static final class Out extends ByteArrayOutputStream {
        Out u8(int v) {
            write(v & 0xff);
            return this;
        }

        Out u16(int v) {
            return u8(v >> 8).u8(v);
        }

        Out u24(int v) {
            return u8(v >> 16).u8(v >> 8).u8(v);
        }

        Out u32(long v) {
            return u16((int) (v >> 16)).u16((int) v);
        }

        Out u64(long v) {
            return u32(v >>> 32).u32(v);
        }

        Out bytes(byte[] b) {
            if (b != null) write(b, 0, b.length);
            return this;
        }

        Out ascii(String s) {
            return bytes(s.getBytes(StandardCharsets.ISO_8859_1));
        }

        Out zeros(int n) {
            for (int i = 0; i < n; i++) write(0);
            return this;
        }
    }

    static byte[] box(String type, byte[]... parts) {
        int len = 8;
        for (byte[] p : parts) len += p == null ? 0 : p.length;
        Out o = new Out();
        o.u32(len).ascii(type);
        for (byte[] p : parts) o.bytes(p);
        return o.toByteArray();
    }

    private static byte[] full(String type, int version, int flags, byte[]... parts) {
        byte[] vf = new Out().u8(version).u24(flags).toByteArray();
        byte[][] all = new byte[parts.length + 1][];
        all[0] = vf;
        System.arraycopy(parts, 0, all, 1, parts.length);
        return box(type, all);
    }

    private static final int ONE = 0x10000;

    /** The display matrix of a picture turned by {@code rotation} degrees (as Media3's and FFmpeg's demuxers read it). */
    private static byte[] matrix(int rotation) {
        int a = ONE, b = 0, c = 0, d = ONE;
        if (rotation == 90) {
            a = 0;
            b = ONE;
            c = -ONE;
            d = 0;
        } else if (rotation == 180) {
            a = -ONE;
            d = -ONE;
        } else if (rotation == 270) {
            a = 0;
            b = -ONE;
            c = ONE;
            d = 0;
        }
        Out o = new Out();
        for (int m : new int[]{a, b, 0, c, d, 0, 0, 0, 0x40000000}) o.u32(m & 0xffffffffL);
        return o.toByteArray();
    }

    /** The init piece of {@code tracks} (track ids from 1, in their order). */
    static byte[] init(List<Track> tracks) {
        byte[] ftyp = box("ftyp", new Out().ascii("iso5").u32(512).ascii("iso5iso6mp41").toByteArray());
        Out mvhd = new Out();
        mvhd.u32(0).u32(0).u32(1000).u32(0).u32(0x10000).u16(0x100).zeros(10).bytes(matrix(0)).zeros(24)
                .u32(tracks.size() + 1);
        List<byte[]> moov = new ArrayList<>();
        moov.add(full("mvhd", 0, 0, mvhd.toByteArray()));
        Out mvex = new Out();
        for (int i = 0; i < tracks.size(); i++) {
            moov.add(trak(tracks.get(i), i + 1));
            mvex.bytes(full("trex", 0, 0, new Out().u32(i + 1).u32(1).u32(0).u32(0).u32(0).toByteArray()));
        }
        moov.add(box("mvex", mvex.toByteArray()));
        return concat(ftyp, box("moov", moov.toArray(new byte[0][])));
    }

    private static byte[] trak(Track t, int id) {
        Out tkhd = new Out();
        tkhd.u32(0).u32(0).u32(id).u32(0).u32(0).zeros(8).u16(0).u16(0).u16(t.video ? 0 : 0x100).u16(0)
                .bytes(matrix(t.rotation)).u32((long) t.width << 16).u32((long) t.height << 16);
        Out mdhd = new Out();
        mdhd.u32(0).u32(0).u32(t.timescale).u32(0).u16(language(t.lang)).u16(0);
        String handler = t.video ? "vide" : "soun";
        byte[] hdlr = full("hdlr", 0, 0, new Out().u32(0).ascii(handler).zeros(12)
                .ascii(t.video ? "VideoHandler" : "SoundHandler").u8(0).toByteArray());
        byte[] head = t.video ? full("vmhd", 0, 1, new Out().zeros(8).toByteArray())
                : full("smhd", 0, 0, new Out().zeros(4).toByteArray());
        byte[] dinf = box("dinf", full("dref", 0, 0, new Out().u32(1).toByteArray(), full("url ", 0, 1)));
        byte[] stbl = box("stbl", full("stsd", 0, 0, new Out().u32(1).toByteArray(), entry(t)),
                full("stts", 0, 0, new Out().u32(0).toByteArray()), full("stsc", 0, 0, new Out().u32(0).toByteArray()),
                full("stsz", 0, 0, new Out().u32(0).u32(0).toByteArray()),
                full("stco", 0, 0, new Out().u32(0).toByteArray()));
        byte[] minf = box("minf", head, dinf, stbl);
        byte[] mdia = box("mdia", full("mdhd", 0, 0, mdhd.toByteArray()), hdlr, minf);
        return box("trak", full("tkhd", 0, 3, tkhd.toByteArray()), mdia);
    }

    /** ISO 639-2 in mdhd's 3 x 5 bits; "und" when none. */
    private static int language(String lang) {
        String l = lang != null && lang.length() == 3 && lang.matches("[a-z]{3}") ? lang : "und";
        return ((l.charAt(0) - 0x60) << 10) | ((l.charAt(1) - 0x60) << 5) | (l.charAt(2) - 0x60);
    }

    private static byte[] entry(Track t) {
        Out o = new Out();
        o.zeros(6).u16(1);
        if (t.video) {
            o.u16(0).u16(0).zeros(12).u16(t.width).u16(t.height).u32(0x480000).u32(0x480000).u32(0).u16(1)
                    .zeros(32).u16(0x18).u16(0xffff);
            o.bytes(t.config).bytes(t.colr);
        } else {
            o.zeros(8).u16(t.channels).u16(16).u16(0).u16(0).u32(t.sampleRate > 0 && t.sampleRate <= 0xffff ? (long) t.sampleRate << 16 : 0);
            o.bytes(t.config);
        }
        return box(t.entry, o.toByteArray());
    }

    /**
     * Piece {@code seq} (from 1): a moof of a traf per track that has samples, then one mdat; {@code samples} per track
     * in the order of {@link #init}'s tracks (empty: none in this piece).
     */
    static byte[] fragment(int seq, List<Track> tracks, List<List<Sample>> samples) {
        // the moof's size first: the data offsets point past it
        byte[] moof = moof(seq, tracks, samples, 0);
        int dataStart = moof.length + 8;
        moof = moof(seq, tracks, samples, dataStart);
        long mdatLen = 8;
        for (List<Sample> l : samples) for (Sample s : l) mdatLen += s.data.length;
        Out o = new Out();
        o.bytes(moof).u32(mdatLen).ascii("mdat");
        for (List<Sample> l : samples) for (Sample s : l) o.bytes(s.data);
        return o.toByteArray();
    }

    private static byte[] moof(int seq, List<Track> tracks, List<List<Sample>> samples, int dataStart) {
        List<byte[]> parts = new ArrayList<>();
        parts.add(full("mfhd", 0, 0, new Out().u32(seq).toByteArray()));
        long offset = dataStart;
        for (int i = 0; i < tracks.size(); i++) {
            List<Sample> l = samples.get(i);
            if (l.isEmpty()) continue;
            boolean video = tracks.get(i).video;
            byte[] tfhd = full("tfhd", 0, 0x020000, new Out().u32(i + 1).toByteArray());
            byte[] tfdt = full("tfdt", 1, 0, new Out().u64(l.get(0).dts).toByteArray());
            int flags = 0x001 | 0x100 | 0x200 | 0x400 | (video ? 0x800 : 0);
            Out t = new Out();
            t.u32(l.size()).u32(offset);
            for (Sample s : l) {
                t.u32(s.duration & 0xffffffffL).u32(s.data.length).u32(s.sync ? 0x02000000 : 0x01010000L);
                if (video) t.u32(s.cto & 0xffffffffL);
                offset += s.data.length;
            }
            parts.add(box("traf", tfhd, tfdt, full("trun", 1, flags, t.toByteArray())));
        }
        return box("moof", parts.toArray(new byte[0][]));
    }

    static byte[] concat(byte[]... parts) {
        Out o = new Out();
        for (byte[] p : parts) o.bytes(p);
        return o.toByteArray();
    }

    // ---- NAL units ----

    /** The NAL units of an Annex B stream (00 00 01 or 00 00 00 01 before each); a stream without one is one unit. */
    static List<byte[]> nals(byte[] b) {
        List<byte[]> out = new ArrayList<>();
        int start = -1;
        int i = 0;
        while (i + 2 < b.length) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) {
                if (start >= 0) out.add(trimZeros(b, start, i));
                start = i + 3;
                i += 3;
            } else {
                i++;
            }
        }
        if (start >= 0) out.add(trimZeros(b, start, b.length));
        else if (b.length > 0) out.add(b.clone());
        return out;
    }

    private static byte[] trimZeros(byte[] b, int from, int to) {
        while (to > from && b[to - 1] == 0) to--;   // the next start code's leading zero
        byte[] n = new byte[to - from];
        System.arraycopy(b, from, n, 0, n.length);
        return n;
    }

    /** Whether {@code b} is Annex B (starts with a start code). */
    static boolean annexB(byte[] b) {
        return b.length >= 4 && b[0] == 0 && b[1] == 0 && (b[2] == 1 || (b[2] == 0 && b[3] == 1));
    }

    /**
     * An access unit for avc1/hvc1: each NAL unit after its length in 4 bytes, access unit delimiters dropped. One
     * that is not Annex B is taken as length-prefixed already.
     */
    static byte[] lengthPrefixed(byte[] au, boolean hevc) {
        if (!annexB(au)) return au;
        Out o = new Out();
        for (byte[] n : nals(au)) {
            if (n.length == 0) continue;
            int type = hevc ? (n[0] >> 1) & 0x3f : n[0] & 0x1f;
            if (hevc ? type == 35 : type == 9) continue;
            o.u32(n.length).bytes(n);
        }
        return o.toByteArray();
    }

    // ---- configuration boxes ----

    /** avcC from the SPS and PPS (each with or without a start code). */
    static byte[] avcC(byte[] spsIn, byte[] ppsIn) {
        List<byte[]> sps = new ArrayList<>(), pps = new ArrayList<>();
        for (byte[] n : nals(spsIn)) sort(n, sps, pps);
        if (ppsIn != null) for (byte[] n : nals(ppsIn)) sort(n, sps, pps);
        if (sps.isEmpty() || sps.get(0).length < 4) return null;
        byte[] s = sps.get(0);
        Out o = new Out();
        o.u8(1).u8(s[1]).u8(s[2]).u8(s[3]).u8(0xff).u8(0xe0 | sps.size());
        for (byte[] n : sps) o.u16(n.length).bytes(n);
        o.u8(pps.size());
        for (byte[] n : pps) o.u16(n.length).bytes(n);
        return box("avcC", o.toByteArray());
    }

    private static void sort(byte[] n, List<byte[]> sps, List<byte[]> pps) {
        if (n.length == 0) return;
        int t = n[0] & 0x1f;
        if (t == 7) sps.add(n);
        else if (t == 8) pps.add(n);
    }

    /** The H.264 profile of an SPS as hw.play names it, and its bit depth: {"high", 8}. */
    static Object[] avcProfile(byte[] spsIn) {
        for (byte[] n : nals(spsIn)) {
            if (n.length < 4 || (n[0] & 0x1f) != 7) continue;
            int p = n[1] & 0xff;
            int bits = 8;
            if (p == 100 || p == 110 || p == 122 || p == 244 || p == 44 || p == 83 || p == 86 || p == 118 || p == 128
                    || p == 138 || p == 139 || p == 134 || p == 135) {
                try {
                    Bits b = new Bits(unescape(n), 4);
                    b.ue();   // seq_parameter_set_id
                    int chroma = b.ue();
                    if (chroma == 3) b.bit();
                    bits = 8 + b.ue();
                } catch (RuntimeException ignored) {
                    bits = p == 110 || p == 122 || p == 244 ? 10 : 8;
                }
            }
            String name;
            switch (p) {
                case 66: name = "baseline"; break;
                case 77: name = "main"; break;
                case 88: name = "extended"; break;
                case 100: name = "high"; break;
                case 110: name = "high10"; break;
                case 122: name = "high422"; break;
                case 244: name = "high444"; break;
                default: name = "";
            }
            return new Object[]{name, bits};
        }
        return new Object[]{"", 8};
    }

    /** An HEVC SPS's facts: profile space, tier, profile, compat flags, constraint flags, level, bit depths. */
    static final class HevcSps {
        int space, tier, profile, level, chroma = 1, lumaBits = 8, chromaBits = 8, subLayers = 1;
        boolean nested;
        long compat;
        final byte[] constraint = new byte[6];
    }

    /** {@code n}'s RBSP: the emulation prevention bytes (00 00 03) taken out. */
    static byte[] unescape(byte[] n) {
        Out o = new Out();
        int zeros = 0;
        for (byte x : n) {
            if (zeros >= 2 && x == 3) {
                zeros = 0;
                continue;
            }
            o.write(x);
            zeros = x == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static final class Bits {
        final byte[] d;
        int pos;

        Bits(byte[] d, int byteOffset) {
            this.d = d;
            this.pos = byteOffset * 8;
        }

        int bit() {
            if (pos >= d.length * 8) throw new IndexOutOfBoundsException("past the end");
            int v = (d[pos >> 3] >> (7 - (pos & 7))) & 1;
            pos++;
            return v;
        }

        long bits(int n) {
            long v = 0;
            for (int i = 0; i < n; i++) v = (v << 1) | bit();
            return v;
        }

        int ue() {
            int z = 0;
            while (bit() == 0) {
                if (++z > 31) throw new IllegalStateException("not a number");
            }
            return (int) ((1L << z) - 1 + bits(z));
        }
    }

    /** The facts of an HEVC SPS NAL unit (with its 2-byte header); null when it does not parse. */
    static HevcSps hevcSps(byte[] nal) {
        try {
            byte[] r = unescape(nal);
            Bits b = new Bits(r, 2);
            HevcSps s = new HevcSps();
            b.bits(4);
            int maxSub = (int) b.bits(3);
            s.subLayers = maxSub + 1;
            s.nested = b.bit() == 1;
            s.space = (int) b.bits(2);
            s.tier = b.bit();
            s.profile = (int) b.bits(5);
            s.compat = b.bits(32);
            for (int i = 0; i < 6; i++) s.constraint[i] = (byte) b.bits(8);
            s.level = (int) b.bits(8);
            boolean[] prof = new boolean[maxSub], lev = new boolean[maxSub];
            for (int i = 0; i < maxSub; i++) {
                prof[i] = b.bit() == 1;
                lev[i] = b.bit() == 1;
            }
            if (maxSub > 0) for (int i = maxSub; i < 8; i++) b.bits(2);
            for (int i = 0; i < maxSub; i++) {
                if (prof[i]) b.bits(88);
                if (lev[i]) b.bits(8);
            }
            b.ue();   // sps_seq_parameter_set_id
            s.chroma = b.ue();
            if (s.chroma == 3) b.bit();
            b.ue();
            b.ue();   // the picture's width and height
            if (b.bit() == 1) {
                b.ue();
                b.ue();
                b.ue();
                b.ue();
            }
            s.lumaBits = 8 + b.ue();
            s.chromaBits = 8 + b.ue();
            return s;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** hvcC from the VPS, SPS and PPS (Annex B, in one or more buffers); null without an SPS that parses. */
    static byte[] hvcC(byte[]... parameterSets) {
        List<byte[]> vps = new ArrayList<>(), sps = new ArrayList<>(), pps = new ArrayList<>(), sei = new ArrayList<>();
        for (byte[] buf : parameterSets) {
            if (buf == null) continue;
            for (byte[] n : nals(buf)) {
                if (n.length < 2) continue;
                int t = (n[0] >> 1) & 0x3f;
                if (t == 32) vps.add(n);
                else if (t == 33) sps.add(n);
                else if (t == 34) pps.add(n);
                else if (t == 39) sei.add(n);
            }
        }
        if (sps.isEmpty()) return null;
        HevcSps s = hevcSps(sps.get(0));
        if (s == null) return null;
        Out o = new Out();
        o.u8(1).u8((s.space << 6) | (s.tier << 5) | s.profile).u32(s.compat).bytes(s.constraint).u8(s.level)
                .u16(0xf000).u8(0xfc).u8(0xfc | (s.chroma & 3)).u8(0xf8 | ((s.lumaBits - 8) & 7))
                .u8(0xf8 | ((s.chromaBits - 8) & 7)).u16(0)
                .u8(((s.subLayers & 7) << 3) | (s.nested ? 4 : 0) | 3);
        List<List<byte[]>> arrays = new ArrayList<>();
        int[] types = {32, 33, 34, 39};
        arrays.add(vps);
        arrays.add(sps);
        arrays.add(pps);
        arrays.add(sei);
        int count = 0;
        for (List<byte[]> a : arrays) if (!a.isEmpty()) count++;
        o.u8(count);
        for (int i = 0; i < arrays.size(); i++) {
            List<byte[]> a = arrays.get(i);
            if (a.isEmpty()) continue;
            o.u8(0x80 | types[i]).u16(a.size());
            for (byte[] n : a) o.u16(n.length).bytes(n);
        }
        return box("hvcC", o.toByteArray());
    }

    /** av1C from the demuxer's or encoder's configuration: an av1C record as it is; null when it is not one. */
    static byte[] av1C(byte[] csd) {
        if (csd == null || csd.length < 4 || (csd[0] & 0xff) != 0x81) return null;
        return box("av1C", csd);
    }

    /** vpcC (version 1) of a VP9 stream: its profile, level, bit depth, 4:2:0, and its colours (2: unknown). */
    static byte[] vpcC(int profile, int level, int bits, int primaries, int transfer, int matrixCoefficients,
                       boolean fullRange) {
        Out o = new Out();
        o.u8(profile).u8(level).u8((bits << 4) | (1 << 1) | (fullRange ? 1 : 0)).u8(primaries).u8(transfer)
                .u8(matrixCoefficients).u16(0);
        return full("vpcC", 1, 0, o.toByteArray());
    }

    /** colr (nclx): primaries, transfer and matrix as ISO/IEC 23091-2 numbers them. */
    static byte[] colr(int primaries, int transfer, int matrixCoefficients, boolean fullRange) {
        return box("colr", new Out().ascii("nclx").u16(primaries).u16(transfer).u16(matrixCoefficients)
                .u8(fullRange ? 0x80 : 0).toByteArray());
    }

    private static byte[] descriptor(int tag, byte[] body) {
        Out o = new Out();
        o.u8(tag);
        int n = body.length;
        o.u8(0x80 | (n >> 21) & 0x7f).u8(0x80 | (n >> 14) & 0x7f).u8(0x80 | (n >> 7) & 0x7f).u8(n & 0x7f);
        return o.bytes(body).toByteArray();
    }

    /** esds of an MPEG-4 audio stream ({@code objectType} 0x40, AAC) with its AudioSpecificConfig, or MP3 (0x6B). */
    static byte[] esds(int objectType, byte[] specific, int bitrate) {
        Out dc = new Out();
        dc.u8(objectType).u8((0x05 << 2) | 1).u24(0).u32(bitrate).u32(bitrate);
        if (specific != null && specific.length > 0) dc.bytes(descriptor(5, specific));
        Out es = new Out();
        es.u16(0).u8(0).bytes(descriptor(4, dc.toByteArray())).bytes(descriptor(6, new byte[]{2}));
        return full("esds", 0, 0, descriptor(3, es.toByteArray()));
    }

    /** dac3 from an AC-3 frame; null when {@code frame} does not start with one. */
    static byte[] dac3(byte[] frame) {
        if (frame == null || frame.length < 8 || (frame[0] & 0xff) != 0x0b || (frame[1] & 0xff) != 0x77) return null;
        try {
            Bits b = new Bits(frame, 4);
            int fscod = (int) b.bits(2), frmsizecod = (int) b.bits(6), bsid = (int) b.bits(5), bsmod = (int) b.bits(3),
                    acmod = (int) b.bits(3);
            if ((acmod & 1) != 0 && acmod != 1) b.bits(2);
            if ((acmod & 4) != 0) b.bits(2);
            if (acmod == 2) b.bits(2);
            int lfe = b.bit();
            long v = ((long) fscod << 22) | ((long) bsid << 17) | ((long) bsmod << 14) | ((long) acmod << 11)
                    | ((long) lfe << 10) | ((long) (frmsizecod >> 1) << 5);
            return box("dac3", new Out().u24((int) v).toByteArray());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** dec3 from an E-AC-3 frame (its first independent substream); null when it does not start with one. */
    static byte[] dec3(byte[] frame, int sampleRate) {
        if (frame == null || frame.length < 8 || (frame[0] & 0xff) != 0x0b || (frame[1] & 0xff) != 0x77) return null;
        try {
            Bits b = new Bits(frame, 2);
            b.bits(2);   // strmtyp
            b.bits(3);   // substreamid
            int frmsiz = (int) b.bits(11);
            int fscod = (int) b.bits(2);
            int blocks = 6;
            if (fscod == 3) {
                b.bits(2);
            } else {
                int[] n = {1, 2, 3, 6};
                blocks = n[(int) b.bits(2)];
            }
            int acmod = (int) b.bits(3), lfe = b.bit(), bsid = (int) b.bits(5);
            long bytes = (frmsiz + 1L) * 2;
            int rate = sampleRate > 0 ? (int) (bytes * 8 * sampleRate / (blocks * 256L) / 1000) : 0;
            Out o = new Out();
            o.u16((rate << 3) | 0);   // data_rate, num_ind_sub - 1 = 0
            o.u8((fscod << 6) | (bsid << 1)).u8((acmod << 1) | lfe).u8(0);
            return box("dec3", o.toByteArray());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** dOps from an OpusHead (Ogg's, little-endian) or null when it is not one. */
    static byte[] dOps(byte[] head) {
        if (head == null || head.length < 19 || !new String(head, 0, 8, StandardCharsets.ISO_8859_1).equals("OpusHead")) {
            return null;
        }
        int channels = head[9] & 0xff;
        int preSkip = (head[10] & 0xff) | (head[11] & 0xff) << 8;
        long rate = (head[12] & 0xffL) | (head[13] & 0xffL) << 8 | (head[14] & 0xffL) << 16 | (head[15] & 0xffL) << 24;
        int gain = (head[16] & 0xff) | (head[17] & 0xff) << 8;
        int family = head[18] & 0xff;
        Out o = new Out();
        o.u8(0).u8(channels).u16(preSkip).u32(rate).u16(gain).u8(family);
        if (family != 0 && head.length >= 21 + channels) o.bytes(java.util.Arrays.copyOfRange(head, 19, 21 + channels));
        return box("dOps", o.toByteArray());
    }

    /** dfLa from a FLAC stream's header ("fLaC" and its STREAMINFO, as a demuxer gives it); null without one. */
    static byte[] dfLa(byte[] head) {
        if (head == null) return null;
        int at = head.length >= 4 && new String(head, 0, 4, StandardCharsets.ISO_8859_1).equals("fLaC") ? 4 : 0;
        if (head.length < at + 4 + 34 || (head[at] & 0x7f) != 0) return null;
        byte[] block = java.util.Arrays.copyOfRange(head, at, at + 4 + 34);
        block[0] = (byte) 0x80;   // the last metadata block here
        return full("dfLa", 0, 0, block);
    }

    /** The ALAC sample entry's box from its magic cookie (24 bytes, or in a box of its own). */
    static byte[] alac(byte[] cookie) {
        if (cookie == null) return null;
        byte[] c = cookie;
        if (c.length >= 12 && new String(c, 4, 4, StandardCharsets.ISO_8859_1).equals("alac")) {
            c = java.util.Arrays.copyOfRange(c, 12, c.length);
        }
        if (c.length < 24) return null;
        return full("alac", 0, 0, java.util.Arrays.copyOf(c, 24));
    }
}
