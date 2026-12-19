// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.Arrays;

/**
 * MPEG-2 transport stream as a Wi-Fi Display sink wants it (WFD Technical Specification v2.1, Appendix D; H.222.0),
 * and its RTP packets (RFC 2250, payload type 33): luchd's wfd/ts.rs, byte for byte (MpegTsTest against vectors made
 * by luchd's own code). DLNA's live screen (DlnaScreen) is muxed the same way, with AAC for its sound.
 *
 * The layout is AOSP's (frameworks/av/media/libstagefright/wifi-display, TSPacketizer), which every sink is tested
 * against: PMT on 0x0100, the PCR on a PID of its own (0x1000), video on 0x1011, audio on 0x1100, the PSI at version
 * 1 (sinks built on AOSP's player keep a black screen on a version 0 they think they have already seen). One PES per
 * access unit, each with an access unit delimiter in front (H.222.0 2.14). Plain Java.
 */
final class MpegTs {
    static final int TS = 188;
    static final int PAT_PID = 0x0000, PMT_PID = 0x0100, PCR_PID = 0x1000, VIDEO_PID = 0x1011, AUDIO_PID = 0x1100,
            NULL_PID = 0x1fff;
    static final int PSI_VERSION = 1;
    /** Stream types: H.264, H.265, LPCM as WFD has it (0x83, not Blu-ray's 0x80), AAC in ADTS. */
    static final int ST_H264 = 0x1b, ST_H265 = 0x24, ST_LPCM = 0x83, ST_AAC_ADTS = 0x0f;
    /** 10 ms of LPCM, the unit of one audio PES: 480 stereo frames of 16 bits. */
    static final int LPCM_SAMPLES = 480, LPCM_BYTES = LPCM_SAMPLES * 4;
    /** The WFD profile bits: Constrained Baseline, Constrained High (for H.265 bit 0 is Main). */
    static final int CBP = 1, CHP = 2;
    /** TS packets per RTP packet: 7 x 188 = 1316 bytes, under any Wi-Fi MTU; RTP's payload type of MPEG-2 TS. */
    static final int TS_PER_RTP = 7, PT_MP2T = 33;

    private static final int SYNC = 0x47, PUSI = 0x40, AFC_PAYLOAD = 0x10, AFC_ADAPT = 0x20, AFC_BOTH = 0x30;

    private MpegTs() {
    }

    /** A growable run of bytes, written into without a copy per TS packet. */
    static final class Out {
        byte[] b = new byte[64 * 1024];
        int n;

        /** Room for {@code len} more bytes, filled with 0xff; where they start. */
        int grow(int len) {
            if (n + len > b.length) b = Arrays.copyOf(b, Math.max(b.length * 2, n + len));
            int at = n;
            Arrays.fill(b, at, at + len, (byte) 0xff);
            n += len;
            return at;
        }

        void put(byte[] src, int off, int len) {
            if (n + len > b.length) b = Arrays.copyOf(b, Math.max(b.length * 2, n + len));
            System.arraycopy(src, off, b, n, len);
            n += len;
        }

        void put(int... v) {
            for (int x : v) {
                if (n + 1 > b.length) b = Arrays.copyOf(b, b.length * 2);
                b[n++] = (byte) x;
            }
        }

        byte[] bytes() {
            return Arrays.copyOf(b, n);
        }

        void clear() {
            n = 0;
        }
    }

    /** MPEG-2's CRC-32 (polynomial 0x04C11DB7, not reflected, no final XOR) of a PSI section. */
    static int crc32(byte[] d, int off, int len) {
        int crc = 0xffffffff;
        for (int i = off; i < off + len; i++) {
            crc ^= (d[i] & 0xff) << 24;
            for (int k = 0; k < 8; k++) crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04c11db7 : crc << 1;
        }
        return crc;
    }

    /** A PTS in the 5 bytes of a PES header ('0010' prefix, marker bits). */
    static byte[] ptsBytes(long pts) {
        long p = pts & ((1L << 33) - 1);
        return new byte[] {(byte) (0x21 | ((p >> 29) & 0x0e)), (byte) (p >> 22), (byte) (0x01 | ((p >> 14) & 0xfe)),
                (byte) (p >> 7), (byte) (0x01 | ((p << 1) & 0xfe))};
    }

