// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * The phone's AAC-LC encoder (MediaCodec, 48 kHz stereo, 128 kbit/s) for DlnaScreen's live stream: raw frames out,
 * each given its ADTS header (DlnaLive.adtsHeader) as a DLNA player wants them in MPEG-TS. Not run in the JVM tests;
 * the header and the mux are.
 */
final class AacEncoder implements DlnaScreen.Aac {
    private static final String TAG = LuchService.TAG;
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    private AacEncoder(MediaCodec codec) {
        this.codec = codec;
    }

    /** One, or null where the phone has no AAC encoder. */
    static DlnaScreen.Aac make() {
        MediaCodec c = null;
        try {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 128_000);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024);
            c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            c.start();
            return new AacEncoder(c);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "dlna screen: no AAC encoder (" + e.getClass().getSimpleName() + "), no sound");
            if (c != null) c.release();
            return null;
        }
    }

    @Override
    public synchronized void push(byte[] pcm, int len, long ptsUs, Frames out) {
        int off = 0;
        while (off < len) {
            int in = codec.dequeueInputBuffer(10_000);
            if (in < 0) break;   // the encoder is full: this piece of sound is dropped, not the stream held up
            ByteBuffer b = codec.getInputBuffer(in);
            if (b == null) break;
            b.clear();
            int n = Math.min(b.remaining(), len - off);
            b.put(pcm, off, n);
            long t = ptsUs + (off / 4) * 1_000_000L / 48_000;
            codec.queueInputBuffer(in, 0, n, t, 0);
            off += n;
        }
        while (true) {
            int o = codec.dequeueOutputBuffer(info, 0);
            if (o < 0) return;
            ByteBuffer b = codec.getOutputBuffer(o);
            boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            if (b != null && !config && info.size > 0) {
                byte[] frame = new byte[7 + info.size];
                System.arraycopy(DlnaLive.adtsHeader(info.size), 0, frame, 0, 7);
                b.position(info.offset);
                b.get(frame, 7, info.size);
                out.frame(frame, 0, frame.length, info.presentationTimeUs);
            }
            codec.releaseOutputBuffer(o, false);
        }
    }

    @Override
    public synchronized void close() {
        try {
            codec.stop();
        } catch (RuntimeException ignored) {
            // already
        }
        codec.release();
    }
}
