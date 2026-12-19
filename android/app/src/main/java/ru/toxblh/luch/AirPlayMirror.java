// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The bytes of AirPlay screen mirroring, as luch-linux's airplay/screen.rs and rtp.rs write them (tvpipe's sender
 * spec, the "HAP profile"), byte for byte: the latency profiles, the TV's canvas, the picture's 128-byte headers, the
 * avcC and hvc1 codec packets, the picture's key from the pairing ({@code DataStream-Salt<id>}) and its
 * ChaCha20-Poly1305 frames, verbatim ALAC, the sealed sound packets, the syncs and the resend answers, and the times
 * on our NTP clock. {@link AirPlayScreen} is the session that sends them. Plain Java, JVM-tested against luchd's and
 * tvpipe's vectors ({@code AirPlayMirrorTest}).
 */
final class AirPlayMirror {
    private AirPlayMirror() {
    }

    // ---------- the latency profile ----------

    /** How far ahead of its capture each picture and sound is played (tvpipe §2.7). */
    static final class Latency {
        final String name;
        final int videoMs, audioMs;
        /** The sound's buffer is latencyMin too (LG TVs, which ignore the syncs' lead). */
        final boolean fixedAudio;

        Latency(String name, int videoMs, int audioMs, boolean fixedAudio) {
            this.name = name;
            this.videoMs = videoMs;
            this.audioMs = audioMs;
            this.fixedAudio = fixedAudio;
        }

        /**
         * {@code asked} "low", "normal", "wireless", a number of ms, or "" / "auto": "normal" on a wire, "wireless"
         * over Wi-Fi; an LG TV with sound 300 ms for both (as luchd's Latency::pick).
         */
        static Latency pick(String asked, boolean wireless, boolean lg, boolean audio) {
            String a = asked == null ? "" : asked.trim();
            switch (a) {
                case "low": return new Latency("low", 40, 50, lg);
                case "normal": return new Latency("normal", 75, 85, lg);
                case "wireless": return new Latency("wireless", 100, 170, lg);
                default: break;
            }
            if (!a.isEmpty() && a.matches("[0-9]+")) {
                long ms;
                try {
                    ms = Long.parseLong(a);
                } catch (NumberFormatException tooBig) {
                    ms = 2000;
                }
                int c = (int) Math.max(5, Math.min(2000, ms));
                return new Latency("fixed", c, c, lg);
            }
            if (lg && audio) return new Latency("lg", 300, 300, lg);
            if (wireless) return new Latency("wireless", 100, 170, lg);
            return new Latency("normal", 75, 85, lg);
        }

        /** The sound's lead in samples (truncated, as Apple's senders do). */
        int audioSamples() {
            return (int) ((long) audioMs * RATE / 1000);
        }
    }

    // ---------- the TV's screen ----------

    /** The TV's screen as its /info {@code displays} says (tvpipe §2.6). */
    static final class Canvas {
        final int width, height, maxWidth, maxHeight, maxFps;

        Canvas(int width, int height, int maxWidth, int maxHeight, int maxFps) {
            this.width = width;
            this.height = height;
            this.maxWidth = maxWidth;
            this.maxHeight = maxHeight;
            this.maxFps = maxFps;
        }

        /** From an /info dictionary; without {@code displays}, 1920x1080 or 1280x720 by feature 28. */
        static Canvas of(Map<String, Object> info, long features) {
            Map<?, ?> d = firstDisplay(info);
            int w = num(d, "widthPixels"), h = num(d, "heightPixels");
            if (w <= 0 || h <= 0) {
                w = num(d, "width");
                h = num(d, "height");
            }
            if (w <= 0 || h <= 0) {
                boolean hd = OtherTv.bit(features, 28);
                w = hd ? 1920 : 1280;
                h = hd ? 1080 : 720;
            }
            int mw = num(d, "widthPixelsMax"), mh = num(d, "heightPixelsMax");
            if (mw <= 0 || mh <= 0) {
                mw = w;
                mh = h;
            }
            int fps = num(d, "maxFPS");
            return new Canvas(w, h, mw, mh, fps > 0 ? fps : 30);
        }

