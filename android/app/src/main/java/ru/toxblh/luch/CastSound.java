// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.util.List;

/**
 * The sound of a Cast Streaming show, encoded on the phone from ScreenSink's PCM (48 kHz stereo, 16-bit) as luchd's
 * offer has it: Opus where the TV takes it, else AAC-LC with an ADTS header on every frame (luchd's aac.rs: raw AAC
 * crashed real receivers). {@link CastSoundCodec} is Android's MediaCodec; the JVM tests give a fake. Plain Java.
 */
interface CastSound {
    /** One encoded frame and the pts (µs, capture clock) of its first sample. */
    final class Frame {
        final byte[] data;
        final long ptsUs;

        Frame(byte[] data, long ptsUs) {
            this.data = data;
            this.ptsUs = ptsUs;
        }
    }

    /** {@code length} bytes of PCM whose first sample was captured at {@code ptsUs}; the frames that came out. */
    List<Frame> push(byte[] pcm, int length, long ptsUs) throws IOException;

    void close();

    /** Makes the encoders: which codecs this phone has, and one of them opened. */
    interface Factory {
        /** "audio/opus" (CastOffer.OPUS) or "audio/aac" (CastOffer.AAC). */
        boolean has(String mime);

        CastSound open(String mime, int rate, int channels, int bps) throws IOException;
    }

    /** No sound at all. */
    Factory NONE = new Factory() {
        @Override
        public boolean has(String mime) {
            return false;
        }

        @Override
        public CastSound open(String mime, int rate, int channels, int bps) throws IOException {
            throw new IOException("no sound encoder");
        }
    };
}
