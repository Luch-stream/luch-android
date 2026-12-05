// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.os.Build;

/**
 * An AAudio output stream for the session's sound (libluchaudio, src/main/cpp): asked for low latency and, where
 * asked, exclusive use of the output, which on a device with MMAP skips the mixer and the HAL's own buffering. Used
 * by default where the shared stream is MMAP; a test may ask for another output ({@link #wanted()}). AudioTrack is
 * the place to fall back to when no stream opens, it is not MMAP, or none opens exclusive when that was asked.
 */
final class AAudioSink {
    /** AAudio's sharing modes, and its low-latency performance mode. */
    static final int EXCLUSIVE = 0, SHARED = 1, LOW_LATENCY = 12;
    /** AAUDIO_STREAM_STATE_DISCONNECTED, and the error a write returns then (AAUDIO_ERROR_DISCONNECTED). */
    static final int STATE_DISCONNECTED = 13, ERROR_DISCONNECTED = -899;
    private static final boolean LOADED = load();

    final long handle;
    final int sharing, performance, burst, capacity, rate;
    /** 1 MMAP, 0 not, -1 not told (AAudioStream_isMMapUsed is not exported). */
    final int mmap;
    private final int channels;
    private final long[] ts = new long[2];

    private AAudioSink(long handle, int channels) {
        this.handle = handle;
        this.channels = channels;
        int[] v = new int[7];
        info(handle, v);
        sharing = v[0];
        performance = v[1];
        burst = v[2];
        capacity = v[3];
        rate = v[5];
        mmap = v[6];
    }

    private static boolean load() {
        try {
            System.loadLibrary("luchaudio");
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** AAudio and libluchaudio are there (Android 8 and later). */
    static boolean available() {
        return Build.VERSION.SDK_INT >= 26 && LOADED;
    }

    /**
     * The output a test asked for with {@code adb shell setprop debug.luch.audio_out aaudio} (exclusive),
     * {@code aaudio-shared} or {@code audiotrack}: "" for the default (a shared stream where it is MMAP). Read through getprop, which every app may run.
     */
    static String wanted() {
        if (Build.VERSION.SDK_INT < 26 || !LOADED) return "";
        try {
            Process p = new ProcessBuilder("getprop", "debug.luch.audio_out").redirectErrorStream(true).start();
            byte[] b = new byte[64];
            int n = p.getInputStream().read(b);
            p.destroy();
            return n <= 0 ? "" : new String(b, 0, n, "US-ASCII").trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * A stream of 16-bit PCM at {@code rate}, or null: none opens, or {@code exclusive} was asked and the system gave
     * a shared one. {@code why} gets what happened, for the log.
     */
    static AAudioSink open(int rate, int channels, boolean exclusive, StringBuilder why) {
        int[] err = new int[1];
        long h = open(rate, channels, exclusive, err);
        if (h == 0) {
            why.append("AAudio did not open (").append(err[0]).append(")");
            return null;
        }
        AAudioSink s = new AAudioSink(h, channels);
        if (exclusive && s.sharing != EXCLUSIVE) {
            why.append("AAudio gave a shared stream, not exclusive");
            close(h);
            return null;
        }
        if (s.rate != rate) {
            why.append("AAudio opened at ").append(s.rate).append(" Hz, not ").append(rate);
            close(h);
            return null;
        }
        return s;
    }

    /**
     * Frames taken from {@code pcm} at frame {@code from}, without blocking; below zero an AAudio error
     * ({@link #ERROR_DISCONNECTED} once the route changed: the stream plays nothing more and must be opened again).
     */
    int write(short[] pcm, int from, int frames) {
        return write(handle, pcm, from * channels, frames);
    }

    /** Whether the route it played to is gone (a device plugged in or out): it must be closed and another opened. */
    boolean disconnected() {
        return state(handle) == STATE_DISCONNECTED;
    }

    /** {frame, System.nanoTime} of the frame heard at that time, or false. */
    boolean timestamp(android.media.AudioTimestamp out) {
        if (!timestamp(handle, ts)) return false;
        out.framePosition = ts[0];
        out.nanoTime = ts[1];
        return true;
    }

    long framesRead() {
        return framesRead(handle);
    }

    int xruns() {
        return Math.max(0, xruns(handle));
    }

    /** The frames it uses now (AAudio rounds to its bursts). */
    int setBuffer(int frames) {
        int n = setBufferSize(handle, frames);
        return n > 0 ? n : frames;
    }

    void start() {
        start(handle);
    }

    void release() {
        close(handle);
    }

    /** What the system gave, for the log. */
    String describe() {
        return "AAudio " + (sharing == EXCLUSIVE ? "exclusive" : "shared") + ", "
                + (performance == LOW_LATENCY ? "low latency" : "performance mode " + performance) + ", MMAP "
                + (mmap < 0 ? "not told" : mmap == 1 ? "yes" : "no") + ", burst " + burst + " frames, capacity "
                + capacity;
    }

    private static native long open(int rate, int channels, boolean exclusive, int[] err);

    private static native void info(long h, int[] out);

    private static native int write(long h, short[] pcm, int fromShort, int frames);

    private static native boolean timestamp(long h, long[] out);

    private static native long framesRead(long h);

    private static native int xruns(long h);

    private static native int setBufferSize(long h, int frames);

    private static native int state(long h);

    private static native int start(long h);

    private static native void close(long h);
}
