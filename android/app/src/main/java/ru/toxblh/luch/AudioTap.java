// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;

/**
 * A copy of everything a session writes into its AudioTrack, as a WAV file, for measuring the sound (tools/audio_check.py
 * finds every click in it). Only in a debug build (the -PluchDev one included), and only while the file
 * {@code files/audio_tap_on} exists: {@code adb shell run-as ru.toxblh.luch.dev touch files/audio_tap_on}. The last
 * session's sound is then {@code files/audio-tap.wav}, at most 15 minutes of it.
 */
final class AudioTap {
    static final String FLAG = "audio_tap_on", FILE = "audio-tap.wav";
    private static final long MAX_SECONDS = 15 * 60;

    private final File file;
    private final OutputStream out;
    private final int rate, channels;
    private final long maxBytes;
    private long bytes;
    private byte[] buf = new byte[0];

    private AudioTap(File file, int rate, int channels) throws IOException {
        this.file = file;
        this.rate = rate;
        this.channels = channels;
        this.maxBytes = MAX_SECONDS * rate * channels * 2;
        out = new BufferedOutputStream(new FileOutputStream(file), 1 << 16);
        out.write(header(0));
    }

    /** A tap for this session's track, or null: a release build, or the flag file is not there. */
    static AudioTap open(Context context, int rate, int channels) {
        if (!BuildConfig.DEBUG || context == null) return null;
        File dir = context.getFilesDir();
        if (!new File(dir, FLAG).exists()) return null;
        try {
            AudioTap t = new AudioTap(new File(dir, FILE), rate, channels);
            Log.i(LuchService.TAG, "audio tap: " + rate + " Hz, " + channels + " ch, into " + FILE);
            return t;
        } catch (IOException e) {
            Log.w(LuchService.TAG, "audio tap", e);
            return null;
        }
    }

    /** {@code frames} frames of interleaved 16-bit PCM from frame {@code from}, as the track took them. */
    void write(short[] pcm, int from, int frames) {
        int n = frames * channels;
        if (n <= 0 || bytes >= maxBytes) return;
        if (buf.length < 2 * n) buf = new byte[2 * n];
        for (int i = 0; i < n; i++) {
            short v = pcm[from * channels + i];
            buf[2 * i] = (byte) v;
            buf[2 * i + 1] = (byte) (v >> 8);
        }
        try {
            out.write(buf, 0, 2 * n);
            bytes += 2 * n;
        } catch (IOException e) {
            bytes = maxBytes;   // the disk is full: stop, the sound goes on
        }
    }

    /** Ends the file: its sizes are written into the header. */
    void close() {
        try {
            out.close();
            try (RandomAccessFile f = new RandomAccessFile(file, "rw")) {
                f.write(header(bytes));
            }
            Log.i(LuchService.TAG, "audio tap: " + bytes / (2 * channels) + " frames written");
        } catch (IOException e) {
            Log.w(LuchService.TAG, "audio tap", e);
        }
    }

    private byte[] header(long data) {
        java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt((int) (36 + data))
                .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) channels).putInt(rate).putInt(rate * channels * 2).putShort((short) (channels * 2))
                .putShort((short) 16).put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt((int) data);
        return h.array();
    }
}
