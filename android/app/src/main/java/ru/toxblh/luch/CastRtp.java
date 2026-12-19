// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * Cast Streaming's RTP (luchd's cast_stream/rtp.rs; Open Screen's {@code rtp_defines.h}, {@code RtpPacketizer}): an
 * encrypted frame is cut into packets, each with the RTP header (version 2, the marker on the last packet, payload
 * type, sequence number, timestamp, SSRC) and Cast's own header: key frame and "reference frame id follows" bits, the
 * extension count, the frame id's low 8 bits, the packet id, the last packet id and the referenced frame's low 8
 * bits. The first packet of a frame may carry the adaptive-latency extension, the new playout delay in ms. Plain Java.
 */
final class CastRtp {
    /** The most an RTP packet may be: Ethernet's 1500 minus the IPv4 and UDP headers (Open Screen's choice too). */
    static final int MAX_PACKET = 1500 - 20 - 8;
    /** RTP header (12) and Cast header with the reference frame id (7). */
    static final int BASE_HEADER = 12 + 7;
    /** The adaptive-latency extension: its type and size (2 bytes), then the delay. */
    private static final int LATENCY_EXTENSION = 4;
    /**
     * Payload bytes per packet. Every packet but the last is this full, whether the first carries the extension or
     * not, so packet {@code n} always holds the bytes from {@code n * MAX_PAYLOAD} on.
     */
    static final int MAX_PAYLOAD = MAX_PACKET - BASE_HEADER - LATENCY_EXTENSION;
    /** The most packets a frame may have (0xffff means "all of them" in a NACK). */
    static final int MAX_PACKETS = 0xfffe;

    private static final int VERSION_2 = 0x80, MARKER = 0x80, KEY_FRAME = 0x80, HAS_REFERENCE = 0x40,
            EXTENSION_COUNT = 0x3f, ADAPTIVE_LATENCY = 1, SIZE_BITS = 10;

    private CastRtp() {
    }

    /** A frame as it goes out: encrypted, with its ids. */
    static final class Frame {
        final int id;
        /** The frame it is decoded from; a key frame names itself. */
        final int referenced;
        final boolean key;
        final int rtpTimestamp;
        /** A new playout delay for the receiver from this frame on, in ms; 0 for none. */
        final int newDelayMs;
        final byte[] data;

        Frame(int id, int referenced, boolean key, int rtpTimestamp, int newDelayMs, byte[] data) {
            this.id = id;
            this.referenced = referenced;
            this.key = key;
            this.rtpTimestamp = rtpTimestamp;
            this.newDelayMs = newDelayMs;
            this.data = data;
        }

        /** How many packets it takes: at least one, even for no bytes at all. */
        int packets() {
            return Math.max(1, (data.length + MAX_PAYLOAD - 1) / MAX_PAYLOAD);
        }

        /** Packet {@code packetId} of the frame with sequence number {@code seq}. */
        byte[] packet(int packetId, int payloadType, int ssrc, int seq) {
            int last = packets() - 1;
            boolean latency = packetId == 0 && newDelayMs > 0;
            int start = Math.min(packetId * MAX_PAYLOAD, data.length);
            int len = Math.min(MAX_PAYLOAD, data.length - start);
            byte[] p = new byte[BASE_HEADER + (latency ? LATENCY_EXTENSION : 0) + len];
            p[0] = (byte) VERSION_2;
            p[1] = (byte) ((packetId == last ? MARKER : 0) | payloadType & 0x7f);
            be16(p, 2, seq);
            be32(p, 4, rtpTimestamp);
            be32(p, 8, ssrc);
            p[12] = (byte) ((key ? KEY_FRAME : 0) | HAS_REFERENCE | (latency ? 1 : 0));
            p[13] = (byte) id;
            be16(p, 14, packetId);
            be16(p, 16, last);
            p[18] = (byte) referenced;
            int at = BASE_HEADER;
            if (latency) {
                be16(p, at, ADAPTIVE_LATENCY << SIZE_BITS | 2);
                be16(p, at + 2, newDelayMs);
                at += LATENCY_EXTENSION;
            }
            System.arraycopy(data, start, p, at, len);
            return p;
        }
    }

    /** One packet as a receiver reads it (the fake receiver's). */
    static final class Packet {
        int payloadType, seq, rtpTimestamp, ssrc;
        boolean key;
        /** Low 8 bits of the frame id and of the referenced frame's (the frame before when the packet does not say). */
        int frame, referenced;
        int packetId, lastPacketId;
        /** From the adaptive-latency extension; 0 when there is none. */
        int newDelayMs;
        byte[] payload;
    }

    /** Reads a Cast RTP packet; null for anything else or a broken one (RTCP, a packet id past the last). */
    static Packet parse(byte[] b, int n) {
        if (n < BASE_HEADER - 1 || (b[0] & 0xff) != VERSION_2) return null;
        int pt = b[1] & 0xff;
        if (pt >= 200 && pt <= 207) return null;
        int flags = b[12] & 0xff;
        Packet p = new Packet();
        p.frame = b[13] & 0xff;
        p.packetId = u16(b, 14);
        p.lastPacketId = u16(b, 16);
        if (p.packetId > p.lastPacketId || p.lastPacketId >= MAX_PACKETS) return null;
        int at = 18;
        if ((flags & HAS_REFERENCE) != 0) {
            if (n < 19) return null;
            p.referenced = b[18] & 0xff;
            at++;
        } else {
            p.referenced = (flags & KEY_FRAME) != 0 ? p.frame : (p.frame - 1) & 0xff;
        }
        for (int i = 0; i < (flags & EXTENSION_COUNT); i++) {
            if (at + 2 > n) return null;
            int head = u16(b, at);
            int size = head & ((1 << SIZE_BITS) - 1);
            if (at + 2 + size > n) return null;
            if (head >>> SIZE_BITS == ADAPTIVE_LATENCY && size == 2) p.newDelayMs = u16(b, at + 2);
            at += 2 + size;
        }
        p.payloadType = b[1] & 0x7f;
        p.seq = u16(b, 2);
        p.rtpTimestamp = be32(b, 4);
        p.ssrc = be32(b, 8);
        p.key = (flags & KEY_FRAME) != 0;
        p.payload = java.util.Arrays.copyOfRange(b, at, n);
        return p;
    }

    static void be16(byte[] b, int at, int v) {
        b[at] = (byte) (v >>> 8);
        b[at + 1] = (byte) v;
    }

    static void be32(byte[] b, int at, int v) {
        b[at] = (byte) (v >>> 24);
        b[at + 1] = (byte) (v >>> 16);
        b[at + 2] = (byte) (v >>> 8);
        b[at + 3] = (byte) v;
    }

    static int u16(byte[] b, int at) {
        return (b[at] & 0xff) << 8 | b[at + 1] & 0xff;
    }

    static int be32(byte[] b, int at) {
        return (b[at] & 0xff) << 24 | (b[at + 1] & 0xff) << 16 | (b[at + 2] & 0xff) << 8 | b[at + 3] & 0xff;
    }
}
