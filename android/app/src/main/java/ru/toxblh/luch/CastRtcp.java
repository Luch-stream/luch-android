// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.List;

/**
 * Cast Streaming's RTCP (luchd's cast_stream/rtcp.rs; Open Screen's {@code rtp_defines.h},
 * {@code compound_rtcp_parser.cc}). The sender sends Sender Reports, which tie RTP timestamps to its clock (the
 * receiver plays a frame at that time plus the playout delay); the receiver answers with compound packets: a Receiver
 * Report whose block says which of our reports it saw last and how long it held it (the round trip), Cast feedback
 * (the checkpoint: every frame up to it is complete; NACKs of packets or whole frames still missing; CST2 ACKs of
 * later frames; its playout delay) and Picture Loss Indications. Frame ids travel as their low 8 bits; {@link #expand}
 * brings them back next to the ids the sender knows. Plain Java.
 */
final class CastRtcp {
    private static final int VERSION_2 = 0x80, SENDER_REPORT = 200, RECEIVER_REPORT = 201, PAYLOAD_SPECIFIC = 206,
            PICTURE_LOSS = 1, FEEDBACK = 15;
    private static final byte[] CAST = {'C', 'A', 'S', 'T'}, CST2 = {'C', 'S', 'T', '2'};
    /** A NACK's packet id for "every packet of this frame". */
    static final int ALL_PACKETS = 0xffff;
    private static final long NTP_UNIX_OFFSET = 2_208_988_800L;

    private CastRtcp() {
    }

    /** A wall-clock time (µs since 1970) as a 64-bit NTP timestamp. */
    static long ntp(long unixMicros) {
        long secs = unixMicros / 1_000_000, us = unixMicros % 1_000_000;
        return (secs + NTP_UNIX_OFFSET) << 32 | (us * 1000L << 32) / 1_000_000_000L;
    }

    /** The middle 32 bits of an NTP timestamp: how a Receiver Report names the Sender Report it saw last. */
    static int reportId(long ntp) {
        return (int) (ntp >>> 16);
    }

    /** A Sender Report without report blocks. */
    static byte[] senderReport(int ssrc, long ntp, int rtpTimestamp, int packets, int octets) {
        byte[] b = new byte[28];
        b[0] = (byte) VERSION_2;
        b[1] = (byte) SENDER_REPORT;
        CastRtp.be16(b, 2, 6);   // length in words, minus one
        CastRtp.be32(b, 4, ssrc);
        CastRtp.be32(b, 8, (int) (ntp >>> 32));
        CastRtp.be32(b, 12, (int) ntp);
        CastRtp.be32(b, 16, rtpTimestamp);
        CastRtp.be32(b, 20, packets);
        CastRtp.be32(b, 24, octets);
        return b;
    }

    /**
     * A NACK: packet {@code packet} of frame {@code frame} (low 8 bits) is missing, and so is {@code packet + 1 + n}
     * for each bit {@code n} of {@code more}; {@code packet} ALL_PACKETS means the whole frame.
     */
    static final class Nack {
        final int frame, packet, more;

        Nack(int frame, int packet, int more) {
            this.frame = frame & 0xff;
            this.packet = packet & 0xffff;
            this.more = more & 0xff;
        }

        /** The packet ids it names, in a frame whose last packet id is {@code last}. */
        List<Integer> packets(int last) {
            List<Integer> out = new ArrayList<>();
            if (packet == ALL_PACKETS) {
                for (int p = 0; p <= last; p++) out.add(p);
                return out;
            }
            if (packet <= last) out.add(packet);
            for (int n = 0; n < 8; n++) {
                if ((more & 1 << n) != 0 && packet + 1 + n <= last) out.add(packet + 1 + n);
            }
            return out;
        }
    }

    /** One part of a compound packet the sender uses. */
    static final class Item {
        static final int REPORT = 0, PICTURE_LOSS = 1, FEEDBACK = 2;
        final int kind;
        /** The stream it is about: a report's {@code to}, a PLI's or feedback's {@code sender}. */
        final int ssrc;
        /** A report's: our report it saw last and how long ago (1/65536 s). */
        int lastReport, since;
        /** Feedback's: the checkpoint's low bits, its playout delay, NACKs, and ACKs as offsets from it (2 and up). */
        int checkpoint, delayMs;
        final List<Nack> nacks = new ArrayList<>();
        final List<Integer> acks = new ArrayList<>();

        Item(int kind, int ssrc) {
            this.kind = kind;
            this.ssrc = ssrc;
        }
    }

