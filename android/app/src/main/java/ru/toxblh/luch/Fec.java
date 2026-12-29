package ru.toxblh.luch;

/**
 * Parity shards (PROTOCOL.md 4): parity shard j of P is the XOR of the frame's data shards i with i % P == j, the last
 * one padded with zeros. One loss in each of the P groups is put back, so a run of up to P lost datagrams is too.
 */
final class Fec {
    static final int SHARD = MirrorSession.SHARD;

    private Fec() {
    }

    /** How many go with a frame of {@code data} shards: one for each ten, at least one. */
    static int count(int data) {
        return (data + 9) / 10;
    }

    /** Parity shard {@code j} of {@code count} of the frame {@code body[0, len)}, into {@code to} at {@code at}. */
    static void parity(byte[] body, int len, int count, int j, byte[] to, int at) {
        java.util.Arrays.fill(to, at, at + SHARD, (byte) 0);
        for (int off = j * SHARD; off < len; off += count * SHARD) xor(to, at, body, off, Math.min(SHARD, len - off));
    }

    /**
     * Puts the missing of a frame's {@code shards} back into {@code body} (each at its place, the frame {@code len}
     * long) when every group lacks at most one and has its parity in {@code spare} ({@code spares} of them; null: not
     * come). How many, or 0 when it cannot: nothing is changed then.
     */
    static int repair(byte[] body, int len, boolean[] have, int shards, byte[][] spare, int spares) {
        if (spares == 0) return 0;
        int lost = 0;
        for (int j = 0; j < spares; j++) {
            int missing = 0;
            for (int i = j; i < shards; i += spares) if (!have[i]) missing++;
            if (missing > 1 || missing == 1 && spare[j] == null) return 0;
            lost += missing;
        }
        for (int j = 0; j < spares; j++) {
            for (int i = j; i < shards; i += spares) {
                if (have[i]) continue;
                byte[] s = spare[j].clone();
                for (int k = j; k < shards; k += spares) {
                    if (k != i) xor(s, 0, body, k * SHARD, Math.min(SHARD, len - k * SHARD));
                }
                System.arraycopy(s, 0, body, i * SHARD, Math.min(SHARD, len - i * SHARD));
                have[i] = true;
            }
        }
        return lost;
    }

    private static void xor(byte[] to, int at, byte[] from, int off, int n) {
        for (int i = 0; i < n; i++) to[at + i] ^= from[off + i];
    }
}
