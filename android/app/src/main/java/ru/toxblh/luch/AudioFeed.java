// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Process;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The sound this device plays (a video in the gallery, music) goes to the receiver with the picture: captured with the same
 * MediaProjection (Android 10+), Opus-encoded in 20 ms packets or raw 16-bit PCM in 5 ms frames (no encoder, no codec
 * delay, for a receiver that lists it first or has no Opus), sent as PROTOCOL.md section 4 says. While it runs the
 * phone's own media volume is turned to zero, so the sound comes out of the TV only; it is put back when the session ends.
 */
final class AudioFeed {
    private static final String TAG = LuchService.TAG;
    static final int RATE = 48000, CHANNELS = 2;
    /** Opus in 20 ms packets; PCM in frames of 5 ms (960 bytes), so that one fits a datagram. */
    private static final int OPUS_MS = 20, PCM_MS = 5;
    private static final String SAVED_VOLUME = "saved_music_volume";

    private final Context context;
    private final MediaProjection projection;
    private final DatagramSocket udp;
    private final InetAddress peer;
    private final boolean muteLocal;
    /** Raw PCM ("audio/pcm") instead of Opus. */
    private final boolean pcm;
    private final int chunkBytes;
    private volatile int port;
    private volatile boolean running;
    private AudioRecord record;
    private MediaCodec encoder;
    private Thread thread;
    private int seq, configSeq;
    private volatile MediaCrypt crypt;
    /** Copies of earlier frames in each packet, for a receiver that reads them (Opus only: PCM's do not fit). */
    private final AudioRed red;

    AudioFeed(Context context, MediaProjection projection, DatagramSocket udp, InetAddress peer, int port, boolean muteLocal,
            boolean pcm, boolean redundant) {
        this.pcm = pcm;
        this.red = redundant && !pcm ? new AudioRed(OPUS_MS) : null;
        this.chunkBytes = chunkBytes(pcm);
        this.context = context;
        this.projection = projection;
        this.udp = udp;
        this.peer = peer;
        this.port = port;
        this.muteLocal = muteLocal;
    }

    /** How long a packet's sound is: the start's frame_ms. */
    static int chunkMs(boolean pcm) {
        return pcm ? PCM_MS : OPUS_MS;
    }

    /** The bytes of capture in one packet: 960 for PCM's 5 ms, the size of the frame itself. */
    static int chunkBytes(boolean pcm) {
        return RATE * CHANNELS * 2 * chunkMs(pcm) / 1000;
    }

