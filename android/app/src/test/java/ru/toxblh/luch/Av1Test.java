// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** AV1 temporal units on the wire (PROTOCOL.md 4, video): the sender's key frames, what the receiver's decoder gets. */
public class Av1Test {
    private static final byte[] TD = {0x12, 0x00};
    private static final byte[] SEQ = {0x0A, 0x03, 0x00, 0x00, 0x7F};
    private static final byte[] SEQ2 = {0x0A, 0x03, 0x00, 0x01, 0x7F};

    /** A frame OBU of {@code n} payload bytes. */
    private static byte[] frame(int n) {
        byte[] f = new byte[2 + n];
        f[0] = 0x32;
        f[1] = (byte) n;
        for (int i = 0; i < n; i++) f[2 + i] = (byte) (0x40 + i);
        return f;
    }

    private static byte[] cat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] r = new byte[n];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, r, at, p.length);
            at += p.length;
        }
        return r;
    }

    private static byte[] fed(Av1.Feed feed, byte[] tu, boolean key) {
        ByteBuffer out = ByteBuffer.allocate(256);
        int n = feed.put(tu, tu.length, key, out);
        assertEquals(n, out.position());
        return Arrays.copyOf(out.array(), n);
    }

    @Test
    public void obusAreWalkedBySizeField() {
        byte[] tu = cat(TD, SEQ, frame(5));
        assertEquals(2, Av1.next(tu, 0, tu.length));
        assertEquals(7, Av1.next(tu, 2, tu.length));
        assertEquals(tu.length, Av1.next(tu, 7, tu.length));
        assertArrayEquals(new int[] {2, 7}, Av1.find(tu, 0, tu.length, Av1.SEQUENCE_HEADER));
        assertTrue(Av1.has(tu, Av1.FRAME));
        assertFalse(Av1.has(cat(TD, frame(3)), Av1.SEQUENCE_HEADER));
    }

    @Test
    public void aSizeOfSeveralBytesIsLeb128() {
        byte[] big = new byte[3 + 200];
        big[0] = 0x32;
        big[1] = (byte) (200 & 0x7F | 0x80);
        big[2] = (byte) (200 >> 7);
        assertEquals(big.length, Av1.next(big, 0, big.length));
    }

    @Test
    public void whatIsNotAv1DoesNotParse() {
        byte[] annexB = {0, 0, 0, 1, 0x67, 0x42};
        assertNull(Av1.find(annexB, 0, annexB.length, Av1.SEQUENCE_HEADER));
        byte[] tooLong = {0x32, 0x10, 0x00};
        assertEquals(-1, Av1.next(tooLong, 0, tooLong.length));
        byte[] forbidden = {(byte) 0x8A, 0x00};
        assertEquals(-1, Av1.next(forbidden, 0, forbidden.length));
    }

    @Test
    public void anObuWithAnExtensionHeaderIsSkippedWhole() {
        byte[] ext = {0x36, 0x08, 0x02, 0x11, 0x22};   // frame, extension flag, sized
        assertEquals(ext.length, Av1.next(ext, 0, ext.length));
    }

    @Test
    public void theConfigComesAsObusOrAsAnAv1cRecord() {
        assertArrayEquals(SEQ, Av1.configObus(SEQ));
        assertArrayEquals(SEQ, Av1.configObus(cat(new byte[] {(byte) 0x81, 0x00, 0x0C, 0x00}, SEQ)));
        assertNull(Av1.configObus(new byte[] {(byte) 0x81, 0x00, 0x0C, 0x00}));
        assertNull(Av1.configObus(null));
    }

    @Test
    public void aKeyFrameWithoutTheSequenceHeaderGetsItAfterTheDelimiter() {
        byte[] key = cat(TD, frame(4));
        assertArrayEquals(cat(TD, SEQ, frame(4)), Av1.withSequenceHeader(key, SEQ));
        assertArrayEquals(cat(SEQ, frame(4)), Av1.withSequenceHeader(frame(4), SEQ));
        byte[] already = cat(TD, SEQ, frame(4));
        assertSame(already, Av1.withSequenceHeader(already, SEQ));
    }

    @Test
    public void theSenderPutsTheConfigIntoKeyFramesOnly() {
        byte[] csd = cat(new byte[] {(byte) 0x81, 0x00, 0x0C, 0x00}, SEQ);
        byte[] inter = cat(TD, frame(3));
        assertSame(inter, Sender.accessUnit(Av1.MIME, inter, false, csd));
        assertArrayEquals(cat(TD, SEQ, frame(3)), Sender.accessUnit(Av1.MIME, inter, true, csd));
        // H.264 as before: the parameter sets in front of an IDR that lacks them
        byte[] sps = {0, 0, 0, 1, 0x67, 1};
        byte[] idr = {0, 0, 0, 1, 0x65, 2};
        assertArrayEquals(cat(sps, idr), Sender.accessUnit("video/avc", idr, true, sps));
        byte[] whole = cat(sps, idr);
        assertSame(whole, Sender.accessUnit("video/avc", whole, true, sps));
    }

    @Test
    public void theDecoderGetsNoTemporalDelimiter() {
        Av1.Feed feed = new Av1.Feed();
        assertArrayEquals(cat(SEQ, frame(4)), fed(feed, cat(TD, SEQ, frame(4)), true));
        assertArrayEquals(frame(2), fed(feed, cat(TD, frame(2)), false));
        assertArrayEquals(frame(2), fed(feed, frame(2), false));
    }

    @Test
    public void aKeyFrameWithoutTheSequenceHeaderGetsTheLastOneSeen() {
        Av1.Feed feed = new Av1.Feed();
        // none seen yet: as it is
        assertArrayEquals(frame(3), fed(feed, cat(TD, frame(3)), true));
        fed(feed, cat(TD, SEQ, frame(4)), true);
        assertArrayEquals(cat(SEQ, frame(3)), fed(feed, cat(TD, frame(3)), true));
        assertArrayEquals(frame(3), fed(feed, cat(TD, frame(3)), false));
        // a new one replaces it
        fed(feed, cat(SEQ2, frame(4)), true);
        assertArrayEquals(cat(SEQ2, frame(1)), fed(feed, frame(1), true));
    }

    @Test
    public void aUnitThatDoesNotParseGoesAsItIs() {
        Av1.Feed feed = new Av1.Feed();
        byte[] junk = {0x12, 0x7F, 0x01};
        assertArrayEquals(junk, fed(feed, junk, true));
    }
}