        /** Whether /info said anything of the screen. */
        static boolean known(Map<String, Object> info) {
            return firstDisplay(info) != null;
        }

        /**
         * The size to encode at: the screen's, or the larger of it and the decoder's maximum when that is no more than
         * 1080p; {@code askedW}x{@code askedH} (0: none) when it fits, else scaled into it. Even sides.
         */
        int[] size(int askedW, int askedH) {
            int w = width, h = height;
            if (maxWidth <= 1920 && maxHeight <= 1080) {
                w = Math.max(w, maxWidth);
                h = Math.max(h, maxHeight);
            }
            if (askedW > 0 && askedH > 0) {
                if (askedW <= w && askedH <= h) {
                    w = askedW;
                    h = askedH;
                } else {
                    double k = Math.min(w / (double) askedW, h / (double) askedH);
                    w = (int) Math.round(askedW * k);
                    h = (int) Math.round(askedH * k);
                }
            }
            return new int[] {w & ~1, h & ~1};
        }

        private static Map<?, ?> firstDisplay(Map<String, Object> info) {
            Object a = info == null ? null : info.get("displays");
            if (!(a instanceof List) || ((List<?>) a).isEmpty()) return null;
            Object d = ((List<?>) a).get(0);
            return d instanceof Map ? (Map<?, ?>) d : null;
        }

        private static int num(Map<?, ?> d, String k) {
            Object v = d == null ? null : d.get(k);
            return v instanceof Number && ((Number) v).longValue() > 0 ? (int) ((Number) v).longValue() : 0;
        }
    }

    // ---------- our clock ----------

    /** NTP seconds from 1900 to 1970. */
    static final long NTP_UNIX_SECS = 2_208_988_800L;

    /** Our clock as the TV sees it: NTP time moving with System.nanoTime from where the wall clock was at the start. */
    static final class Clock {
        final long startNanos, startNtp;

        Clock() {
            this(System.nanoTime(), System.currentTimeMillis());
        }

        Clock(long startNanos, long wallMs) {
            this.startNanos = startNanos;
            this.startNtp = ntp(wallMs / 1000 + NTP_UNIX_SECS, (wallMs % 1000) * 1_000_000L);
        }

        /** The NTP time of {@code nanos} (System.nanoTime), 32.32 seconds. */
        long at(long nanos) {
            long d = nanos - startNanos;
            return d >= 0 ? startNtp + dur(d) : startNtp - dur(-d);
        }

        long now() {
            return at(System.nanoTime());
        }

        static long ntp(long secs, long nanos) {
            return secs << 32 | (nanos << 32) / 1_000_000_000L;
        }

        static long dur(long nanos) {
            return ntp(nanos / 1_000_000_000L, nanos % 1_000_000_000L);
        }
    }

    /**
     * The time a picture captured at {@code nanos} is shown at: our clock (without the NTP era, tvpipe §7.3) plus
     * {@code leadMs}, in 32.32 seconds.
     */
    static long pictureTime(Clock clock, long nanos, long leadMs) {
        return clock.at(nanos) - (NTP_UNIX_SECS << 32) + Clock.dur(leadMs * 1_000_000L);
    }

    // ---------- the picture's packets ----------

    static final int HEADER = 128;
    static final String AVC = "video/avc", HEVC = "video/hevc";

    private static void le32(byte[] b, int at, long v) {
        for (int i = 0; i < 4; i++) b[at + i] = (byte) (v >>> (8 * i));
    }

    private static void le64(byte[] b, int at, long v) {
        for (int i = 0; i < 8; i++) b[at + i] = (byte) (v >>> (8 * i));
    }

