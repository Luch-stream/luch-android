// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import ru.toxblh.luch.sync.Resampler;

/**
 * A decoder's sound as a TV's screen stream takes it ({@link ScreenSink#audio}): interleaved 16-bit PCM of any channel
 * count (Android's order: FL FR FC LFE BL BR …) at any rate, made stereo (mono doubled; more channels downmixed as
 * ITU-R BS.775: L = FL + 0.707·FC + 0.707·BL, R = FR + 0.707·FC + 0.707·BR, LFE left out, clipped) and resampled to
 * the agreed rate ({@link Resampler}, its chunks joined without a seam). Plain Java.
 */
final class PcmFit {
    private final int channels, inRate, outRate;
    private final Resampler resampler;
    private short[] stereo = new short[0], out = new short[0];

    PcmFit(int channels, int inRate, int outRate) {
        this.channels = Math.max(1, channels);
        this.inRate = inRate;
        this.outRate = outRate;
        resampler = inRate == outRate ? null : new Resampler(inRate, outRate, 2);
    }

    /** {@code length} bytes of little-endian 16-bit PCM from {@code at}: the same sound as stereo at the agreed rate. */
    byte[] fit(byte[] pcm, int at, int length) {
        int frames = length / 2 / channels;
        if (stereo.length < frames * 2) stereo = new short[frames * 2];
        for (int f = 0; f < frames; f++) {
            int base = at + f * channels * 2;
            int l = sample(pcm, base, 0), r = channels > 1 ? sample(pcm, base, 1) : l;
            if (channels > 2) {
                double c = sample(pcm, base, 2) * 0.7071;
                double bl = channels > 4 ? sample(pcm, base, 4) * 0.7071 : 0;
                double br = channels > 5 ? sample(pcm, base, 5) * 0.7071 : 0;
                l = clip(l + c + bl);
                r = clip(r + c + br);
            }
            stereo[2 * f] = (short) l;
            stereo[2 * f + 1] = (short) r;
        }
        short[] s = stereo;
        int n = frames;
        if (resampler != null) {
            int max = resampler.maxOut(frames);
            if (out.length < max * 2) out = new short[max * 2];
            n = resampler.process(stereo, frames, out);
            s = out;
        }
        byte[] b = new byte[n * 4];
        for (int i = 0; i < n * 2; i++) {
            b[2 * i] = (byte) s[i];
            b[2 * i + 1] = (byte) (s[i] >> 8);
        }
        return b;
    }

    int outRate() {
        return outRate;
    }

    int inRate() {
        return inRate;
    }

    private int sample(byte[] pcm, int base, int ch) {
        int i = base + ch * 2;
        return (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
    }

    private static int clip(double v) {
        long r = Math.round(v);
        return (int) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, r));
    }
}