    /** What a compound packet says; parts we do not use (extended reports, receiver logs) and broken ones are skipped. */
    static List<Item> parse(byte[] b, int n) {
        List<Item> out = new ArrayList<>();
        int at = 0;
        while (n - at >= 4 && (b[at] & 0xc0) == VERSION_2) {
            int size = (CastRtp.u16(b, at + 2) + 1) * 4;
            if (at + size > n) break;
            int p = at, type = b[p + 1] & 0xff, count = b[p] & 0x1f;
            at += size;
            if (type == RECEIVER_REPORT && count >= 1) {
                if (size >= 32) {
                    Item i = new Item(Item.REPORT, CastRtp.be32(b, p + 8));
                    i.lastReport = CastRtp.be32(b, p + 24);
                    i.since = CastRtp.be32(b, p + 28);
                    out.add(i);
                }
            } else if (type == PAYLOAD_SPECIFIC && count == PICTURE_LOSS) {
                if (size >= 12) out.add(new Item(Item.PICTURE_LOSS, CastRtp.be32(b, p + 8)));
            } else if (type == PAYLOAD_SPECIFIC && count == FEEDBACK && size >= 20 && same(b, p + 12, CAST)) {
                Item i = new Item(Item.FEEDBACK, CastRtp.be32(b, p + 8));
                i.checkpoint = b[p + 16] & 0xff;
                i.delayMs = CastRtp.u16(b, p + 18);
                int nacks = b[p + 17] & 0xff, x = p + 20, end = p + size;
                for (int k = 0; k < nacks && x + 4 <= end; k++, x += 4) {
                    i.nacks.add(new Nack(b[x], CastRtp.u16(b, x + 1), b[x + 3]));
                }
                if (x + 4 <= end && same(b, x, CST2)) {
                    int bytes = x + 5 < end ? b[x + 5] & 0xff : 0;
                    for (int k = 0; k < bytes && x + 6 + k < end; k++) {
                        int byt = b[x + 6 + k] & 0xff;
                        for (int bit = 0; bit < 8; bit++) if ((byt & 1 << bit) != 0) i.acks.add(2 + k * 8 + bit);
                    }
                }
                out.add(i);
            }
        }
        return out;
    }

    private static boolean same(byte[] b, int at, byte[] tag) {
        for (int i = 0; i < 4; i++) if (b[at + i] != tag[i]) return false;
        return true;
    }

    /** The full frame id with low bits {@code low} that is {@code newest} or the closest before it. */
    static long expand(int low, long newest) {
        return newest - (((int) newest - low) & 0xff);
    }

    /** The full frame id with low bits {@code low} that comes after {@code checkpoint}, within 255; -1 for none. */
    static long after(int low, long checkpoint) {
        int n = (low - (int) checkpoint) & 0xff;
        return n == 0 ? -1 : checkpoint + n;
    }

    /** The round trip (µs) from a report sent at {@code sentUs} that the receiver held {@code since} before {@code nowUs}. */
    static long roundTripUs(long sentUs, long nowUs, int since) {
        long held = (since & 0xffffffffL) * 1_000_000L / 65_536;
        return Math.max(75, Math.max(0, nowUs - sentUs) - held);
    }

    // ---------- the receiver's side, for the fake receiver ----------

    /** Cast feedback from {@code receiver} to stream {@code sender}, with ACKs of frames checkpoint + each of {@code acks}. */
    static byte[] feedback(int receiver, int sender, int checkpoint, int delayMs, List<Nack> nacks, List<Integer> acks) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        o.write(VERSION_2 | FEEDBACK);
        o.write(PAYLOAD_SPECIFIC);
        o.write(0);
        o.write(0);
        int32(o, receiver);
        int32(o, sender);
        o.write(CAST, 0, 4);
        o.write(checkpoint);
        o.write(nacks.size());
        o.write(delayMs >>> 8);
        o.write(delayMs);
        for (Nack n : nacks) {
            o.write(n.frame);
            o.write(n.packet >>> 8);
            o.write(n.packet);
            o.write(n.more);
        }
        int max = 0;
        for (int a : acks) max = Math.max(max, a);
        if (max >= 2) {
            // Bit n is frame checkpoint + 2 + n; 2 bytes, then 4 at a time: the packet stays a whole number of words.
            int len = Math.max(2, (max - 2) / 8 + 1);
            while (len > 2 && (len - 2) % 4 != 0) len++;
            byte[] bits = new byte[len];
            for (int a : acks) bits[(a - 2) / 8] |= (byte) (1 << ((a - 2) % 8));
            o.write(CST2, 0, 4);
            o.write(0);
            o.write(len);
            o.write(bits, 0, len);
        }
        byte[] b = o.toByteArray();
        CastRtp.be16(b, 2, b.length / 4 - 1);
        return b;
    }

    static byte[] pictureLoss(int receiver, int sender) {
        byte[] b = {(byte) (VERSION_2 | PICTURE_LOSS), (byte) PAYLOAD_SPECIFIC, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0};
        CastRtp.be32(b, 4, receiver);
        CastRtp.be32(b, 8, sender);
        return b;
    }

    /** A Receiver Report with one block: {@code lastReport} seen {@code since} (1/65536 s) ago. */
    static byte[] receiverReport(int receiver, int to, int lastReport, int since) {
        byte[] b = new byte[32];
        b[0] = (byte) (VERSION_2 | 1);
        b[1] = (byte) RECEIVER_REPORT;
        CastRtp.be16(b, 2, 7);
        CastRtp.be32(b, 4, receiver);
        CastRtp.be32(b, 8, to);
        CastRtp.be32(b, 24, lastReport);
        CastRtp.be32(b, 28, since);
        return b;
    }

    /** A Sender Report's SSRC, NTP time and RTP timestamp, for the fake receiver; null for anything else. */
    static long[] parseSenderReport(byte[] b, int n) {
        if (n < 28 || (b[0] & 0xc0) != VERSION_2 || (b[1] & 0xff) != SENDER_REPORT) return null;
        long ntp = (CastRtp.be32(b, 8) & 0xffffffffL) << 32 | CastRtp.be32(b, 12) & 0xffffffffL;
        return new long[]{CastRtp.be32(b, 4) & 0xffffffffL, ntp, CastRtp.be32(b, 16) & 0xffffffffL};
    }

    private static void int32(java.io.ByteArrayOutputStream o, int v) {
        o.write(v >>> 24);
        o.write(v >>> 16);
        o.write(v >>> 8);
        o.write(v);
    }
}