    /** The codec packet's header (type 1): the encoded size in three places, no rectangle origin. */
    static byte[] codecHeader(int payload, long time, int w, int h, String mime) {
        byte[] b = new byte[HEADER];
        le32(b, 0, payload);
        b[4] = 0x01;
        b[6] = (byte) (HEVC.equals(mime) ? 0x1e : 0x16);
        b[7] = 0x01;
        le64(b, 8, time);
        for (int at : new int[] {16, 40, 56}) {
            le32(b, at, Float.floatToIntBits((float) w));
            le32(b, at + 4, Float.floatToIntBits((float) h));
        }
        return b;
    }

    /** A frame's header (type 0): its sealed length, whether it holds an IDR, its time. */
    static byte[] frameHeader(int sealedLen, boolean idr, long time) {
        byte[] b = new byte[HEADER];
        le32(b, 0, sealedLen);
        b[5] = (byte) (idr ? 0x10 : 0);
        le64(b, 8, time);
        return b;
    }

    /** The heartbeat sent each second (type 2). */
    static byte[] heartbeat() {
        byte[] b = new byte[HEADER];
        b[4] = 0x02;
        b[6] = 0x1e;
        return b;
    }

    /** The picture's key: HKDF-SHA512 of the pairing's secret with "DataStream-Salt" and the stream's id (below 2^63). */
    static byte[] pictureKey(byte[] secret, long streamId) {
        return Hap.derive("DataStream-Salt" + streamId, "DataStream-Output-Encryption-Key", secret);
    }

    /** How a session's frames are keyed: from the pairing (ChaCha20-Poly1305) or the old way (FairPlay's AES-CTR). */
    interface Sealer {
        /** The header and the access unit, ready to write. */
        byte[] frame(boolean idr, long time, byte[] plain);
    }

    /** ChaCha20-Poly1305, the nonce a counter of frames from 0, the header (with the sealed length) as AAD. */
    static final class FrameSeal implements Sealer {
        private final byte[] key;
        private long n;

        FrameSeal(byte[] key) {
            this.key = key;
        }

        @Override
        public byte[] frame(boolean idr, long time, byte[] plain) {
            byte[] h = frameHeader(plain.length + Hap.TAG, idr, time);
            byte[] sealed = Hap.seal(key, Hap.counter(n++), h, plain);
            byte[] out = new byte[HEADER + sealed.length];
            System.arraycopy(h, 0, out, 0, HEADER);
            System.arraycopy(sealed, 0, out, HEADER, sealed.length);
            return out;
        }
    }