    /** Android 10+ and the microphone permission, which playback capture is tied to. */
    static boolean possible(Context context) {
        return Build.VERSION.SDK_INT >= 29
                && context.checkSelfPermission("android.permission.RECORD_AUDIO") == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * The system refused the capture itself: AudioRecord.Builder.build throws UnsupportedOperationException ("could
     * not register audio policy") when the device gives no app its sound (LUCH-3O, Xiaomi on Android 16). The screen
     * goes on without sound; the person is told, and it is no fault of Luch's to report.
     */
    static boolean refusedByPhone(Exception e) {
        // Only the audio policy: the same exception also wraps a format or buffer of ours the system does not take.
        return e instanceof UnsupportedOperationException && e.getMessage() != null
                && e.getMessage().toLowerCase(java.util.Locale.ROOT).contains("audio policy");
    }

    /** Set by {@link #start} when {@link #refusedByPhone} the capture. */
    boolean refused;

    void setPort(int port) {
        this.port = port;
    }

    boolean start() {
        // possible(), spelled out here so that lint sees the checks next to the calls they guard
        if (Build.VERSION.SDK_INT < 29 || context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
            AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            record = new AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg).setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min, chunkBytes(false) * 4)).build();
            if (!pcm) {
                MediaFormat f = MediaFormat.createAudioFormat("audio/opus", RATE, CHANNELS);
                f.setInteger(MediaFormat.KEY_BIT_RATE, 128_000);
                encoder = MediaCodec.createEncoderByType("audio/opus");
                encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoder.start();
            }
        } catch (Exception e) {
            Log.w(TAG, "audio capture not available", e);
            refused = refusedByPhone(e);
            if (!refused) Reports.error(context, "audio capture not available", e, null);
            release();
            return false;
        }
        if (muteLocal) muteLocalVolume();
        running = true;
        thread = new Thread(pcm ? this::pcmLoop : this::loop, "luch-sender-audio");
        thread.start();
        return true;
    }

    void stop() {
        stop(true);
    }

    /** {@code restore}: the phone's volume put back; not when the next session's sound follows at once (a move, 4p). */
    void stop(boolean restore) {
        running = false;
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(500);
            } catch (InterruptedException ignored) {
            }
        }
        release();
        if (restore) restoreVolume(context);
    }

    private void release() {
        try {
            if (record != null) record.release();
        } catch (RuntimeException ignored) {
        }
        record = null;
        try {
            if (encoder != null) {
                encoder.stop();
                encoder.release();
            }
        } catch (RuntimeException ignored) {
        }
        encoder = null;
    }

    @android.annotation.TargetApi(29)   // made only where possible(): Android 10+
    private void loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] packet = new byte[AudioRed.MAX_DATAGRAM + 64];
        long lastConfig = 0;
        try {
            record.startRecording();
            while (running) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastConfig >= 500) {
                    lastConfig = now;
                    send(packet, opusHead(), true, System.nanoTime() / 1000);
                }
                int in = encoder.dequeueInputBuffer(10_000);
                if (in >= 0) {
                    ByteBuffer ib = encoder.getInputBuffer(in);
                    ib.clear();
                    int n = record.read(ib, chunkBytes, AudioRecord.READ_BLOCKING);
                    long pts = System.nanoTime() / 1000 - OPUS_MS * 1000L; // when the first sample of the chunk was played
                    if (n > 0) encoder.queueInputBuffer(in, 0, n, pts, 0);
                    else encoder.queueInputBuffer(in, 0, 0, pts, 0);
                }
                int out;
                while ((out = encoder.dequeueOutputBuffer(info, 0)) >= 0) {
                    ByteBuffer ob = encoder.getOutputBuffer(out);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        byte[] data = new byte[info.size];
                        ob.position(info.offset);
                        ob.get(data, 0, info.size);
                        send(packet, data, false, info.presentationTimeUs);
                    }
                    encoder.releaseOutputBuffer(out, false);
                }
            }
        } catch (Exception e) {
            if (running) {
                Log.w(TAG, "audio feed stopped", e);
                Reports.error(context, "audio feed stopped", e, null);
            }
        }
    }

    /**
     * Raw PCM: each 5 ms read goes out as it is, 16-bit little-endian interleaved (the capture's own format on every
     * Android device), one frame a datagram; no OpusHead.
     */
    @android.annotation.TargetApi(29)   // made only where possible(): Android 10+
    private void pcmLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[] packet = new byte[24 + 1500 + MediaCrypt.TAG_BYTES];
        byte[] frame = new byte[chunkBytes];
        try {
            record.startRecording();
            while (running) {
                int got = 0;
                while (got < frame.length && running) {
                    int n = record.read(frame, got, frame.length - got, AudioRecord.READ_BLOCKING);
                    if (n < 0) throw new java.io.IOException("audio capture read: " + n);
                    if (n == 0) break;
                    got += n;
                }
                if (got < frame.length) continue;
                long pts = System.nanoTime() / 1000 - PCM_MS * 1000L; // when the first sample of the frame was played
                send(packet, frame, false, pts);
            }
        } catch (Exception e) {
            if (running) {
                Log.w(TAG, "audio feed stopped", e);
                Reports.error(context, "audio feed stopped", e, null);
            }
        }
    }

    /**
     * Over TLS the packets are sealed (PROTOCOL.md 4) with this session's key; a cipher apart from the picture's, which
     * is used on another thread. Null on the plain port.
     */
    void setCrypt(MediaCrypt c) {
        crypt = c;
    }

    private void send(byte[] packet, byte[] data, boolean config, long pts) throws java.io.IOException {
        if (data.length > 1500 || port == 0) return;
        MediaCrypt c = crypt;
        int len = c == null ? data.length : data.length + MediaCrypt.TAG_BYTES;
        // Sealed, the OpusHead takes a number of its own too (a nonce is never used twice under one key), from the top
        // half: the frames' own numbers run on without a gap, which the receiver would stand in for as a lost frame.
        int s = !config ? seq++ : c == null ? 0 : 0x80000000 | configSeq++;
        boolean copies = red != null && !config;
        ByteBuffer h = ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN);
        h.put((byte) 2).put((byte) ((config ? 2 : 0) | (copies ? AudioRed.FLAG : 0))).putShort((short) 0).putShort((short) 1).putShort((short) 0)
                .putInt(s).putInt((int) (pts & 0xFFFFFFFFL)).putInt(len).putShort((short) 0)
                .putShort((short) 0);
        byte[] wire = data;
        if (c != null) {
            try {
                wire = c.seal(2, s & 0xFFFFFFFFL, MediaCrypt.aad(packet, 0), data);
            } catch (java.security.GeneralSecurityException e) {
                throw new java.io.IOException(e);
            }
        }
        System.arraycopy(wire, 0, packet, 24, wire.length);
        int n = 24 + wire.length;
        if (copies) n = red.append(packet, n, s & 0xFFFFFFFFL);
        udp.send(new DatagramPacket(packet, n, peer, port));
    }

    /** The 19-byte OpusHead the receiver's decoder starts from: stereo, 48 kHz, the encoder's 6.5 ms of lead-in. */
    static byte[] opusHead() {
        ByteBuffer b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        b.put(new byte[] {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'}).put((byte) 1).put((byte) CHANNELS).putShort((short) 312)
                .putInt(RATE).putShort((short) 0).put((byte) 0);
        return b.array();
    }

    private void muteLocalVolume() {
        muteLocal(context);
    }

    /** The phone's media volume to 0 while its sound goes to a TV, the person's own kept for {@link #restoreVolume}. */
    static void muteLocal(Context context) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        int now = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        // one already kept (a session moved on to another TV, or a crash) is the person's own: not overwritten by 0
        if (SharedPrefs.get(context, SAVED_VOLUME) < 0) SharedPrefs.put(context, SAVED_VOLUME, now); // survives a crash
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
    }

    /** Puts the phone's media volume back after a session (also at the next start, if the app was killed in between). */
    static void restoreVolume(Context context) {
        int saved = SharedPrefs.get(context, SAVED_VOLUME);
        if (saved < 0) return;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0);
        SharedPrefs.put(context, SAVED_VOLUME, -1);
    }

    /** The one small preference this class needs. */
    private static final class SharedPrefs {
        static int get(Context c, String k) {
            return c.getSharedPreferences("luch", Context.MODE_PRIVATE).getInt(k, -1);
        }

        static void put(Context c, String k, int v) {
            c.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putInt(k, v).apply();
        }
    }
}
