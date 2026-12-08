// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

/**
 * The receiver's side of redundant sound (PROTOCOL.md 4, AudioRed): which copies of earlier frames go in their frame's
 * place, and how long D waits for them. A copy is played only for a frame that is not here: on a network that loses
 * nothing every frame comes before its copies, and the sound is exactly what it would be without them. Nor is a copy
 * of a frame from before the sound started (the first half second is only measured) a frame: it was never awaited.
 * Copies are never measured as lateness. D covers the wait for a copy only for a while after a frame went missing:
 * after a copy came before its frame. A gap in the numbers alone is no loss: packets reordered on the way fill it
 * (until December 2026 one did, and D waited for copies 30 s after any reorder, 20 ms more).
 * Pure code: the simulator runs it.
 */
public final class Copies {
    /** Frames further back than this are never copies (AudioRed.MAX_BACK). */
    public static final int MAX_BACK = 8;
    /** After a frame lost on the way, D also covers the wait for its copy, for this long. */
    public static final long WAIT_FOR_US = 30_000_000;

    private final long frameUs;
    /** Frames played from a copy lately: their own packet coming after is no repair, and nothing to play twice. */
    private final long[] copied = new long[64];
    /** Frames that came in their own packet lately. */
    private final long[] came = new long[64];
    private long first = -1, maxSeq = -1, backUs, lastGapUs = Long.MIN_VALUE / 2, lastUs;
    private int repaired;

    public Copies(long frameUs) {
        this.frameUs = frameUs;
        java.util.Arrays.fill(copied, -1);
        java.util.Arrays.fill(came, -1);
    }

    /**
     * Frame {@code seq} came in its own packet, at local µs {@code nowUs}, before that packet's copies are looked at.
     * False when a copy of it was played already: it is not played again.
     */
    public boolean frame(long seq, long nowUs) {
        if (first < 0) first = seq;
        if (maxSeq - seq > InOrder.RESTART) maxSeq = -1;   // the sender started over
        maxSeq = Math.max(maxSeq, seq);
        lastUs = nowUs;
        int i = slot(seq);
        came[i] = seq;
        if (copied[i] != seq) return true;
        copied[i] = -1;
        repaired--;   // it was not lost after all
        return false;
    }

    /**
     * A copy of frame {@code copySeq} in the packet of frame {@code seq} (noted by {@link #frame} just before);
     * {@code here} whether the frame came already (or its turn has gone by). Whether to play it, once it opens: then
     * {@link #played}. A copy of a frame that has not come in its own packet: that frame went missing, whether or not
     * its turn has gone by.
     */
    public boolean wanted(long copySeq, long seq, boolean here) {
        long back = seq - copySeq;
        if (back <= 0 || back > MAX_BACK) return false;
        backUs = Math.max(backUs, back * frameUs);
        // From before the sound started: never awaited (a frame number far below is a sender that started over).
        if (copySeq < first && first - copySeq <= MAX_BACK) return false;
        if (came[slot(copySeq)] != copySeq) lastGapUs = lastUs;
        return !here;
    }

    /** The copy of frame {@code copySeq} is played in its place. */
    public void played(long copySeq) {
        copied[slot(copySeq)] = copySeq;
        repaired++;
    }

    /** What D waits for copies at local µs {@code nowUs}: how far back they reach, while frames go missing. */
    public long waitUs(long nowUs) {
        return nowUs - lastGapUs < WAIT_FOR_US ? backUs : 0;
    }

    /** How far back the copies reach (µs of sound): how long a missing frame may still come as one. */
    public long backUs() {
        return backUs;
    }

    /** Frames played from a copy whose own packet never came. */
    public int repaired() {
        return repaired;
    }

    /** The sound starts again (a new playout): a copy of a frame from before it is not one. */
    public void restart() {
        first = -1;
    }

    private int slot(long seq) {
        return (int) Math.floorMod(seq, (long) copied.length);
    }
}