    /** The NAL units of an Annex-B access unit, without their start codes, as [offset, end] pairs. */
    static List<int[]> nalUnits(byte[] b) {
        List<Integer> starts = new ArrayList<>();
        int i = 0;
        while (i + 3 <= b.length) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) {
                starts.add(i + 3);
                i += 3;
            } else {
                i++;
            }
        }
        List<int[]> out = new ArrayList<>();
        for (int k = 0; k < starts.size(); k++) {
            int s = starts.get(k);
            int e = k + 1 < starts.size() ? starts.get(k + 1) - 3 : b.length;
            // a four-byte start code leaves a zero at the end of the unit before it; trailing zeros are no data either
            while (e > s && b[e - 1] == 0) e--;
            if (e > s) out.add(new int[] {s, e});
        }
        return out;
    }

    /** The AVCDecoderConfigurationRecord of one SPS and one PPS, 4-byte lengths, with Apple's 4-byte trailer. */
    static byte[] avcc(byte[] sps, byte[] pps) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(1);
        b.write(sps[1]);
        b.write(sps[2]);
        b.write(sps[3]);
        b.write(0xff);
        b.write(0xe1);
        be16(b, sps.length);
        b.write(sps, 0, sps.length);
        b.write(1);
        be16(b, pps.length);
        b.write(pps, 0, pps.length);
        b.write(2);
        b.write(0);
        b.write(0);
        b.write(0);
        return b.toByteArray();
    }

    private static void be16(ByteArrayOutputStream b, int v) {
        b.write(v >>> 8);
        b.write(v);
    }

    private static void be32(ByteArrayOutputStream b, long v) {
        b.write((int) (v >>> 24));
        b.write((int) (v >>> 16));
        b.write((int) (v >>> 8));
        b.write((int) v);
    }

    /** A NAL unit's payload without its emulation-prevention bytes (00 00 03). */
    static byte[] rbsp(byte[] nal) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(nal.length);
        int zeros = 0;
        for (byte x : nal) {
            if (zeros >= 2 && x == 3) {
                zeros = 0;
                continue;
            }
            zeros = x == 0 ? zeros + 1 : 0;
            out.write(x);
        }
        return out.toByteArray();
    }

    /** The HEVCDecoderConfigurationRecord of one VPS, SPS and PPS; null for an SPS too short. */
    static byte[] hvcc(byte[] vps, byte[] sps, byte[] pps) {
        byte[] r = rbsp(sps);
        if (r.length < 15) return null;
        int subLayers = ((r[2] >> 1) & 7) + 1;
        int nesting = r[2] & 1;
        int profileIdc = r[3] & 0x1f;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(1);
        b.write(r, 3, 12);
        b.write(0xf0);
        b.write(0x00);
        b.write(0xfc);
        b.write(0xfd);
        int depth = profileIdc == 2 ? 2 : 0;
        b.write(0xf8 | depth);
        b.write(0xf8 | depth);
        b.write(0);
        b.write(0);
        b.write(subLayers << 3 | nesting << 2 | 3);
        b.write(3);
        byte[][] nals = {vps, sps, pps};
        for (int i = 0; i < 3; i++) {
            b.write(0x80 | (32 + i));
            be16(b, 1);
            be16(b, nals[i].length);
            b.write(nals[i], 0, nals[i].length);
        }
        return b.toByteArray();
    }

    /** HEVC's codec packet: an hvc1 visual sample entry whose only child is the hvcC box. */
    static byte[] hvc1(byte[] record, int w, int h) {
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        e.write(new byte[6], 0, 6);
        be16(e, 1);
        e.write(new byte[16], 0, 16);
        be16(e, w);
        be16(e, h);
        be32(e, 0x00480000L);
        be32(e, 0x00480000L);
        e.write(new byte[4], 0, 4);
        be16(e, 1);
        e.write(new byte[32], 0, 32);
        be16(e, 0x0018);
        be16(e, 0xffff);
        be32(e, record.length + 8);
        e.write('h');
        e.write('v');
        e.write('c');
        e.write('C');
        e.write(record, 0, record.length);
        byte[] entry = e.toByteArray();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        be32(b, entry.length + 8);
        b.write('h');
        b.write('v');
        b.write('c');
        b.write('1');
        b.write(entry, 0, entry.length);
        return b.toByteArray();
    }

    /** An encoded picture as the TV takes it: a codec packet's payload when its parameter sets are new, the unit. */
    static final class Packed {
        final byte[] config, unit;
        final boolean idr;

        Packed(byte[] config, byte[] unit, boolean idr) {
            this.config = config;
            this.unit = unit;
            this.idr = idr;
        }
    }

    /** Turns the encoder's Annex-B access units into what the TV takes, remembering the parameter sets sent. */
    static final class Packer {
        private final String mime;
        private final int w, h;
        private byte[] sent;

        Packer(String mime, int w, int h) {
            this.mime = mime;
            this.w = w;
            this.h = h;
        }

        /** Null while no codec packet could be made yet (the first frames came without parameter sets). */
        Packed pack(byte[] annexB) {
            byte[] vps = null, sps = null, pps = null;
            ByteArrayOutputStream unit = new ByteArrayOutputStream(annexB.length + 16);
            boolean idr = false, hevc = HEVC.equals(mime);
            for (int[] n : nalUnits(annexB)) {
                int head = annexB[n[0]] & 0xFF;
                boolean keep;
                if (!hevc) {
                    int t = head & 0x1f;
                    if (t == 7) {
                        sps = Arrays.copyOfRange(annexB, n[0], n[1]);
                        keep = false;
                    } else if (t == 8) {
                        pps = Arrays.copyOfRange(annexB, n[0], n[1]);
                        keep = false;
                    } else if (t == 9) {
                        keep = false;
                    } else {
                        idr |= t == 5;
                        keep = true;
                    }
                } else {
                    int t = head >> 1 & 0x3f;
                    if (t == 32) {
                        vps = Arrays.copyOfRange(annexB, n[0], n[1]);
                        keep = false;
                    } else if (t == 33) {
                        sps = Arrays.copyOfRange(annexB, n[0], n[1]);
                        keep = false;
                    } else if (t == 34) {
                        pps = Arrays.copyOfRange(annexB, n[0], n[1]);
                        keep = false;
                    } else if (t == 35) {
                        keep = false;
                    } else {
                        idr |= t >= 16 && t <= 21;
                        keep = true;
                    }
                }
                if (keep) {
                    be32(unit, n[1] - n[0]);
                    unit.write(annexB, n[0], n[1] - n[0]);
                }
            }
            byte[] config = null;
            if (!hevc && sps != null && pps != null && sps.length >= 4) {
                config = avcc(sps, pps);
            } else if (hevc && vps != null && sps != null && pps != null) {
                byte[] rec = hvcc(vps, sps, pps);
                if (rec != null) config = hvc1(rec, w, h);
            }
            if (config != null && Arrays.equals(config, sent)) config = null;
            if (config != null) sent = config;
            if (sent == null || unit.size() == 0) return null;
            return new Packed(config, unit.toByteArray(), idr);
        }
    }

    // ---------- the sound's packets ----------

    static final int RATE = 44_100, FRAMES = 352, FRAME_BYTES = 4, PAYLOAD = FRAMES * FRAME_BYTES;

    /** One ALAC frame of stereo samples stored as they are ("verbatim", tvpipe §8.7); {@code pcm} 16-bit big-endian. */
    static byte[] alacVerbatim(byte[] pcm) {
        Bits b = new Bits(pcm.length + 12);
        int frames = pcm.length / 4;
        // a channel pair, instance 0, 12 unused bits, the sample count follows, no shift, not compressed
        b.put(1, 3);
        b.put(0, 4);
        b.put(0, 12);
        b.put(1, 1);
        b.put(0, 2);
        b.put(1, 1);
        b.put(frames, 32);
        for (int i = 0; i + 1 < pcm.length; i += 2) b.put((pcm[i] & 0xFF) << 8 | (pcm[i + 1] & 0xFF), 16);
        b.put(7, 3);
        if (b.n > 0) b.put(0, 8 - b.n);
        return b.out.toByteArray();
    }

    private static final class Bits {
        final ByteArrayOutputStream out;
        long acc;
        int n;

        Bits(int size) {
            out = new ByteArrayOutputStream(size);
        }

        void put(long v, int bits) {
            acc = acc << bits | (v & ((1L << bits) - 1));
            n += bits;
            while (n >= 8) {
                n -= 8;
                out.write((int) (acc >>> n));
            }
        }
    }

    private static byte[] rtpHeader(int seq, int rtptime) {
        return new byte[] {(byte) 0x80, 0x60, (byte) (seq >>> 8), (byte) seq, (byte) (rtptime >>> 24),
                (byte) (rtptime >>> 16), (byte) (rtptime >>> 8), (byte) rtptime, 0, 0, 0, 0};
    }

    /**
     * A sound packet of a mirroring session: payload type 96, SSRC 0, the payload sealed with the stream's key and the
     * counter {@code n} as nonce (appended), the time and SSRC as AAD (tvpipe §8.2, §8.3).
     */
    static byte[] audioPacket(int seq, int rtptime, byte[] payload, byte[] key, long n) {
        byte[] h = rtpHeader(seq, rtptime);
        byte[] sealed = Hap.seal(key, Hap.counter(n), Arrays.copyOfRange(h, 4, 12), payload);
        return Hap.concat(h, sealed, Hap.counter(n));
    }

    /** The NTP sync (tvpipe §8.5): sample {@code rtpPlay} (= {@code rtpNow} less the lead) is heard at {@code ntp}. */
    static byte[] sync(boolean first, int rtpPlay, long ntp, int rtpNow) {
        byte[] p = new byte[20];
        p[0] = (byte) (first ? 0x90 : 0x80);
        p[1] = (byte) 0xd4;
        p[3] = 4;
        for (int i = 0; i < 4; i++) p[4 + i] = (byte) (rtpPlay >>> (8 * (3 - i)));
        for (int i = 0; i < 8; i++) p[8 + i] = (byte) (ntp >>> (8 * (7 - i)));
        for (int i = 0; i < 4; i++) p[16 + i] = (byte) (rtpNow >>> (8 * (3 - i)));
        return p;
    }

    /** What a resend answer looks up: the packet kept for a sequence number, null when gone. */
    interface Kept {
        byte[] packet(int seq);
    }

    /**
     * The answers to a resend request ({@code 0x80 0xd5 id first count}, tvpipe §8.6): each kept packet behind
     * {@code 0x80 0xd6 id}, and at the first one gone the 8-byte "expired" answer, which ends it.
     */
    static List<byte[]> resendAnswers(byte[] req, int len, Kept kept) {
        List<byte[]> out = new ArrayList<>();
        if (len != 8 || (req[0] & 0xFF) != 0x80 || (req[1] & 0xFF) != 0xd5) return out;
        int first = (req[4] & 0xFF) << 8 | (req[5] & 0xFF);
        int count = Math.min(513, (req[6] & 0xFF) << 8 | (req[7] & 0xFF));
        for (int i = 0; i < count; i++) {
            int seq = (first + i) & 0xFFFF;
            byte[] p = kept.packet(seq);
            byte[] head = {(byte) 0x80, (byte) 0xd6, req[2], req[3]};
            if (p != null) {
                out.add(Hap.concat(head, p));
            } else {
                out.add(Hap.concat(head, new byte[] {(byte) (seq >>> 8), (byte) seq, 0, 0}));
                break;
            }
        }
        return out;
    }

    /** The sound formats of /info supportedFormats.screenStream (else feature bits 18-21). */
    static final long FMT_PCM = 0x800, FMT_ALAC = 0x40000;
    /** Verbatim ALAC ({@code ct} 2), or 16-bit big-endian PCM ({@code ct} 1) for a TV without ALAC. */
    static final String ALAC = "alac", PCM = "pcm";

    /** What the TV takes; null when only AAC (the picture goes without sound then). */
    static String sound(Map<String, Object> info, long features) {
        Object f = info == null ? null : info.get("supportedFormats");
        Object s = f instanceof Map ? ((Map<?, ?>) f).get("screenStream") : null;
        long mask;
        if (s instanceof Number) {
            mask = ((Number) s).longValue();
        } else {
            mask = 0;
            long[][] bits = {{18, FMT_PCM}, {19, FMT_ALAC}, {20, 0x400000}, {21, 0x1000000}};
            for (long[] b : bits) if (OtherTv.bit(features, (int) b[0])) mask |= b[1];
        }
        if (mask == 0 || (mask & FMT_ALAC) != 0) return ALAC;
        if ((mask & FMT_PCM) != 0) return PCM;
        return null;
    }

    static long ct(String sound) {
        return PCM.equals(sound) ? 1 : 2;
    }

    static long format(String sound) {
        return PCM.equals(sound) ? FMT_PCM : FMT_ALAC;
    }

    /** A packet's payload: verbatim ALAC or the PCM itself (16-bit big-endian stereo). */
    static byte[] payload(String sound, byte[] pcmBe) {
        return PCM.equals(sound) ? pcmBe : alacVerbatim(pcmBe);
    }

    /** Little-endian 16-bit PCM (Android's) as big-endian (AirPlay's). */
    static byte[] bigEndian(byte[] le, int off, int len) {
        byte[] out = new byte[len & ~1];
        for (int i = 0; i + 1 < len; i += 2) {
            out[i] = le[off + i + 1];
            out[i + 1] = le[off + i];
        }
        return out;
    }

    // ---------- the volume at the start ----------

    /**
     * The volume to set at the start, in AirPlay's dB, or null (tvpipe §8.9): a TV that says none gets -20 dB; one of
     * another maker that says it keeps it; one not Apple's at all that says full is turned down to -20, one at the
     * bottom up to -27.
     */
    static Double startVolume(String model, String manufacturer, long features, Double initial) {
        String m = model == null ? "" : model.toLowerCase(Locale.ROOT);
        boolean apple = manufacturer != null && manufacturer.toLowerCase(Locale.ROOT).startsWith("apple");
        boolean quiet, loud, resend;
        if (m.startsWith("audioaccessory")) {
            quiet = loud = resend = false;
        } else if (m.startsWith("appletv") || m.startsWith("airport")) {
            quiet = true;
            loud = resend = false;
        } else if (apple || OtherTv.thirdParty(features) && OtherTv.bit(features, 49)) {
            quiet = loud = resend = false;
        } else {
            quiet = loud = resend = true;
        }
        if (initial == null || initial.isNaN() || initial.isInfinite()) return -20.0;
        double v = initial;
        double t = v < 0 ? Math.ceil(v) : Math.floor(v);
        if (t >= 0 && loud) return -20.0;
        if (t <= -30 && quiet) return -27.0;
        if (resend || v == -144.0) return v;
        return null;
    }

    // ---------- when the sound was heard ----------

    /**
     * When each captured frame was heard, from the times chunks arrive: the earliest arrival seen in the last 3 s less
     * the frames before it (rtp.rs Heard), so the times follow the sound card's clock without the jitter of the reads.
     */
    static final class Heard {
        private final ArrayDeque<long[]> window = new ArrayDeque<>();
        private static final long KEEP = 3_000_000_000L;

        /** A chunk whose first frame is frame {@code n} of the stream was heard at {@code nanos}. */
        void arrived(long n, long nanos) {
            window.addLast(new long[] {nanos, n});
            while (!window.isEmpty() && nanos - window.peekFirst()[0] > KEEP) window.pollFirst();
        }

        /** When frame {@code n} was heard (System.nanoTime), or Long.MIN_VALUE before any chunk. */
        long when(long n) {
            long best = Long.MAX_VALUE;
            for (long[] a : window) best = Math.min(best, a[0] - a[1] * 1_000_000_000L / RATE);
            if (best == Long.MAX_VALUE) return Long.MIN_VALUE;
            return best + n * 1_000_000_000L / RATE;
        }
    }

    /** The answer to a timing request (0xd2 asked, 0xd3 answered), as AirPlayPlay's. */
    static byte[] timingReply(byte[] req, long received, long now) {
        return AirPlayPlay.timingReply(req, received, now);
    }

    /** A timing request of ours (to a TV that wants the sender to start the exchange). */
    static byte[] timingRequest(int seq, long now) {
        byte[] r = new byte[32];
        r[0] = (byte) 0x80;
        r[1] = (byte) 0xd2;
        r[2] = (byte) (seq >>> 8);
        r[3] = (byte) seq;
        for (int i = 0; i < 8; i++) r[24 + i] = (byte) (now >>> (8 * (7 - i)));
        return r;
    }
}
