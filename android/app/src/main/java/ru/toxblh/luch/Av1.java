// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * AV1 as it goes over the wire (PROTOCOL.md 4, video): one temporal unit a frame, OBUs in the low-overhead format
 * (each with its size field), the sequence header in every key frame's. Plain Java with a JVM test.
 */
final class Av1 {
    static final String MIME = "video/av01";
    static final int SEQUENCE_HEADER = 1, TEMPORAL_DELIMITER = 2, FRAME_HEADER = 3, FRAME = 6, PADDING = 15;

    private Av1() {
    }

    static int type(byte header) {
        return (header >> 3) & 0x0F;
    }

    /**
     * Where the OBU at {@code pos} ends, or -1 when it is not one: a forbidden bit, a size running past {@code end}.
     * An OBU without a size field runs to {@code end}.
     */
    static int next(byte[] b, int pos, int end) {
        if (pos >= end || (b[pos] & 0x80) != 0) return -1;
        boolean ext = (b[pos] & 0x04) != 0, sized = (b[pos] & 0x02) != 0;
        int i = pos + 1 + (ext ? 1 : 0);
        if (i > end) return -1;
        if (!sized) return end;
        long size = 0;
        for (int k = 0; ; k++) {
            if (i >= end || k == 8) return -1;
            int x = b[i++] & 0xFF;
            size |= (long) (x & 0x7F) << (7 * k);
            if ((x & 0x80) == 0) break;
        }
        long stop = i + size;
        return stop > end ? -1 : (int) stop;
    }

    /** Start and end of the first OBU of {@code type} in b[off, end), or null (also for a unit that does not parse). */
    static int[] find(byte[] b, int off, int end, int type) {
        for (int p = off; p < end; ) {
            int q = next(b, p, end);
            if (q < 0) return null;
            if (type(b[p]) == type) return new int[] {p, q};
            p = q;
        }
        return null;
    }

    static boolean has(byte[] b, int type) {
        return find(b, 0, b.length, type) != null;
    }

    /** Where a unit's content starts: after its temporal delimiter, if it opens with one. */
    static int afterDelimiter(byte[] b, int off, int end) {
        if (off < end && type(b[off]) == TEMPORAL_DELIMITER) {
            int q = next(b, off, end);
            if (q > 0) return q;
        }
        return off;
    }

    /**
     * The OBUs of an encoder's codec-config buffer: as they are, or out of an AV1CodecConfigurationRecord (av1C: marker
     * and version 0x81, three more bytes, then the OBUs), which is what some encoders hand over. Null without a
     * sequence header.
     */
    static byte[] configObus(byte[] csd) {
        if (csd == null || csd.length == 0) return null;
        byte[] obus = (csd[0] & 0xFF) == 0x81 && csd.length > 4 ? Arrays.copyOfRange(csd, 4, csd.length) : csd;
        int[] seq = find(obus, 0, obus.length, SEQUENCE_HEADER);
        if (seq == null || (obus[seq[0]] & 0x02) == 0) return null;   // unsized: it could not be put before a frame
        return Arrays.copyOfRange(obus, seq[0], seq[1]);
    }

    /**
     * A key frame's temporal unit as the wire wants it (sender): with the sequence header; when the encoder left it in
     * its codec-config buffer only, that goes in after the temporal delimiter, where the AV1 spec puts it.
     */
    static byte[] withSequenceHeader(byte[] tu, byte[] seqObu) {
        if (seqObu == null || find(tu, 0, tu.length, SEQUENCE_HEADER) != null) return tu;
        int at = afterDelimiter(tu, 0, tu.length);
        byte[] r = new byte[tu.length + seqObu.length];
        System.arraycopy(tu, 0, r, 0, at);
        System.arraycopy(seqObu, 0, r, at, seqObu.length);
        System.arraycopy(tu, at, r, at + seqObu.length, tu.length - at);
        return r;
    }

    /**
     * What the decoder gets of each temporal unit (receiver): what Android's extractors give it from MP4 and Matroska,
     * so no temporal delimiter; and a key frame that came without the sequence header gets the last one seen, so a
     * decoder made again (a new surface) can start on it. One per session, on the receiving thread.
     */
    static final class Feed {
        private byte[] sequenceHeader;

        /** Puts the unit b[0, len) into {@code out}; returns how many bytes went in. */
        int put(byte[] b, int len, boolean key, ByteBuffer out) {
            int start = afterDelimiter(b, 0, len);
            int[] seq = find(b, start, len, SEQUENCE_HEADER);
            int n = 0;
            if (seq != null) {
                if ((b[seq[0]] & 0x02) != 0 && (sequenceHeader == null
                        || !Arrays.equals(sequenceHeader, Arrays.copyOfRange(b, seq[0], seq[1])))) {
                    sequenceHeader = Arrays.copyOfRange(b, seq[0], seq[1]);
                }
            } else if (key && sequenceHeader != null) {
                out.put(sequenceHeader);
                n += sequenceHeader.length;
            }
            out.put(b, start, len - start);
            return n + len - start;
        }
    }
}
