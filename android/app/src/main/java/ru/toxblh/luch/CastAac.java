// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/** AAC-LC's ADTS header for a TV with Cast that takes no Opus (luchd's cast_stream/aac.rs {@code adts}). Plain Java. */
final class CastAac {
    /** ADTS's sampling frequency index of 48 kHz. */
    private static final int RATE_INDEX = 3, CHANNELS = 2;

    private CastAac() {
    }

    /** The 7-byte ADTS header (MPEG-4, no CRC, AAC-LC, 48 kHz, stereo) of a raw frame of {@code len} bytes. */
    static byte[] adts(int len) {
        int full = len + 7;
        int profile = 1;   // object type 2 (LC) minus 1
        return new byte[]{
                (byte) 0xff,
                (byte) 0xf1,   // sync, MPEG-4, layer 0, no CRC
                (byte) (profile << 6 | RATE_INDEX << 2 | CHANNELS >> 2),
                (byte) ((CHANNELS & 3) << 6 | full >> 11),
                (byte) (full >> 3),
                (byte) ((full & 7) << 5 | 0x1f),   // buffer fullness 0x7ff: variable rate
                (byte) 0xfc,                       // ... and one raw data block
        };
    }

    /** A raw frame with its ADTS header. */
    static byte[] framed(byte[] raw, int off, int len) {
        byte[] out = new byte[len + 7];
        System.arraycopy(adts(len), 0, out, 0, 7);
        System.arraycopy(raw, off, out, 7, len);
        return out;
    }
}