    /** A PCR (27 MHz) in the 6 bytes of an adaptation field: 33-bit base at 90 kHz, 6 reserved bits, 9-bit extension. */
    static byte[] pcrBytes(long pcr27) {
        long base = (pcr27 / 300) & ((1L << 33) - 1);
        int ext = (int) (pcr27 % 300);
        return new byte[] {(byte) (base >> 25), (byte) (base >> 17), (byte) (base >> 9), (byte) (base >> 1),
                (byte) (((base & 1) << 7) | 0x7e | (ext >> 8)), (byte) ext};
    }

    private static final byte[] AUD_264 = {0, 0, 0, 1, 0x09, (byte) 0xf0}, AUD_265 = {0, 0, 0, 1, 0x46, 0x01, 0x50},
            NONE = new byte[0];

    /** An access unit delimiter, when the encoder put none in front: H.264 type 9 or H.265 type 35. */
    static byte[] aud(boolean hevc, byte[] au, int off, int len) {
        int i = off;
        while (i < off + len && au[i] == 0) i++;
        Integer h = null;
        if (i - off >= 2 && i < off + len && au[i] == 1 && i + 1 < off + len) h = au[i + 1] & 0xff;
        if (h != null && !hevc && (h & 0x1f) == 9) return NONE;
        if (h != null && hevc && ((h >> 1) & 0x3f) == 35) return NONE;
        return hevc ? AUD_265 : AUD_264;
    }

    /** Continuity counters and the stream's description; one per session, so the counters never start over. */
    static final class Mux {
        final boolean hevc;
        final int profile, level;
        /** LPCM on the audio PID; AAC (ADTS) there instead; neither. */
        final boolean lpcm, aac;
        private int ccPat, ccPmt, ccVideo, ccAudio;

        Mux(boolean hevc, int profile, int level, boolean lpcm, boolean aac) {
            this.hevc = hevc;
            this.profile = profile;
            this.level = level;
            this.lpcm = lpcm && !aac;
            this.aac = aac;
        }

        private static int next(int[] cc) {
            int c = cc[0];
            cc[0] = (c + 1) & 0x0f;
            return c;
        }

        /** One PSI section in its own packet. */
        private static void section(int[] cc, int pid, byte[] section, Out out) {
            int p = out.grow(TS);
            byte[] b = out.b;
            b[p] = SYNC;
            b[p + 1] = (byte) (PUSI | (pid >> 8));
            b[p + 2] = (byte) pid;
            b[p + 3] = (byte) (AFC_PAYLOAD | next(cc));
            b[p + 4] = 0;   // pointer_field
            System.arraycopy(section, 0, b, p + 5, section.length);
        }

        /** {@code tableId}, the syntax bits and length, {@code id}, the version, then {@code body}, then the CRC. */
        private static byte[] psi(int tableId, int id, byte[] body) {
            int len = 5 + body.length + 4;
            byte[] s = new byte[8 + body.length + 4];
            s[0] = (byte) tableId;
            s[1] = (byte) (0xb0 | (len >> 8));
            s[2] = (byte) len;
            s[3] = (byte) (id >> 8);
            s[4] = (byte) id;
            s[5] = (byte) (0xc1 | (PSI_VERSION << 1));
            System.arraycopy(body, 0, s, 8, body.length);
            int crc = crc32(s, 0, 8 + body.length);
            int at = 8 + body.length;
            s[at] = (byte) (crc >>> 24);
            s[at + 1] = (byte) (crc >>> 16);
            s[at + 2] = (byte) (crc >>> 8);
            s[at + 3] = (byte) crc;
            return s;
        }

        private static void es(Out body, int streamType, int pid, int... desc) {
            body.put(streamType, 0xe0 | (pid >> 8), pid & 0xff, 0xf0 | (desc.length >> 8), desc.length & 0xff);
            body.put(desc);
        }

