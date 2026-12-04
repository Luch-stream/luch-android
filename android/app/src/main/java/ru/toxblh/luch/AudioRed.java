// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Redundant sound (PROTOCOL.md 4, audio): each sound packet also carries earlier frames again, exactly as they went
 * out (their own header, their sealed payload), so a frame lost on the way is still decoded from a later packet. With
 * flags bit5 set, after the frame's {@code frame length} bytes: a u8 count, then per copy its 24-byte header and its
 * payload (that header's frame length). Copies are of frames n−2 and n−4 with 5 ms frames, so that two lost in a row
 * are repaired too, n−1 and n−2 with 10 ms ones, n−1 with longer ones: each repair comes 10 to 20 ms after the frame.
 * A copy that does not fit the datagram (raw PCM never does) is left out. Only to receivers whose welcome has
 * {@code hw.audio_red}; older ones read the frame and never look past it.
 *
 * <p>Sealed copies are sent as the bytes that went the first time: the same nonce over the same plaintext, nothing
 * new for anyone to learn.
 */
final class AudioRed {
    static final int FLAG = 0x20;
    /** The most of a datagram a packet with copies may take: the header and one shard. */
    static final int MAX_DATAGRAM = MirrorSession.HEADER + MirrorSession.SHARD;
    /** Frames further back than this are never copies. */
    static final int MAX_BACK = ru.toxblh.luch.sync.Copies.MAX_BACK;

    /** Which frames back are copied for frames of {@code frameMs}. */
    static int[] distances(int frameMs) {
        if (frameMs <= 5) return new int[] {2, 4};
        if (frameMs <= 10) return new int[] {1, 2};
        return new int[] {1};
    }

    // ---- the sender's side ----

    private final int[] back;
    private final byte[][] sent = new byte[MAX_BACK + 1][];
    private final long[] sentSeq = new long[MAX_BACK + 1];

    AudioRed(int frameMs) {
        back = distances(frameMs);
        java.util.Arrays.fill(sentSeq, -1);
    }

    /**
     * Appends the copies to {@code packet}, whose first {@code len} bytes are frame {@code seq} as it goes out (the
     * header already has {@link #FLAG}), and keeps the frame for later packets; returns the new length.
     */
    int append(byte[] packet, int len, long seq) {
        int at = len;
        int countAt = at++;
        int count = 0;
        for (int d : back) {
            byte[] c = copy(seq - d);
            if (c == null || at + c.length > Math.min(MAX_DATAGRAM, packet.length)) continue;
            System.arraycopy(c, 0, packet, at, c.length);
            at += c.length;
            count++;
        }
        packet[countAt] = (byte) count;
        int slot = (int) (seq % sent.length);
        sent[slot] = java.util.Arrays.copyOf(packet, len);
        sentSeq[slot] = seq;
        return at;
    }

    private byte[] copy(long seq) {
        if (seq < 0) return null;
        int slot = (int) (seq % sent.length);
        return sentSeq[slot] == seq ? sent[slot] : null;
    }

    // ---- the receiver's side ----

    /** One copy found in a packet: where its header and payload are in the buffer. */
    interface Copy {
        void found(int headerAt, int payloadAt, int len);
    }

    /**
     * The copies in the packet in {@code buf} (its frame ending at {@code frameEnd}, the datagram at {@code end}).
     * A trailer that does not add up is ignored from where it stops making sense.
     */
    static void copies(byte[] buf, int frameEnd, int end, Copy each) {
        if (frameEnd >= end) return;
        int count = buf[frameEnd] & 0xff;
        int at = frameEnd + 1;
        ByteBuffer h = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN);
        for (int i = 0; i < count && at + MirrorSession.HEADER <= end; i++) {
            int len = h.getInt(at + 16);
            if ((buf[at] & 0xff) != 2 || len <= 0 || len > end - at - MirrorSession.HEADER) return;
            each.found(at, at + MirrorSession.HEADER, len);
            at += MirrorSession.HEADER + len;
        }
    }
}
