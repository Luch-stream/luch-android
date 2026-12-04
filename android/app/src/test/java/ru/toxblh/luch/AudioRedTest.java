// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** Redundant sound (PROTOCOL.md 4): each packet carries frames n−2 and n−4 as they went, and they read back. */
public class AudioRedTest {
    private static byte[] frame(long seq, int len) {
        ByteBuffer b = ByteBuffer.allocate(MirrorSession.HEADER + MirrorSession.SHARD + 64);
        b.put((byte) 2).put((byte) AudioRed.FLAG).putShort((short) 0).putShort((short) 1).putShort((short) 0)
                .putInt((int) seq).putInt((int) (seq * 5000)).putInt(len).putShort((short) 0).putShort((short) 0);
        for (int i = 0; i < len; i++) b.put((byte) (seq + i));
        return b.array();
    }

    @Test
    public void fiveMillisecondFramesCarryTheTwoAndFourBefore() {
        AudioRed red = new AudioRed(5);
        byte[] last = null;
        int lastLen = 0;
        for (long seq = 0; seq <= 10; seq++) {
            last = frame(seq, 96);
            lastLen = red.append(last, MirrorSession.HEADER + 96, seq);
        }
        List<Long> seqs = new ArrayList<>();
        byte[] p = last;
        AudioRed.copies(p, MirrorSession.HEADER + 96, lastLen, (at, payload, len) -> {
            long s = ByteBuffer.wrap(p, at + 8, 4).getInt();
            seqs.add(s);
            assertEquals(96, len);
            byte[] want = java.util.Arrays.copyOfRange(frame(s, 96), MirrorSession.HEADER, MirrorSession.HEADER + 96);
            assertArrayEquals(want, java.util.Arrays.copyOfRange(p, payload, payload + len));
        });
        assertEquals(List.of(8L, 6L), seqs);
        assertEquals(MirrorSession.HEADER + 96 + 1 + 2 * (MirrorSession.HEADER + 96), lastLen);
    }

    @Test
    public void copiesThatDoNotFitAreLeftOutAndLongFramesCarryTheOneBefore() {
        assertArrayEquals(new int[] {1}, AudioRed.distances(20));
        AudioRed red = new AudioRed(5);
        byte[] last = null;
        int len = 0;
        for (long seq = 0; seq <= 4; seq++) {
            last = frame(seq, 960);   // raw PCM: no room for a copy
            len = red.append(last, MirrorSession.HEADER + 960, seq);
        }
        assertEquals(MirrorSession.HEADER + 960 + 1, len);
        assertEquals(0, last[MirrorSession.HEADER + 960]);
    }

    @Test
    public void aTrailerThatDoesNotAddUpIsIgnored() {
        byte[] p = frame(9, 10);
        p[MirrorSession.HEADER + 10] = 3;   // three copies said, none there
        int[] found = {0};
        AudioRed.copies(p, MirrorSession.HEADER + 10, MirrorSession.HEADER + 11 + 5, (a, b, c) -> found[0]++);
        assertEquals(0, found[0]);
    }
}