        /** PAT and PMT, the first thing a sink looks for and then at least every 100 ms (D.4.2). */
        void tables(Out out) {
            int[] cc = {ccPat};
            section(cc, PAT_PID, psi(0x00, 1, new byte[] {0x00, 0x01, (byte) (0xe0 | (PMT_PID >> 8)), (byte) PMT_PID}), out);
            ccPat = cc[0];
            Out body = new Out();
            body.put(0xe0 | (PCR_PID >> 8), PCR_PID & 0xff, 0xf0, 0x00);
            if (!hevc) {
                // the AVC video descriptor and the AVC timing and HRD descriptor that D.4.3 makes mandatory
                boolean cbp = profile == CBP;
                es(body, ST_H264, VIDEO_PID, 0x28, 4, cbp ? 66 : 100, cbp ? 0xc0 : 0x0c, level, 0x3f, 0x2a, 2, 0x7e, 0x1f);
            } else {
                es(body, ST_H265, VIDEO_PID);
            }
            // the LPCM audio descriptor: 48 kHz, 16 bits, no emphasis; stereo
            if (lpcm) es(body, ST_LPCM, AUDIO_PID, 0x83, 2, (2 << 5) | (3 << 1), (1 << 5) | 0x0f);
            if (aac) es(body, ST_AAC_ADTS, AUDIO_PID);
            cc[0] = ccPmt;
            section(cc, PMT_PID, psi(0x02, 1, body.bytes()), out);
            ccPmt = cc[0];
        }

        /** A PCR alone on its PID: an adaptation field that fills the packet (no payload: the counter stays). */
        void pcr(long pcr27, Out out) {
            int p = out.grow(TS);
            byte[] b = out.b;
            b[p] = SYNC;
            b[p + 1] = (byte) (PCR_PID >> 8);
            b[p + 2] = (byte) PCR_PID;
            b[p + 3] = AFC_ADAPT;
            b[p + 4] = (byte) (TS - 5);
            b[p + 5] = 0x10;   // PCR_flag
            System.arraycopy(pcrBytes(pcr27), 0, b, p + 6, 6);
        }

        /** One access unit as one PES (D.4.1), PTS only (no B-frames, so no DTS). */
        void video(byte[] au, int off, int len, long pts90, Out out) {
            byte[] d = aud(hevc, au, off, len);
            byte[] pes = new byte[14 + d.length + len];
            // PES_packet_length 0: unbounded, as video in a transport stream may be
            byte[] head = {0, 0, 1, (byte) 0xe0, 0, 0, (byte) 0x84, (byte) 0x80, 5};
            System.arraycopy(head, 0, pes, 0, 9);
            System.arraycopy(ptsBytes(pts90), 0, pes, 9, 5);
            System.arraycopy(d, 0, pes, 14, d.length);
            System.arraycopy(au, off, pes, 14 + d.length, len);
            int[] cc = {ccVideo};
            packetize(cc, VIDEO_PID, pes, out);
            ccVideo = cc[0];
        }

        /**
         * 10 ms of 48 kHz stereo LPCM ({@link #LPCM_BYTES}, 16-bit big-endian) as one PES on private_stream_1, with
         * WFD's 4-byte LPCM header (Table 106: sub_stream_id 0xA0, 6 frame headers, 16 bit / 48 kHz / stereo).
         */
        void lpcm(byte[] pcmBe, int off, int len, long pts90, Out out) {
            int l = 3 + 5 + 2 + 4 + len;
            byte[] pes = new byte[6 + l];
            byte[] head = {0, 0, 1, (byte) 0xbd, (byte) (l >> 8), (byte) l, (byte) 0x81, (byte) 0x80, 7};
            System.arraycopy(head, 0, pes, 0, 9);
            System.arraycopy(ptsBytes(pts90), 0, pes, 9, 5);
            pes[14] = (byte) 0xff;   // stuffing, as AOSP sends it
            pes[15] = (byte) 0xff;
            pes[16] = (byte) 0xa0;
            pes[17] = 0x06;
            pes[18] = 0x00;
            pes[19] = (2 << 3) | 1;
            System.arraycopy(pcmBe, off, pes, 20, len);
            int[] cc = {ccAudio};
            packetize(cc, AUDIO_PID, pes, out);
            ccAudio = cc[0];
        }

