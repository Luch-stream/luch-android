// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.util.Set;

/**
 * A TV without Luch that is shown this phone's screen: AirPlay, Google Cast (Cast Streaming), Miracast (MS-MICE or
 * Wi-Fi Direct) or DLNA (a live MPEG-TS). ScreenCapture drives one: {@link #open}, then the encoder's output, then
 * {@link #close}. Each way has its own class and fake TV in the JVM tests. Plain Java.
 */
interface ScreenSink {
    /** What the TV takes, known once it is open. */
    final class Format {
        /** "video/avc" or "video/hevc". */
        final String mime;
        final int width, height, fps, bitrate;
        /** 0: no sound; else interleaved stereo 16-bit PCM at this rate is fed to {@link #audio}. */
        final int sampleRate;

        Format(String mime, int width, int height, int fps, int bitrate, int sampleRate) {
            this.mime = mime;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.bitrate = bitrate;
            this.sampleRate = sampleRate;
        }
    }

    /**
     * Connects and agrees on the stream. {@code screenW}/{@code screenH}: the phone's display; {@code mimes}: what
     * the phone can encode; {@code sound}: whether the phone's sound is wanted too.
     */
    Format open(int screenW, int screenH, Set<String> mimes, boolean sound) throws IOException;

    /**
     * One access unit in Annex B, captured at {@code captureNanos} (System.nanoTime). {@code config} is the last
     * parameter sets (SPS/PPS, and VPS for HEVC) in Annex B, given with every key frame.
     */
    void video(byte[] annexB, long captureNanos, boolean key, byte[] config) throws IOException;

    /** {@code length} bytes of interleaved 16-bit PCM at the agreed rate, captured at {@code captureNanos}. */
    void audio(byte[] pcm, int length, long captureNanos) throws IOException;

    /** Set once by ScreenCapture before {@link #open}: the sink runs it when the TV asks for a key frame. */
    void onKeyFrameWanted(Runnable ask);

    /** Set once by ScreenCapture before {@link #open}: the sink runs it with a reason when the TV ends the show. */
    void onEnded(Ended why);

    /** Why the TV ended a show (no java.util.function: the APK runs on Android 5.0). */
    interface Ended {
        void ended(String reason);
    }

    /** Ends the show and frees everything; safe to call twice and from any thread. */
    void close();
}
