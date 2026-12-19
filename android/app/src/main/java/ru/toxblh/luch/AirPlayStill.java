// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A photo on an AirPlay device that shows none by link, mirrored as a still picture: the pure parts of luch-linux's
 * {@code luchd/src/airplay/still.rs}, ported byte for byte. A picture in I420 planes, an all-{@code I_PCM} IDR made
 * from it ({@link #pcmIdr}), another {@code idr_pic_id} put into an encoder's IDR ({@link #withIdrPicId}), so that a
 * picture goes as two IDRs that take turns ({@link #pair}, {@link Turns}), and a JPEG's EXIF orientation
 * ({@link #exifOrientation}). Decoding, scaling and encoding are the caller's (MediaCodec here).
 */
final class AirPlayStill {
    private AirPlayStill() {}

    /** A picture in planes: Y ({@code w}x{@code h}), then U and V (each {@code w/2}x{@code h/2}); w and h even. */
    static final class I420 {
        final int w;
        final int h;
        final byte[] data;

        I420(int w, int h, byte[] data) {
            this.w = w;
            this.h = h;
            this.data = data;
        }

        /** One colour all over (a test picture). */
        static I420 filled(int w, int h, int y, int u, int v) {
            int ys = w * h, cs = w * h / 4;
            byte[] data = new byte[ys + 2 * cs];
            Arrays.fill(data, 0, ys, (byte) y);
            Arrays.fill(data, ys, ys + cs, (byte) u);
            Arrays.fill(data, ys + cs, ys + 2 * cs, (byte) v);
            return new I420(w, h, data);
        }

        /** A sample (0..255) of plane 0 (Y), 1 (U) or 2 (V); beyond the picture its last row or column again. */
        int at(int plane, int x, int y) {
            int pw, ph, off;
            if (plane == 0) {
                pw = w;
                ph = h;
                off = 0;
            } else if (plane == 1) {
                pw = w / 2;
                ph = h / 2;
                off = w * h;
            } else {
                pw = w / 2;
                ph = h / 2;
                off = w * h + w * h / 4;
            }
            // Beyond the picture (the macroblocks' padding, cropped away): its last row or column again.
            x = Math.min(x, pw - 1);
            y = Math.min(y, ph - 1);
            return data[off + y * pw + x] & 0xff;
        }
    }

    // ---------- an I_PCM IDR picture ----------

    /** Bits written most significant first. */
    static final class Bits {
        private byte[] out = new byte[64];
        private int len;
        private int acc;
        private int n;

        private void push(int b) {
            if (len == out.length) out = Arrays.copyOf(out, out.length * 2);
            out[len++] = (byte) b;
        }

        void bit(boolean b) {
            acc = (acc << 1 | (b ? 1 : 0)) & 0xff;
            n++;
            if (n == 8) {
                push(acc);
                acc = 0;
                n = 0;
            }
        }

        /** The low {@code bits} bits of {@code v}. */
        void u(long v, int bits) {
            for (int i = bits - 1; i >= 0; i--) bit((v >>> i & 1) == 1);
        }

        /** {@code ue(v)} of an unsigned 32-bit {@code v}. */
        void ue(long v) {
            long x = (v & 0xffffffffL) + 1;
            int len = 64 - Long.numberOfLeadingZeros(x);
            u(0, len - 1);
            for (int i = len - 1; i >= 0; i--) bit((x >>> i & 1) == 1);
        }

        void se(int v) {
            ue(v > 0 ? 2L * v - 1 : -2L * v);
        }

        boolean aligned() {
            return n == 0;
        }

        void alignZero() {
            while (!aligned()) bit(false);
        }

        /** A whole byte as it is (the bits must be byte-aligned). */
        void raw(int b) {
            push(b);
        }

        /** The bytes written so far (whole bytes only). */
        byte[] bytes() {
            return Arrays.copyOf(out, len);
        }

        /** {@code rbsp_trailing_bits}: a one, then zeros to the byte. */
        byte[] trailing() {
            bit(true);
            alignZero();
            return bytes();
        }
    }

    /** A NAL unit with its start code, its payload escaped (00 00 0x becomes 00 00 03 0x). */
    static byte[] nal(int header, byte[] rbsp) {
        byte[] out = new byte[5 + rbsp.length + rbsp.length / 2 + 1];
        int len = 0;
        out[len++] = 0;
        out[len++] = 0;
        out[len++] = 0;
        out[len++] = 1;
        out[len++] = (byte) header;
        int zeros = 0;
        for (byte x : rbsp) {
            int b = x & 0xff;
            if (zeros >= 2 && b <= 3) {
                out[len++] = 3;
                zeros = 0;
            }
            out[len++] = x;
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return Arrays.copyOf(out, len);
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, at, p.length);
            at += p.length;
        }
        return out;
    }

    /**
     * One access unit (Annex B): SPS, PPS and an IDR slice of {@code img} all in {@code I_PCM} macroblocks.
     * Constrained Baseline, level 4.2; {@code idrId} must differ from the previous IDR's.
     */
    static byte[] pcmIdr(I420 img, long idrId) {
        int mbw = (img.w + 15) / 16, mbh = (img.h + 15) / 16;
        Bits sps = new Bits();
        sps.u(66, 8); // profile_idc: Baseline
        sps.u(0xc0, 8); // constraint_set0 and 1: Constrained Baseline
        sps.u(42, 8); // level_idc 4.2
        sps.ue(0); // seq_parameter_set_id
        sps.ue(0); // log2_max_frame_num_minus4
        sps.ue(2); // pic_order_cnt_type: output order is decoding order
        sps.ue(1); // max_num_ref_frames
        sps.bit(false); // gaps_in_frame_num_value_allowed_flag
        sps.ue(mbw - 1);
        sps.ue(mbh - 1);
        sps.bit(true); // frame_mbs_only_flag
        sps.bit(true); // direct_8x8_inference_flag
        int cr = (mbw * 16 - img.w) / 2, cb = (mbh * 16 - img.h) / 2;
        sps.bit(cr > 0 || cb > 0); // frame_cropping_flag (in 2-sample units for 4:2:0)
        if (cr > 0 || cb > 0) {
            sps.ue(0);
            sps.ue(cr);
            sps.ue(0);
            sps.ue(cb);
        }
        sps.bit(false); // vui_parameters_present_flag
        Bits pps = new Bits();
        pps.ue(0); // pic_parameter_set_id
        pps.ue(0); // seq_parameter_set_id
        pps.bit(false); // entropy_coding_mode_flag: CAVLC
        pps.bit(false); // bottom_field_pic_order_in_frame_present_flag
        pps.ue(0); // num_slice_groups_minus1
        pps.ue(0); // num_ref_idx_l0_default_active_minus1
        pps.ue(0); // num_ref_idx_l1_default_active_minus1
        pps.bit(false); // weighted_pred_flag
        pps.u(0, 2); // weighted_bipred_idc
        pps.se(0); // pic_init_qp_minus26
        pps.se(0); // pic_init_qs_minus26
        pps.se(0); // chroma_qp_index_offset
        pps.bit(true); // deblocking_filter_control_present_flag
        pps.bit(false); // constrained_intra_pred_flag
        pps.bit(false); // redundant_pic_cnt_present_flag
        Bits sl = new Bits();
        sl.out = new byte[mbw * mbh * 386 + 64];
        sl.ue(0); // first_mb_in_slice
        sl.ue(7); // slice_type: I, all slices of the picture
        sl.ue(0); // pic_parameter_set_id
        sl.u(0, 4); // frame_num
        sl.ue(idrId); // idr_pic_id
        sl.bit(false); // no_output_of_prior_pics_flag
        sl.bit(false); // long_term_reference_flag
        sl.se(0); // slice_qp_delta
        sl.ue(1); // disable_deblocking_filter_idc: off
        // Sample value 0 was not allowed in I_PCM before H.264's 2005 edition: 1 is as black.
        for (int my = 0; my < mbh; my++) {
            for (int mx = 0; mx < mbw; mx++) {
                sl.ue(25); // mb_type I_PCM
                sl.alignZero(); // pcm_alignment_zero_bit
                for (int y = 0; y < 16; y++) {
                    for (int x = 0; x < 16; x++) {
                        sl.raw(Math.max(1, img.at(0, mx * 16 + x, my * 16 + y)));
                    }
                }
                for (int plane = 1; plane <= 2; plane++) {
                    for (int y = 0; y < 8; y++) {
                        for (int x = 0; x < 8; x++) {
                            sl.raw(Math.max(1, img.at(plane, mx * 8 + x, my * 8 + y)));
                        }
                    }
                }
            }
        }
        return concat(nal(0x67, sps.trailing()), nal(0x68, pps.trailing()), nal(0x65, sl.trailing()));
    }

    // ---------- another idr_pic_id for an encoder's IDR ----------

    /**
     * The NAL units of an Annex B stream (each from its header on), with no start codes and no trailing zeros
     * (luch-linux's {@code screen::nal_units}).
     */
    static List<byte[]> nalUnits(byte[] b) {
        List<Integer> starts = new ArrayList<Integer>();
        int i = 0;
        while (i + 3 <= b.length) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) {
                starts.add(i + 3);
                i += 3;
            } else {
                i++;
            }
        }
        List<byte[]> out = new ArrayList<byte[]>();
        for (int k = 0; k < starts.size(); k++) {
            int s = starts.get(k);
            int e = k + 1 < starts.size() ? starts.get(k + 1) - 3 : b.length;
            // A four-byte start code leaves a zero at the end of the unit before it; trailing zeros are no data either.
            while (e > s && b[e - 1] == 0) e--;
            if (e > s) out.add(Arrays.copyOfRange(b, s, e));
        }
        return out;
    }

    /** A NAL unit's payload with emulation prevention taken out (00 00 03 becomes 00 00). */
    static byte[] unescape(byte[] b) {
        return unescape(b, 0);
    }

    private static byte[] unescape(byte[] b, int from) {
        byte[] out = new byte[Math.max(0, b.length - from)];
        int len = 0;
        int zeros = 0;
        for (int i = from; i < b.length; i++) {
            byte x = b[i];
            if (zeros >= 2 && x == 3) {
                zeros = 0;
                continue;
            }
            out[len++] = x;
            zeros = x == 0 ? zeros + 1 : 0;
        }
        return Arrays.copyOf(out, len);
    }

    /** An exp-Golomb reader; every read is -1 past the end (Rust's None). */
    static final class Read {
        final byte[] b;
        int pos;

        Read(byte[] b, int pos) {
            this.b = b;
            this.pos = pos;
        }

        int bit() {
            int i = pos >>> 3;
            if (i >= b.length) return -1;
            int v = (b[i] & 0xff) >> (7 - (pos & 7)) & 1;
            pos++;
            return v;
        }

        /** {@code n} bits as an unsigned 32-bit number (bits beyond 32 shifted out), or -1. */
        long u(long n) {
            long v = 0;
            for (long k = 0; k < n; k++) {
                int x = bit();
                if (x < 0) return -1;
                v = (v << 1 | x) & 0xffffffffL;
            }
            return v;
        }

        /** {@code ue(v)}, or -1 (past the end, or more than 31 leading zeros). */
        long ue() {
            int zeros = 0;
            while (true) {
                int x = bit();
                if (x < 0) return -1;
                if (x != 0) break;
                zeros++;
                if (zeros > 31) return -1;
            }
            long rest = u(zeros);
            if (rest < 0) return -1;
            return ((1L << zeros) - 1 + rest) & 0xffffffffL;
        }
    }

    /** The bits of {@code ue(v)} for an unsigned 32-bit {@code v}. */
    static int ueLen(long v) {
        long x = (v & 0xffffffffL) + 1;
        return 2 * (63 - Long.numberOfLeadingZeros(x)) + 1;
    }

    /** What of an SPS a slice header needs. */
    static final class SpsFields {
        final long log2FrameNum;
        final boolean separateColourPlane;
        final boolean frameMbsOnly;

        SpsFields(long log2FrameNum, boolean separateColourPlane, boolean frameMbsOnly) {
            this.log2FrameNum = log2FrameNum;
            this.separateColourPlane = separateColourPlane;
            this.frameMbsOnly = frameMbsOnly;
        }
    }

    private static final int[] HIGH_PROFILES = {100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135};

    /**
     * log2_max_frame_num, separate_colour_plane_flag, frame_mbs_only_flag of an SPS ({@code spsRbsp} from its NAL
     * header on, unescaped); null for one with scaling lists (not parsed here) or one cut short.
     */
    static SpsFields spsFields(byte[] spsRbsp) {
        Read r = new Read(spsRbsp, 8);
        long profile = r.u(8);
        if (profile < 0 || r.u(16) < 0 || r.ue() < 0) return null;
        boolean separate = false;
        boolean high = false;
        for (int p : HIGH_PROFILES) high |= p == profile;
        if (high) {
            long chroma = r.ue();
            if (chroma < 0) return null;
            if (chroma == 3) {
                int s = r.bit();
                if (s < 0) return null;
                separate = s == 1;
            }
            if (r.ue() < 0 || r.ue() < 0 || r.bit() < 0) return null;
            int scaling = r.bit();
            if (scaling != 0) return null;
        }
        long log2FrameNumMinus4 = r.ue();
        if (log2FrameNumMinus4 < 0) return null;
        long pocType = r.ue();
        if (pocType < 0) return null;
        if (pocType == 0) {
            if (r.ue() < 0) return null;
        } else if (pocType == 1) {
            if (r.bit() < 0 || r.ue() < 0 || r.ue() < 0) return null;
            long cycle = r.ue();
            if (cycle < 0) return null;
            for (long k = 0; k < cycle; k++) {
                if (r.ue() < 0) return null;
            }
        }
        if (r.ue() < 0 || r.bit() < 0 || r.ue() < 0 || r.ue() < 0) return null;
        int frameMbsOnly = r.bit();
        if (frameMbsOnly < 0) return null;
        return new SpsFields(log2FrameNumMinus4 + 4, separate, frameMbsOnly == 1);
    }

    private static byte[] firstOfType(List<byte[]> units, int type) {
        for (byte[] u : units) {
            if ((u[0] & 0x1f) == type) return u;
        }
        return null;
    }

    /** The {@code idr_pic_id} of {@code au}'s first IDR slice, or -1 when it is not one read here. */
    static long idrPicId(byte[] au) {
        List<byte[]> units = nalUnits(au);
        byte[] sps = firstOfType(units, 7);
        if (sps == null) return -1;
        SpsFields fields = spsFields(unescape(sps));
        if (fields == null) return -1;
        byte[] slice = firstOfType(units, 5);
        if (slice == null) return -1;
        long[] id = idBits(unescape(slice, 1), fields);
        return id == null ? -1 : id[2];
    }

    /** Where a slice header's {@code idr_pic_id} is (its first bit, the bit after it) and what it is; or null. */
    private static long[] idBits(byte[] rbsp, SpsFields f) {
        Read r = new Read(rbsp, 0);
        if (r.ue() < 0 || r.ue() < 0 || r.ue() < 0) return null;
        if (f.separateColourPlane && r.u(2) < 0) return null;
        if (r.u(f.log2FrameNum) < 0) return null;
        if (!f.frameMbsOnly) {
            int field = r.bit();
            if (field < 0) return null;
            if (field == 1 && r.bit() < 0) return null;
        }
        int at = r.pos;
        long id = r.ue();
        if (id < 0) return null;
        return new long[] {at, r.pos, id};
    }

    /** An access unit with its IDR slices given another {@code idr_pic_id}, and the id they had. */
    static final class Renumbered {
        final byte[] au;
        final long was;

        Renumbered(byte[] au, long was) {
            this.au = au;
            this.was = was;
        }
    }

    /**
     * {@code au} (Annex B: SPS, PPS, IDR slices) with every IDR slice's {@code idr_pic_id} made {@code id}; and the
     * id it had. Only an id whose code is as long as the old one's or a whole number of bytes longer (0 becomes 15:
     * 1 bit, then 9) is put in, so the rest of the slice keeps its place within the byte (CABAC's data is
     * byte-aligned) and nothing else moves. Null when the stream is not one read here.
     */
    static Renumbered withIdrPicId(byte[] au, long id) {
        List<byte[]> units = nalUnits(au);
        byte[] sps = firstOfType(units, 7);
        if (sps == null) return null;
        SpsFields fields = spsFields(unescape(sps));
        if (fields == null) return null;
        List<byte[]> parts = new ArrayList<byte[]>();
        byte[] startCode = {0, 0, 0, 1};
        long old = -1;
        for (byte[] u : units) {
            if ((u[0] & 0x1f) != 5) {
                parts.add(startCode);
                parts.add(u);
                continue;
            }
            byte[] rbsp = unescape(u, 1);
            long[] bits = idBits(rbsp, fields);
            if (bits == null) return null;
            int at = (int) bits[0], end = (int) bits[1];
            long was = bits[2];
            if ((old >= 0 && old != was) || Math.floorMod(ueLen(id) - (end - at), 8) != 0) return null;
            old = was;
            Bits w = new Bits();
            w.out = new byte[rbsp.length + 8];
            Read rd = new Read(rbsp, 0);
            for (int k = 0; k < at; k++) {
                int b = rd.bit();
                if (b < 0) return null;
                w.bit(b == 1);
            }
            w.ue(id);
            rd.pos = end;
            int b;
            while ((b = rd.bit()) >= 0) w.bit(b == 1);
            // The old rbsp ended on a byte; the new one is whole bytes longer.
            if (!w.aligned()) return null;
            parts.add(nal(u[0] & 0xff, w.bytes()));
        }
        if (old < 0) return null;
        return new Renumbered(concat(parts.toArray(new byte[0][])), old);
    }

    /** An {@code idr_pic_id} other than {@code old} that {@link #withIdrPicId} can put in its place. */
    static long otherIdrPicId(long old) {
        for (long v = 0; ; v++) {
            if (v != old && Math.floorMod(ueLen(v) - ueLen(old), 8) == 0) return v;
        }
    }

    // ---------- the two IDRs of a picture ----------

    /**
     * An encoder's IDR access unit (Annex B, SPS and PPS in it) as two with different {@code idr_pic_id}s: the
     * encoder's, and the same with another id (encoders give every IDR the same one). Null when it is not one read
     * here (then {@link #pcmPair} still makes one).
     */
    static byte[][] pair(byte[] idrAnnexB) {
        long old = idrPicId(idrAnnexB);
        if (old < 0) return null;
        Renumbered b = withIdrPicId(idrAnnexB, otherIdrPicId(old));
        if (b == null) return null;
        return new byte[][] {idrAnnexB, b.au};
    }

    /** {@code img} as two I_PCM IDRs, ids 0 and 1: no encoder needed, but too large for some receivers. */
    static byte[][] pcmPair(I420 img) {
        return new byte[][] {pcmIdr(img, 0), pcmIdr(img, 1)};
    }

    /**
     * Which of a picture's two IDRs goes next: they take turns, also across pictures (every pair has the same two
     * ids, so the one after the other always differs from the one sent before). The first sent is the second of
     * the pair, as luchd's {@code resend}.
     */
    static final class Turns {
        private byte[][] pair;
        private int idr;

        Turns(byte[][] pair) {
            this.pair = pair;
        }

        /** Another picture, its turns going on from the last one's. */
        synchronized void show(byte[][] pair) {
            this.pair = pair;
        }

        /** The IDR to send now. */
        synchronized byte[] next() {
            idr = 1 - idr;
            return pair[idr];
        }
    }

    // ---------- the photo upright ----------

    /** The EXIF orientation of a JPEG (1 upright .. 8), 1 when it says none. */
    static int exifOrientation(byte[] jpeg) {
        int i = 2;
        if (jpeg.length < 2 || (jpeg[0] & 0xff) != 0xff || (jpeg[1] & 0xff) != 0xd8) return 1;
        while (i + 4 <= jpeg.length && (jpeg[i] & 0xff) == 0xff) {
            int marker = jpeg[i + 1] & 0xff;
            int len = (jpeg[i + 2] & 0xff) << 8 | (jpeg[i + 3] & 0xff);
            if (marker == 0xda || len < 2) break;
            int from = Math.min(i + 4, jpeg.length), to = Math.min(i + 2 + len, jpeg.length);
            byte[] seg = Arrays.copyOfRange(jpeg, from, to);
            if (marker == 0xe1
                    && seg.length >= 6
                    && seg[0] == 'E'
                    && seg[1] == 'x'
                    && seg[2] == 'i'
                    && seg[3] == 'f'
                    && seg[4] == 0
                    && seg[5] == 0) {
                int o = tiffOrientation(Arrays.copyOfRange(seg, 6, seg.length));
                return o < 0 ? 1 : o;
            }
            i += 2 + len;
        }
        return 1;
    }

    /** The Orientation (0x0112) of a TIFF's first IFD, 1..8; -1 when it has none. */
    static int tiffOrientation(byte[] t) {
        if (t.length < 2) return -1;
        boolean le;
        if (t[0] == 'I' && t[1] == 'I') le = true;
        else if (t[0] == 'M' && t[1] == 'M') le = false;
        else return -1;
        long ifd = u32At(t, 4, le);
        if (ifd < 0) return -1;
        int count = u16At(t, ifd, le);
        if (count < 0) return -1;
        for (int k = 0; k < count; k++) {
            long e = ifd + 2 + 12L * k;
            int tag = u16At(t, e, le);
            if (tag < 0) return -1;
            if (tag == 0x0112) {
                int v = u16At(t, e + 8, le);
                if (v < 0) return -1;
                v &= 0xff; // Rust's `v as u8`
                return v >= 1 && v <= 8 ? v : -1;
            }
        }
        return -1;
    }

    private static int u16At(byte[] t, long o, boolean le) {
        if (o < 0 || o + 2 > t.length) return -1;
        int a = t[(int) o] & 0xff, b = t[(int) o + 1] & 0xff;
        return le ? b << 8 | a : a << 8 | b;
    }

    private static long u32At(byte[] t, long o, boolean le) {
        if (o < 0 || o + 4 > t.length) return -1;
        long a = t[(int) o] & 0xff, b = t[(int) o + 1] & 0xff, c = t[(int) o + 2] & 0xff, d = t[(int) o + 3] & 0xff;
        return le ? d << 24 | c << 16 | b << 8 | a : a << 24 | b << 16 | c << 8 | d;
    }
}
