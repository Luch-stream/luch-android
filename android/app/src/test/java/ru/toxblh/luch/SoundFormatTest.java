// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.json.JSONArray;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** The receiver's side of raw PCM sound (PROTOCOL.md 4 and 5): what hw.audio lists, and how a packet is read. */
public class SoundFormatTest {
    private static final Set<String> DECODERS = new HashSet<>(Arrays.asList(
            "audio/mp4a-latm", "audio/opus", "audio/flac", "audio/mpeg"));

    @Test
    public void opusFirstThenPcmThenTheRest() throws Exception {
        assertEquals(new JSONArray(Arrays.asList("audio/opus", "audio/pcm", "audio/flac", "audio/mp4a-latm",
                "audio/mpeg")).toString(), Caps.soundFormats(DECODERS, false).toString());
    }

    @Test
    public void pcmFirstWhenThePersonChoseIt() throws Exception {
        JSONArray l = Caps.soundFormats(DECODERS, true);
        assertEquals("audio/pcm", l.getString(0));
        assertEquals("audio/opus", l.getString(1));
    }

    @Test
    public void withoutAnOpusDecoderPcmAlone() throws Exception {
        JSONArray l = Caps.soundFormats(new HashSet<>(Arrays.asList("audio/mpeg")), false);
        assertEquals(new JSONArray(Arrays.asList("audio/pcm", "audio/mpeg")).toString(), l.toString());
    }

    @Test
    public void aPcmPacketIsLittleEndianInterleavedWholeFrames() {
        // Two stereo frames, (1, -2) and (256, 32767), and a stray byte that is no frame.
        byte[] data = {1, 0, (byte) 0xfe, (byte) 0xff, 0, 1, (byte) 0xff, 0x7f, 9};
        assertArrayEquals(new short[] {1, -2, 256, 32767}, MirrorSession.pcmChunk(data, data.length, 2));
        assertArrayEquals(new short[] {1, -2}, MirrorSession.pcmChunk(data, 7, 2));
        assertEquals(0, MirrorSession.pcmChunk(data, 3, 2).length);
    }

    @Test
    public void fiveMillisecondsAre960BytesAndFitOneDatagram() {
        short[] s = MirrorSession.pcmChunk(new byte[960], 960, 2);
        assertEquals(480, s.length);
        // Sealed (16-byte tag) it still fits one shard: one frame, one datagram.
        assertEquals(true, 960 + MediaCrypt.TAG_BYTES <= MirrorSession.SHARD);
    }
}
