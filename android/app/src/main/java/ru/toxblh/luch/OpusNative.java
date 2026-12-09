// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * An Opus decoder in this process (libopus in libluchaudio, src/main/cpp/luchopus.c): one call a packet on the
 * audio thread. Android's MediaCodec decoder costs, per 5 ms packet, a queue and a dequeue on each side and the
 * codec's own looper and binder threads: most of the receiver's CPU in a mirror. It decodes the same way: from the
 * OpusHead's channels and output gain, the first pre-skip samples left out (the encoder's lead-in, as MediaCodec's
 * codec delay drops it), 16-bit interleaved PCM. Only channel mapping family 0 (mono, stereo); MirrorSession keeps
 * MediaCodec for anything else and where the library is missing.
 */
final class OpusNative implements AutoCloseable {
    /** The longest Opus packet: 120 ms at 48 kHz. */
    static final int MAX_FRAMES = 5760;
    static final boolean LOADED = load();

    private long handle;
    private final int channels;
    private final short[] pcm;
    /** Samples per channel still to leave out at the start (the pre-skip). */
    private int skip;

    private OpusNative(long handle, int channels, int skip) {
        this.handle = handle;
        this.channels = channels;
        this.pcm = new short[MAX_FRAMES * channels];
        this.skip = skip;
    }

    /**
     * A decoder for the stream {@code opusHead} starts (RFC 7845 5.1) at {@code rate} Hz, or null: no library, a head
     * this does not read, or libopus refused.
     */
    static OpusNative open(byte[] opusHead, int rate) {
        if (!LOADED || !readable(opusHead)) return null;
        int channels = opusHead[9] & 0xff;
        int preSkip = (opusHead[10] & 0xff) | (opusHead[11] & 0xff) << 8;
        int gain = (short) ((opusHead[16] & 0xff) | (opusHead[17] & 0xff) << 8);
        long h;
        try {
            h = create(rate, channels, gain);
        } catch (Throwable e) {
            return null;
        }
        if (h == 0) return null;
        // The pre-skip is in 48 kHz samples, whatever the rate decoded at.
        return new OpusNative(h, channels, (int) ((long) preSkip * rate / 48000));
    }

    /** A head of channel mapping family 0 with one or two channels: what this decodes. */
    static boolean readable(byte[] h) {
        if (h == null || h.length < 19) return false;
        for (int i = 0; i < 8; i++) if (h[i] != "OpusHead".charAt(i)) return false;
        int channels = h[9] & 0xff;
        return (h[8] & 0xf0) == 0 && h[18] == 0 && (channels == 1 || channels == 2);
    }

    /**
     * The sound of one packet, the pre-skip left out (so empty at the very start), or null when libopus cannot
     * decode it (an empty packet included: libopus would conceal a loss for it, MediaCodec gives nothing).
     */
    short[] decode(byte[] data, int len) {
        int n = decode(handle, data, len, pcm, MAX_FRAMES, channels);
        if (n < 0) return null;
        int drop = Math.min(skip, n);
        skip -= drop;
        short[] out = new short[(n - drop) * channels];
        System.arraycopy(pcm, drop * channels, out, 0, out.length);
        return out;
    }

    int channels() {
        return channels;
    }

    @Override
    public void close() {
        long h = handle;
        handle = 0;
        if (h != 0) destroy(h);
    }

    private static boolean load() {
        try {
            System.loadLibrary("luchaudio");
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static native long create(int rate, int channels, int gain);

    private static native int decode(long handle, byte[] data, int len, short[] pcm, int frames, int channels);

    private static native void destroy(long handle);
}
