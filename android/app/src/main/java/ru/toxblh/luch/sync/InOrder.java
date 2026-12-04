// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import java.util.TreeMap;

/**
 * Hands packets to a decoder in sequence order. Opus decodes each packet from the state the one before left, so a
 * packet that came out of order, or late as a redundant copy in a later packet (PROTOCOL.md 4), must still go in
 * its place. One that is missing is waited for until its own deadline (when its sound must be in the playout), and
 * only then given up: the decoder goes on without it and the playout stands in for it. Packets in order pass at once.
 */
public final class InOrder<T> {
    /** Local ns by which packet {@code missing} must be decoded, from {@code held} (the next one here, {@code heldSeq}). */
    public interface Deadline<T> {
        long ns(long missing, long heldSeq, T held);
    }

    /** Further behind than this, a packet is from a stream that started over (its numbers did too). */
    public static final long RESTART = 400;
    static final int MAX_HELD = 400;

    private final TreeMap<Long, T> held = new TreeMap<>();
    private long next = -1;
    private int skipped, late;
    /** The packets given up on lately: one of them coming after all is late; one already decoded is a copy. */
    private final long[] given = new long[64];

    public InOrder() {
        java.util.Arrays.fill(given, -1);
    }

    /** A packet came (or a copy of one); false when its turn has gone by or it is here already. */
    public boolean offer(long seq, T item) {
        if (next >= 0 && seq < next) {
            if (next - seq <= RESTART) {
                if (given[(int) (seq % given.length)] == seq) late++;
                return false;
            }
            reset();
        }
        if (held.containsKey(seq)) return false;
        held.put(seq, item);
        while (held.size() > MAX_HELD) {
            next = held.firstKey() + 1;
            held.remove(held.firstKey());
        }
        return true;
    }

    /** Whether {@code seq} has been offered: held now, or its turn has gone by. */
    public boolean has(long seq) {
        return (next >= 0 && seq < next) || held.containsKey(seq);
    }

    /** The next packet for the decoder, or null: none here, or the one missing before them is still awaited. */
    public T poll(long nowNs, Deadline<T> deadline) {
        while (!held.isEmpty()) {
            long first = held.firstKey();
            if (next < 0) next = first;
            if (first == next) {
                next++;
                return held.remove(first);
            }
            if (nowNs < deadline.ns(next, first, held.get(first))) return null;
            skipped++;
            given[(int) (next % given.length)] = next;
            next++;
        }
        return null;
    }

    public void reset() {
        held.clear();
        next = -1;
    }

    /** Packets given up on: never came in time. */
    public int skipped() {
        return skipped;
    }

    /** Packets that came after they had been given up on. */
    public int late() {
        return late;
    }
}
