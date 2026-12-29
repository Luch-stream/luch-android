package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class FecTest {
    private static byte[] body(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (i * 31 + i / 251);
        return b;
    }

    /** Every single loss and every run as long as the parity is put back, over a buffer full of an older frame. */
    @Test
    public void lossesArePutBack() {
        for (int len : new int[] {1, Fec.SHARD, Fec.SHARD + 1, 10 * Fec.SHARD, 40_000, 200_000}) {
            byte[] f = body(len);
            int n = (len + Fec.SHARD - 1) / Fec.SHARD, p = Fec.count(n);
            byte[][] spare = new byte[p][Fec.SHARD];
            for (int j = 0; j < p; j++) Fec.parity(f, len, p, j, spare[j], 0);
            for (int from = 0; from < n; from++) {
                byte[] got = Arrays.copyOf(f, n * Fec.SHARD);
                Arrays.fill(got, len, got.length, (byte) 0x55);
                boolean[] have = new boolean[n];
                Arrays.fill(have, true);
                int end = Math.min(n, from + p);
                for (int i = from; i < end; i++) {
                    have[i] = false;
                    Arrays.fill(got, i * Fec.SHARD, (i + 1) * Fec.SHARD, (byte) 0x55);
                }
                assertEquals(end - from, Fec.repair(got, len, have, n, spare, p));
                assertArrayEquals(len + " bytes, lost from " + from, f, Arrays.copyOf(got, len));
            }
        }
    }

    @Test
    public void whatCannotBePutBackIsLeft() {
        byte[] f = body(20 * Fec.SHARD);
        boolean[] have = new boolean[20];
        Arrays.fill(have, true);
        have[0] = have[2] = false;   // the same group of two
        assertEquals(0, Fec.repair(f.clone(), f.length, have, 20, new byte[2][Fec.SHARD], 2));
        have[2] = true;
        assertEquals("its parity did not come", 0, Fec.repair(f.clone(), f.length, have, 20, new byte[2][], 2));
        assertEquals("no parity sent", 0, Fec.repair(f.clone(), f.length, have, 20, new byte[0][], 0));
    }

    /** What the phone sends with the experiment on: the parity after the data, all headers alike but index and flag. */
    @Test
    public void aFrameGoesWithItsParity() throws Exception {
        byte[] f = body(25 * Fec.SHARD + 7);
        List<byte[]> out = new ArrayList<>();
        byte[] packet = new byte[24 + Fec.SHARD];
        Sender.frame(packet, null, 9, true, 5, 6, f, true, n -> out.add(Arrays.copyOf(packet, n)));
        assertEquals(26 + 3, out.size());
        for (int i = 0; i < out.size(); i++) {
            ByteBuffer b = ByteBuffer.wrap(out.get(i));
            boolean parity = i >= 26;
            assertEquals(parity ? 5 : 1, b.get(1));
            assertEquals(parity ? i - 26 : i, b.getShort(2));
            assertEquals(26, b.getShort(4));
            assertEquals(3, b.getShort(6));
        }
        out.clear();
        Sender.frame(packet, null, 9, true, 5, 6, f, false, n -> out.add(Arrays.copyOf(packet, n)));
        assertEquals(26, out.size());
        assertEquals(0, ByteBuffer.wrap(out.get(0)).getShort(6));
    }

    @Test
    public void theNamesOfExperiments() {
        assertTrue(Trying.parse("fec, Input").contains(Trying.INPUT));
        assertFalse(Trying.parse("").contains(Trying.FEC));
    }

    @Test
    public void thePercentilesOfTheEndsLine() {
        assertEquals(-1, MirrorSession.percentile(new int[8], .5));
        assertEquals(3, MirrorSession.percentile(new int[] {0, 0, 1, 8, 1, 0}, .5));
        assertEquals(4, MirrorSession.percentile(new int[] {0, 0, 1, 8, 1, 0}, .95));
    }
}