        /** One ADTS frame (its 7-byte header and one AAC-LC frame) as one PES on audio stream 0xC0. */
        void aac(byte[] adts, int off, int len, long pts90, Out out) {
            int l = 3 + 5 + len;
            byte[] pes = new byte[6 + l];
            byte[] head = {0, 0, 1, (byte) 0xc0, (byte) (l >> 8), (byte) l, (byte) 0x84, (byte) 0x80, 5};
            System.arraycopy(head, 0, pes, 0, 9);
            System.arraycopy(ptsBytes(pts90), 0, pes, 9, 5);
            System.arraycopy(adts, off, pes, 14, len);
            int[] cc = {ccAudio};
            packetize(cc, AUDIO_PID, pes, out);
            ccAudio = cc[0];
        }

        /** {@code n} null packets, to keep the stream's rate up on a still screen. */
        static void nulls(int n, Out out) {
            for (int i = 0; i < n; i++) {
                int p = out.grow(TS);
                out.b[p] = SYNC;
                out.b[p + 1] = (byte) (NULL_PID >> 8);
                out.b[p + 2] = (byte) NULL_PID;
                out.b[p + 3] = AFC_PAYLOAD;
            }
        }

        /** A PES over TS packets: the first with payload_unit_start, the last filled up with adaptation-field stuffing. */
        private static void packetize(int[] cc, int pid, byte[] pes, Out out) {
            int at0 = 0;
            boolean first = true;
            while (at0 < pes.length) {
                int p = out.grow(TS);
                byte[] b = out.b;
                b[p] = SYNC;
                b[p + 1] = (byte) ((first ? PUSI : 0) | (pid >> 8));
                b[p + 2] = (byte) pid;
                first = false;
                int room = TS - 4;
                int take = Math.min(pes.length - at0, room);
                int at;
                if (take < room) {
                    int af = room - take - 1;   // stuffing: an adaptation field of the missing bytes
                    b[p + 3] = (byte) (AFC_BOTH | next(cc));
                    b[p + 4] = (byte) af;
                    if (af > 0) b[p + 5] = 0;   // no flags; the rest is 0xff already
                    at = 5 + af;
                } else {
                    b[p + 3] = (byte) (AFC_PAYLOAD | next(cc));
                    at = 4;
                }
                System.arraycopy(pes, at0, b, p + at, take);
                at0 += take;
            }
        }
    }

    /** The RTP header of one session: its SSRC and sequence live as long as the session. */
    static final class Rtp {
        final int ssrc;
        int seq;

        Rtp(int ssrc, int seq) {
            this.ssrc = ssrc;
            this.seq = seq & 0xffff;
        }

        /** Where each RTP packet goes. */
        interface Send {
            void send(byte[] packet, int len);
        }

        /** The RTP packets of {@code ts} (whole TS packets), each up to 7 of them, stamped with {@code ts90}. */
        void packets(byte[] ts, int off, int len, int ts90, Send to) {
            byte[] p = new byte[12 + TS * TS_PER_RTP];
            for (int at = off; at < off + len; at += TS * TS_PER_RTP) {
                int n = Math.min(TS * TS_PER_RTP, off + len - at);
                p[0] = (byte) 0x80;
                p[1] = PT_MP2T;
                p[2] = (byte) (seq >> 8);
                p[3] = (byte) seq;
                p[4] = (byte) (ts90 >>> 24);
                p[5] = (byte) (ts90 >>> 16);
                p[6] = (byte) (ts90 >>> 8);
                p[7] = (byte) ts90;
                p[8] = (byte) (ssrc >>> 24);
                p[9] = (byte) (ssrc >>> 16);
                p[10] = (byte) (ssrc >>> 8);
                p[11] = (byte) ssrc;
                System.arraycopy(ts, at, p, 12, n);
                seq = (seq + 1) & 0xffff;
                to.send(p, 12 + n);
            }
        }
    }
}
