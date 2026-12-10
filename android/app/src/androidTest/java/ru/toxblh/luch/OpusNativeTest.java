// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.media.MediaCodec;
import android.media.MediaFormat;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * libopus in the process (OpusNative) plays what Android's MediaCodec decoder played: the same Opus packets, from
 * this device's own Opus encoder, decoded by both give chunks of the same lengths (the pre-skip left out of the first
 * ones alike) and the same sound, within a few least significant bits. And Opus as luchd sends it (5 ms frames,
 * restricted low delay, CBR; assets/opus from tools/opus_vectors.sh, made with the APK's own libopus on the host), mono
 * and stereo, with and without the OpusHead's output gain and with a packet lost: bit for bit what that libopus decodes.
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

    // MARK: Opus as luchd sends it (tools/opus_vectors.sh)

    /** 5 ms stereo packets: 240 frames each, the pre-skip left out of the first, the sound bit for bit the host's. */
    @Test
    public void fiveMsStereo() throws Exception {
        vectors("stereo_5ms");
    }

    /** Mono: a mono OpusHead gives one sample a frame, and the sound bit for bit the host's. */
    @Test
    public void fiveMsMono() throws Exception {
        vectors("mono_5ms");
    }

    /** The OpusHead's output gain (-6 dB here) is applied: the sound at half the level, bit for bit the host's. */
    @Test
    public void outputGain() throws Exception {
        for (String name : new String[]{"mono_5ms", "stereo_5ms"}) {
            JSONObject e = expected().getJSONObject(name);
            List<byte[]> packets = packets(name);
            short[] plain = decodeAll(head(e, 0), packets, -1);
            short[] gained = decodeAll(head(e, e.getInt("gain")), packets, -1);
            assertEquals(name + " samples", plain.length, gained.length);
            assertEquals(name + " CRC with gain", e.getLong("crc_gain"), crc(gained));
            double ratio = rms(gained, 0, gained.length) / rms(plain, 0, plain.length);
            assertEquals(name + ": -6 dB is about half the level, got " + ratio, Math.pow(10, -6.0 / 20), ratio, 0.01);
        }
    }

    /**
     * A packet lost on the way (never given to the decoder: the playout stands in for it, sync/Conceal): the packets
     * after it decode whole, 240 frames each, and within 100 ms the sound is the one with no loss again. libopus's own
     * concealment (an empty packet) is not asked for: OpusNative refuses one, as MediaCodec gave nothing for it.
     */
    @Test
    public void aLostPacketIsNoLastingHarm() throws Exception {
        for (String name : new String[]{"mono_5ms", "stereo_5ms"}) {
            JSONObject e = expected().getJSONObject(name);
            int ch = e.getInt("channels"), frame = e.getInt("frame"), lost = e.getInt("lost");
            List<byte[]> packets = packets(name);
            short[] whole = decodeAll(head(e, 0), packets, -1);
            short[] gap = decodeAll(head(e, 0), packets, lost);
            assertEquals(name + " samples with a loss", e.getLong("samples_lost"), gap.length);
            assertEquals(name + " CRC with a loss", e.getLong("crc_lost"), crc(gap));
            // Sample k of the gapped sound after the loss is sample k + frame of the whole one.
            int skip = e.getInt("pre_skip");
            int after = (lost * frame - skip) * ch;          // the gapped sound's first sample after the loss
            int settled = after + 20 * frame * ch;           // 100 ms later
            double noise = 0, signal = 0;
            for (int i = settled; i < gap.length; i++) {
                double d = gap[i] - whole[i + frame * ch];
                noise += d * d;
                signal += (double) whole[i + frame * ch] * whole[i + frame * ch];
            }
            double snr = 10 * Math.log10(signal / Math.max(1, noise));
            assertTrue(name + ": the sound back 100 ms after the loss, SNR " + snr, snr > 40);
            try (OpusNative opus = OpusNative.open(head(e, 0), RATE)) {
                assertNull("no concealment asked of libopus", opus.decode(new byte[0], 0));
            }
        }
    }

    private void vectors(String name) throws Exception {
        assertTrue("libluchaudio with libopus", OpusNative.LOADED);
        JSONObject e = expected().getJSONObject(name);
        int ch = e.getInt("channels"), frame = e.getInt("frame"), skip = e.getInt("pre_skip");
        List<byte[]> packets = packets(name);
        assertEquals(e.getInt("packets"), packets.size());
        short[] all;
        try (OpusNative opus = OpusNative.open(head(e, 0), RATE)) {
            assertNotNull(opus);
            assertEquals(ch, opus.channels());
            List<short[]> chunks = new ArrayList<>();
            for (byte[] p : packets) {
                short[] c = opus.decode(p, p.length);
                assertNotNull(c);
                chunks.add(c);
            }
            assertEquals("the first chunk less the pre-skip", (frame - skip) * ch, chunks.get(0).length);
            for (int i = 1; i < chunks.size(); i++) assertEquals("chunk " + i, frame * ch, chunks.get(i).length);
            all = concat(chunks);
        }
        assertEquals(e.getLong("samples"), all.length);
        assertEquals(name + " CRC", e.getLong("crc"), crc(all));
        // The source: sines at a third of full scale, so about 0.33 / sqrt 2 of it in each channel.
        for (int c = 0; c < ch; c++) {
            double r = rmsOf(all, c, ch) / 32767;
            assertEquals(name + " channel " + c + " level", 0.33 / Math.sqrt(2), r, 0.02);
        }
    }

    private static short[] decodeAll(byte[] head, List<byte[]> packets, int lost) {
        assertTrue("libluchaudio with libopus", OpusNative.LOADED);
        List<short[]> chunks = new ArrayList<>();
        try (OpusNative opus = OpusNative.open(head, RATE)) {
            assertNotNull(opus);
            for (int i = 0; i < packets.size(); i++) {
                if (i == lost) continue;
                short[] c = opus.decode(packets.get(i), packets.get(i).length);
                assertNotNull("packet " + i, c);
                chunks.add(c);
            }
        }
        return concat(chunks);
    }

    /** An OpusHead (RFC 7845 5.1) for {@code e}'s stream: its channels and pre-skip, {@code gain} (Q7.8 dB). */
    private static byte[] head(JSONObject e, int gain) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        b.put("OpusHead".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).put((byte) 1)
                .put((byte) e.getInt("channels")).putShort((short) e.getInt("pre_skip")).putInt(RATE)
                .putShort((short) gain).put((byte) 0);
        return b.array();
    }

    private static JSONObject expected() throws Exception {
        return new JSONObject(new String(asset("opus/expected.json"), java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Each packet: its length (16-bit little-endian), then its bytes. */
    private static List<byte[]> packets(String name) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(asset("opus/" + name + ".bin")).order(ByteOrder.LITTLE_ENDIAN);
        List<byte[]> out = new ArrayList<>();
        while (b.remaining() >= 2) {
            byte[] p = new byte[b.getShort() & 0xffff];
            b.get(p);
            out.add(p);
        }
        return out;
    }

    private static byte[] asset(String path) throws Exception {
        try (java.io.InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open(path)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static short[] concat(List<short[]> chunks) {
        int n = 0;
        for (short[] c : chunks) n += c.length;
        short[] out = new short[n];
        int at = 0;
        for (short[] c : chunks) {
            System.arraycopy(c, 0, out, at, c.length);
            at += c.length;
        }
        return out;
    }

    /** CRC-32 of the samples as 16-bit little-endian, as tools/opus_vectors.c sums them. */
    private static long crc(short[] s) {
        ByteBuffer b = ByteBuffer.allocate(s.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short v : s) b.putShort(v);
        CRC32 c = new CRC32();
        c.update(b.array());
        return c.getValue();
    }

    private static double rms(short[] s, int from, int to) {
        double sum = 0;
        for (int i = from; i < to; i++) sum += (double) s[i] * s[i];
        return Math.sqrt(sum / Math.max(1, to - from));
    }

    private static double rmsOf(short[] s, int channel, int channels) {
        double sum = 0;
        int n = 0;
        for (int i = channel; i < s.length; i += channels, n++) sum += (double) s[i] * s[i];
        return Math.sqrt(sum / Math.max(1, n));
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
