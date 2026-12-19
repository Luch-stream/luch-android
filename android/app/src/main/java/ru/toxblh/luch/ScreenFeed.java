// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;

/**
 * What {@link ScreenCapture} does with the encoder's and the sound's output for any {@link ScreenSink}, apart from
 * Android: the codec-config buffer kept and put before each key frame (Annex B, as {@link Sender#accessUnit}), each
 * access unit handed on with its capture time, the TV's key-frame requests gathered for the encoder's loop, the sound
 * in chunks stamped with the moment their first sample was heard. Plain Java, JVM-tested ({@code ScreenFeedTest}).
 */
final class ScreenFeed {
    private final ScreenSink sink;
    private final String mime;
    private byte[] config;
    private volatile boolean keyWanted;
    private long frames, keys, bytes, lastNanos = Long.MIN_VALUE;

    ScreenFeed(ScreenSink sink, String mime) {
        this.sink = sink;
        this.mime = mime;
    }

    /** The TV asked for a key frame (also: a frame was dropped on a slow network): the encoder's loop asks for one. */
    void wantKey() {
        keyWanted = true;
    }

    /** Whether a key frame is to be asked for now; the request is taken by the call. */
    boolean takeKeyRequest() {
        if (!keyWanted) return false;
        keyWanted = false;
        return true;
    }

    /**
     * One output buffer of the encoder: {@code configBuffer} the parameter sets alone (kept, nothing sent), else an
     * access unit presented at {@code ptsUs} (a screen's encoder stamps its frames with System.nanoTime in µs).
     */
    void encoded(byte[] data, boolean configBuffer, boolean key, long ptsUs) throws IOException {
        if (configBuffer) {
            config = data;
            return;
        }
        if (data.length == 0) return;
        byte[] au = Sender.accessUnit(mime, data, key, config);
        long at = ptsUs * 1000;
        // never at or before the last one: an encoder taken over mid-show stamps from the same clock, but may repeat
        if (at <= lastNanos) at = lastNanos + 1;
        lastNanos = at;
        sink.video(au, at, key, key ? config : null);
        frames++;
        bytes += au.length;
        if (key) keys++;
    }

    /** A new encoder (a rung below the broken one): its own parameter sets come, the old are not given again. */
    void newEncoder() {
        config = null;
        keyWanted = true;
    }

    /**
     * {@code length} bytes of interleaved 16-bit stereo PCM at {@code rate} that a blocking read returned at
     * {@code readNanos}: the sound was captured one chunk's length before that.
     */
    void sound(byte[] pcm, int length, int rate, long readNanos) throws IOException {
        if (length <= 0) return;
        sink.audio(pcm, length, readNanos - chunkNanos(length, rate));
    }

    /** How long {@code length} bytes of 16-bit stereo at {@code rate} play, in ns. */
    static long chunkNanos(int length, int rate) {
        return length / 4 * 1_000_000_000L / rate;
    }

    long frames() {
        return frames;
    }

    long keys() {
        return keys;
    }

    long bytes() {
        return bytes;
    }
}
