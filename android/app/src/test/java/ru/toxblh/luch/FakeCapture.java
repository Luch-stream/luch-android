// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * The tests' stand-in for ScreenCapture: drives any ScreenSink as the capture does (the callbacks set before open,
 * then open, then made-up H.264 access units with their parameter sets beside every key frame, 10 ms of PCM a
 * time, then close), a key frame whenever the TV asked for one.
 */
final class FakeCapture {
    static final byte[] CONFIG = {0, 0, 0, 1, 0x67, 0x42, (byte) 0xc0, 0x2a, (byte) 0x95, (byte) 0xa8, 0, 0, 0, 1, 0x68,
            (byte) 0xce, 0x3c, (byte) 0x80};
    final ScreenSink sink;
    volatile int keyAsks;
    volatile boolean wantKey = true;
    volatile String ended;
    ScreenSink.Format format;
    long t = 1_000_000_000L, audioT = t;

    FakeCapture(ScreenSink sink) {
        this.sink = sink;
        sink.onKeyFrameWanted(() -> {
            keyAsks++;
            wantKey = true;
        });
        sink.onEnded(why -> ended = why);
    }

    static Set<String> avc() {
        return new HashSet<>(Arrays.asList("video/avc"));
    }

    ScreenSink.Format open(boolean sound) throws IOException {
        format = sink.open(1080, 2400, avc(), sound);
        return format;
    }

    /** An access unit without its parameter sets: an IDR slice or a P slice, {@code n} bytes of data. */
    static byte[] au(boolean key, int n) {
        byte[] head = {0, 0, 0, 1, (byte) (key ? 0x65 : 0x41)};
        byte[] b = Arrays.copyOf(head, head.length + n);
        for (int i = 0; i < n; i++) b[head.length + i] = (byte) (0x10 + i % 200);
        return b;
    }

    /** {@code frames} pictures at {@code fps} in real time, with sound when the TV takes it. */
    void play(int frames, int fps) throws IOException {
        long step = 1_000_000_000L / fps;
        byte[] pcm = new byte[format != null && format.sampleRate > 0 ? format.sampleRate / 100 * 4 : 0];
        for (int i = 0; i < frames; i++) {
            boolean key = wantKey;
            wantKey = false;
            sink.video(au(key, key ? 3000 : 600), t, key, CONFIG);
            if (pcm.length > 0) {
                for (; audioT < t + step; audioT += 10_000_000L) sink.audio(pcm, pcm.length, audioT);
            }
            t += step;
            try {
                Thread.sleep(1000 / fps);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
