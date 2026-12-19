// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * CastSound with Android's own encoders: Opus (Android 10+, in 20 ms frames: the MediaCodec encoder has no 5 ms
 * frames as luchd's opusenc) or AAC-LC (every Android), each frame of the latter given its ADTS header. The pts of a
 * frame is what MediaCodec gives it, counted on from the input's: the capture clock. Not run by the JVM tests.
 */
final class CastSoundCodec implements CastSound {
    static final String AAC_CODEC = MediaFormat.MIMETYPE_AUDIO_AAC;

    static final Factory FACTORY = new Factory() {
        @Override
        public boolean has(String mime) {
            try {
                return Sender.encoderFor(codecMime(mime)) != null;
            } catch (RuntimeException e) {
                return false;
            }
        }

        @Override
        public CastSound open(String mime, int rate, int channels, int bps) throws IOException {
            return new CastSoundCodec(mime, rate, channels, bps);
        }
    };

    private static String codecMime(String mime) {
        return CastOffer.AAC.equals(mime) ? AAC_CODEC : mime;
    }

    private final MediaCodec codec;
    private final boolean aac;
    /** PCM bytes in a millisecond: 192 at 48 kHz stereo. */
    private final int bytesPerMs;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    private CastSoundCodec(String mime, int rate, int channels, int bps) throws IOException {
        aac = CastOffer.AAC.equals(mime);
        bytesPerMs = Math.max(1, rate * channels * 2 / 1000);
        MediaFormat f = MediaFormat.createAudioFormat(codecMime(mime), rate, channels);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bps);
        if (aac) f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024);
        MediaCodec c = null;
        try {
            c = MediaCodec.createEncoderByType(codecMime(mime));
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            c.start();
        } catch (IOException | RuntimeException e) {
            if (c != null) c.release();
            throw new IOException("no " + mime + " encoder", e);
        }
        codec = c;
    }

    @Override
    public List<Frame> push(byte[] pcm, int length, long ptsUs) throws IOException {
        List<Frame> out = new ArrayList<>();
        try {
            int at = 0;
            while (at < length) {
                int in = codec.dequeueInputBuffer(10_000);
                if (in < 0) {
                    drain(out);
                    continue;
                }
                ByteBuffer b = codec.getInputBuffer(in);
                b.clear();
                int n = Math.min(b.remaining(), length - at);
                b.put(pcm, at, n);
                codec.queueInputBuffer(in, 0, n, ptsUs + at * 1000L / bytesPerMs, 0);
                at += n;
                drain(out);
            }
        } catch (RuntimeException e) {
            throw new IOException("sound encoder", e);
        }
        return out;
    }

    private void drain(List<Frame> out) {
        int o;
        while ((o = codec.dequeueOutputBuffer(info, 0)) >= 0 || o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (o < 0) continue;
            ByteBuffer b = codec.getOutputBuffer(o);
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0 && b != null) {
                byte[] raw = new byte[info.size];
                b.position(info.offset);
                b.get(raw, 0, info.size);
                out.add(new Frame(aac ? CastAac.framed(raw, 0, raw.length) : raw, info.presentationTimeUs));
            }
            codec.releaseOutputBuffer(o, false);
        }
    }

    @Override
    public void close() {
        try {
            codec.stop();
        } catch (RuntimeException ignored) {
            // released anyway
        }
        codec.release();
    }
}
