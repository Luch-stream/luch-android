// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodec;
import android.media.MediaFormat;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * libopus in the process (OpusNative) plays what Android's MediaCodec decoder played: the same Opus packets, from
 * this device's own Opus encoder, decoded by both give chunks of the same lengths (the pre-skip left out of the first
 * ones alike) and the same sound, within a few least significant bits.
 */
@RunWith(AndroidJUnit4.class)
public class OpusNativeTest {
    private static final int RATE = 48000, CHANNELS = 2;

    @Test
    public void decodesAsMediaCodecDoes() throws Exception {
        assertTrue("libluchaudio with libopus", OpusNative.LOADED);
        // Android's own Opus encoder makes the packets: from Android 10.
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29);
        List<byte[]> packets = new ArrayList<>();
        byte[] head = encode(2_000, packets);
        assertTrue("packets: " + packets.size(), packets.size() > 50);

        List<short[]> theirs = mediaCodec(head, packets);
        List<short[]> ours = new ArrayList<>();
        try (OpusNative opus = OpusNative.open(head, RATE)) {
            assertNotNull(opus);
            for (byte[] p : packets) {
                short[] c = opus.decode(p, p.length);
                assertNotNull(c);
                if (c.length > 0) ours.add(c);
            }
        }
        assertEquals("chunks", theirs.size(), ours.size());
        long sum = 0, n = 0;
        int worst = 0;
        double signal = 0;
        for (int i = 0; i < ours.size(); i++) {
            assertEquals("chunk " + i, theirs.get(i).length, ours.get(i).length);
            for (int j = 0; j < ours.get(i).length; j++) {
                int d = Math.abs(theirs.get(i)[j] - ours.get(i)[j]);
                worst = Math.max(worst, d);
                sum += (long) d * d;
                signal += (double) theirs.get(i)[j] * theirs.get(i)[j];
                n++;
            }
        }
        double snr = 10 * Math.log10(signal / Math.max(1, sum));
        android.util.Log.i("OpusNativeTest", n + " samples, worst difference " + worst + ", SNR " + snr + " dB");
        assertTrue("the same sound: worst " + worst + ", SNR " + snr, worst <= 64 && (sum == 0 || snr > 60));
    }

    @Test
    public void readsOnlyWhatItDecodes() {
        byte[] head = AudioFeed.opusHead();
        assertTrue(OpusNative.readable(head));
        byte[] surround = head.clone();
        surround[18] = 1;
        assertNull("mapping family 1: MediaCodec's", OpusNative.open(surround, RATE));
        byte[] six = head.clone();
        six[9] = 6;
        assertNull(OpusNative.open(six, RATE));
        assertNull(OpusNative.open(new byte[]{1, 2, 3}, RATE));
        try (OpusNative opus = OpusNative.open(head, RATE)) {
            assertNotNull(opus);
            assertNull("not Opus", opus.decode(new byte[]{(byte) 0xff, (byte) 0xff, (byte) 0xff}, 3));
            assertNull("an empty packet is no loss to conceal", opus.decode(new byte[0], 0));
            assertNull(opus.decode(new byte[4], 9));
        }
    }

    /** {@code ms} of a sweep with noise through this device's Opus encoder: its packets into {@code out}, its head. */
    private static byte[] encode(int ms, List<byte[]> out) throws Exception {
        MediaFormat f = MediaFormat.createAudioFormat("audio/opus", RATE, CHANNELS);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 128_000);
        MediaCodec enc = MediaCodec.createEncoderByType("audio/opus");
        enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        enc.start();
        int total = RATE * ms / 1000, fed = 0;
        java.util.Random noise = new java.util.Random(7);
        byte[] head = null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean ended = false;
        long until = System.nanoTime() + 20_000_000_000L;
        while (!ended && System.nanoTime() < until) {
            int in = enc.dequeueInputBuffer(1_000);
            if (in >= 0) {
                ByteBuffer b = enc.getInputBuffer(in).order(ByteOrder.LITTLE_ENDIAN);
                b.clear();
                int frames = Math.min(960, total - fed);
                for (int i = 0; i < frames; i++, fed++) {
                    double t = fed / (double) RATE;
                    double v = 0.4 * Math.sin(2 * Math.PI * (200 + 3000 * t) * t) + 0.05 * noise.nextGaussian();
                    short s = (short) Math.max(-32768, Math.min(32767, v * 32767));
                    b.putShort(s).putShort((short) -s);
                }
                enc.queueInputBuffer(in, 0, frames * 4, fed * 1_000_000L / RATE,
                        fed >= total ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
            }
            int o;
            while ((o = enc.dequeueOutputBuffer(info, 1_000)) >= 0) {
                ByteBuffer b = enc.getOutputBuffer(o);
                byte[] p = new byte[info.size];
                b.position(info.offset);
                b.get(p);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    if (head == null && p.length >= 19 && p[0] == 'O') head = p;
                    else if (head == null) head = headOf(p);
                } else if (p.length > 0) {
                    out.add(p);
                }
                ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                enc.releaseOutputBuffer(o, false);
            }
        }
        enc.stop();
        enc.release();
        if (head == null) head = AudioFeed.opusHead();
        return head;
    }

    /** The OpusHead in a codec config that carries more (Android's encoder may put its CSD markers around it). */
    private static byte[] headOf(byte[] config) {
        for (int i = 0; i + 19 <= config.length; i++) {
            if (config[i] == 'O' && new String(config, i, 8, java.nio.charset.StandardCharsets.US_ASCII).equals("OpusHead")) {
                return java.util.Arrays.copyOfRange(config, i, i + 19);
            }
        }
        return null;
    }

    /** The packets through MediaCodec's decoder as MirrorSession configures it: its non-empty outputs, in order. */
    private static List<short[]> mediaCodec(byte[] head, List<byte[]> packets) throws Exception {
        MediaFormat f = MediaFormat.createAudioFormat("audio/opus", RATE, CHANNELS);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(head));
        f.setByteBuffer("csd-1", le(MirrorSession.preSkipNs(head)));
        f.setByteBuffer("csd-2", le(80_000_000L));
        MediaCodec dec = MediaCodec.createDecoderByType("audio/opus");
        dec.configure(f, null, null, 0);
        dec.start();
        List<short[]> out = new ArrayList<>();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int next = 0;
        boolean ended = false;
        long until = System.nanoTime() + 20_000_000_000L;
        while (!ended && System.nanoTime() < until) {
            if (next <= packets.size()) {
                int in = dec.dequeueInputBuffer(1_000);
                if (in >= 0) {
                    ByteBuffer b = dec.getInputBuffer(in);
                    b.clear();
                    if (next < packets.size()) {
                        b.put(packets.get(next));
                        dec.queueInputBuffer(in, 0, packets.get(next).length, next * 20_000L, 0);
                    } else {
                        dec.queueInputBuffer(in, 0, 0, next * 20_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    }
                    next++;
                }
            }
            int o;
            while ((o = dec.dequeueOutputBuffer(info, 1_000)) >= 0) {
                if (info.size > 0) {
                    ByteBuffer b = dec.getOutputBuffer(o);
                    short[] c = new short[info.size / 2];
                    b.position(info.offset);
                    b.order(ByteOrder.nativeOrder()).asShortBuffer().get(c);
                    out.add(c);
                }
                ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                dec.releaseOutputBuffer(o, false);
            }
        }
        dec.stop();
        dec.release();
        return out;
    }

    private static ByteBuffer le(long v) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        b.putLong(v).flip();
        return b;
    }
}
