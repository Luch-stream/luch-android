// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

/**
 * Hides a lost chunk of sound (a datagram that never came) without a click: what stands in for it is the end of the
 * last chunk played backwards and faded out, so the wave goes on from where it stopped and dies away; the chunk after
 * the gap fades in. A click is a step in the wave, and both joins are steps no more.
 *
 * <p>The playout of a group does this inside its schedule (AudioPlayout); a session played at once uses an instance,
 * fed with each chunk in order. Pure code on 16-bit interleaved PCM, the same for raw PCM and decoded Opus.
 */
public final class Conceal {
    /** How long the fades take: short enough to keep the gap's own silence, long enough not to click. */
    public static final int FADE_MS = 3;
    /** The most that stands in for a gap: longer ones would only add delay, the track runs dry instead. */
    static final int MAX_MS = 20;

    private final int channels, fadeFrames, maxFrames;
    private long nextSeq = -1;
    private short[] last;
    private int concealed;

    public Conceal(int rate, int channels) {
        this.channels = channels;
        this.fadeFrames = rate * FADE_MS / 1000;
        this.maxFrames = rate * MAX_MS / 1000;
    }

    /**
     * Chunk {@code seq} as it is to be played: as it is when it follows the last one; after a gap, the frames
     * standing in for what was lost (as long as it, up to 20 ms) and then the chunk, faded in. A chunk older than
     * the last one is null: its time has gone.
     */
    public short[] next(long seq, short[] chunk) {
        if (nextSeq >= 0 && seq < nextSeq) return null;
        long missing = nextSeq < 0 ? 0 : seq - nextSeq;
        nextSeq = seq + 1;
        short[] before = last;
        last = chunk;
        if (missing == 0 || before == null) return chunk;
        concealed += (int) Math.min(missing, Integer.MAX_VALUE);
        int lastFrames = before.length / channels;
        int frames = (int) Math.min(maxFrames, missing * lastFrames);
        short[] out = new short[(frames + chunk.length / channels) * channels];
        tail(before, lastFrames, channels, out, frames, fadeFrames);
        System.arraycopy(chunk, 0, out, frames * channels, chunk.length);
        fadeIn(out, frames, chunk.length / channels, channels, fadeFrames);
        return out;
    }

    /** Chunks that were lost and stood in for so far. */
    public int concealed() {
        return concealed;
    }

    /**
     * Fills the first {@code frames} frames of {@code out}: the last {@code fade} frames of {@code last} (of
     * {@code lastFrames}) backwards, under a raised-cosine fade from full to nothing, then silence. Backwards, the
     * first frame is the one just played, so the join has no step; the fade takes it to zero smoothly.
     */
    public static void tail(short[] last, int lastFrames, int channels, short[] out, int frames, int fade) {
        java.util.Arrays.fill(out, 0, frames * channels, (short) 0);
        int n = Math.min(frames, Math.min(fade, lastFrames));
        for (int i = 0; i < n; i++) {
            double g = 0.5 * (1 + Math.cos(Math.PI * (i + 1) / (fade + 1)));
            int src = (lastFrames - 1 - i) * channels;
            for (int c = 0; c < channels; c++) out[i * channels + c] = (short) Math.round(last[src + c] * g);
        }
    }

    /** Raised-cosine fade in over the first {@code fade} frames of the {@code frames} frames at frame {@code from}. */
    public static void fadeIn(short[] pcm, int from, int frames, int channels, int fade) {
        int n = Math.min(frames, fade);
        for (int i = 0; i < n; i++) {
            double g = 0.5 * (1 - Math.cos(Math.PI * (i + 1) / (fade + 1)));
            int at = (from + i) * channels;
            for (int c = 0; c < channels; c++) pcm[at + c] = (short) Math.round(pcm[at + c] * g);
        }
    }
}
