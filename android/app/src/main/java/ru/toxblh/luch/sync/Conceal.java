// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

/**
 * Hides a lost chunk of sound (a datagram that never came) without a click: what stands in for it is the end of the
 * last chunk played backwards and faded out, so the wave goes on from where it stopped and dies away; the playout
 * (AudioPlayout) fades the chunk after the gap in. A click is a step in the wave, and both joins are steps no more.
 * Pure code on 16-bit interleaved PCM, the same for raw PCM and decoded Opus.
 */
public final class Conceal {
    private Conceal() {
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
}
