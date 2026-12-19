// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The words of a Wi-Fi Display session, without any I/O: RTSP messages as they come off the wire, the
 * {@code text/parameters} bodies, what the sink's parameters mean and what to send (WFD Technical Specification v2.1,
 * 6.1 and 5.1.5; MS-WFDPE for the {@code microsoft_*} ones), and what real sinks need beyond the spec (Quirks). luchd's
 * wfd/proto.rs and quirks.rs; WfdProtoTest holds them to luchd's tests on real sinks' answers. Plain Java.
 */
final class WfdProto {
    private WfdProto() {
    }

    // ---------- RTSP ----------

    /** One RTSP message: a request (method, uri) or a response (code, reason), headers in their order, a text body. */
    static final class Message {
        final String method, uri, reason;
        final int code;
        final List<String[]> headers = new ArrayList<>();
        String body = "";

        private Message(String method, String uri, int code, String reason) {
            this.method = method;
            this.uri = uri;
            this.code = code;
            this.reason = reason;
        }

        static Message request(String method, String uri) {
            return new Message(method, uri, -1, null);
        }

        static Message response(int code, String reason) {
            return new Message(null, null, code, reason);
        }

        Message header(String k, String v) {
            headers.add(new String[] {k, v});
            return this;
        }

        Message body(String b) {
            body = b;
            return this;
        }

        boolean isRequest() {
            return method != null;
        }

        /** A header's value, its name in any case (sinks write Cseq, CSeq and CSEQ). */
        String get(String k) {
            for (String[] h : headers) if (h[0].equalsIgnoreCase(k)) return h[1].trim();
            return null;
        }

        /** -1 without a readable CSeq. */
        long cseq() {
            String s = get("CSeq");
            try {
                return s == null ? -1 : Long.parseLong(s);
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        /** The session id of a Session header, without its ;timeout=. */
        String session() {
            String s = get("Session");
            return s == null ? null : s.split(";", -1)[0].trim();
        }

        String start() {
            return isRequest() ? method + " " + uri : code + " " + reason;
        }

        /** The bytes on the wire: CRLF line ends, and Content-Type and Content-Length for a body. */
        byte[] toBytes() {
            StringBuilder s = new StringBuilder(isRequest() ? method + " " + uri + " RTSP/1.0\r\n"
                    : "RTSP/1.0 " + code + " " + reason + "\r\n");
            for (String[] h : headers) s.append(h[0]).append(": ").append(h[1]).append("\r\n");
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            if (b.length > 0) {
                s.append("Content-Type: text/parameters\r\nContent-Length: ").append(b.length).append("\r\n");
            }
            s.append("\r\n").append(body);
            return s.toString().getBytes(StandardCharsets.UTF_8);
        }
    }

    /** Cuts a byte stream into messages: a head up to an empty line (CRLF or a bare LF), then Content-Length of body. */
    static final class Decoder {
        private static final int MAX_HEAD = 16 * 1024, MAX_BODY = 64 * 1024;
        private byte[] buf = new byte[0];

        void feed(byte[] b, int off, int len) {
            byte[] n = Arrays.copyOf(buf, buf.length + len);
            System.arraycopy(b, off, n, buf.length, len);
            buf = n;
        }

        void feed(byte[] b) {
            feed(b, 0, b.length);
        }

        /** The next whole message, null until one is in; an IOException for bytes that are no RTSP. */
        Message next() throws java.io.IOException {
            int lead = 0;
            while (lead < buf.length && (buf[lead] == '\r' || buf[lead] == '\n')) lead++;
            if (lead > 0) buf = Arrays.copyOfRange(buf, lead, buf.length);
            int crlf = indexOf(buf, new byte[] {'\r', '\n', '\r', '\n'}), lf = indexOf(buf, new byte[] {'\n', '\n'});
            int headEnd, bodyAt;
            if (crlf >= 0 && (lf < 0 || crlf <= lf)) {
                headEnd = crlf;
                bodyAt = crlf + 4;
            } else if (lf >= 0) {
                headEnd = lf;
                bodyAt = lf + 2;
            } else {
                if (buf.length > MAX_HEAD) throw new java.io.IOException("an RTSP head without its end");
                return null;
            }
            String head = new String(buf, 0, headEnd, StandardCharsets.UTF_8);
            String[] lines = head.split("\n", -1);
            String first = lines[0].trim();
            Message m = parseStart(first);
            if (m == null) throw new java.io.IOException("not RTSP: " + first);
            int len = 0;
            boolean lengthSeen = false;
            for (int i = 1; i < lines.length; i++) {
                String l = lines[i];
                if (l.endsWith("\r")) l = l.substring(0, l.length() - 1);
                int c = l.indexOf(':');
                if (c < 0) continue;
                String k = l.substring(0, c).trim(), v = l.substring(c + 1).trim();
                m.header(k, v);
                if (k.equalsIgnoreCase("Content-Length") && !lengthSeen) {
                    lengthSeen = true;
                    try {
                        len = Integer.parseInt(v);
                    } catch (NumberFormatException e) {
                        throw new java.io.IOException("bad Content-Length " + v);
                    }
                }
            }
            if (len < 0 || len > MAX_BODY) throw new java.io.IOException("an RTSP body of " + len + " bytes");
            if (buf.length < bodyAt + len) return null;
            m.body = new String(buf, bodyAt, len, StandardCharsets.UTF_8);
            buf = Arrays.copyOfRange(buf, bodyAt + len, buf.length);
            return m;
        }

        private static int indexOf(byte[] b, byte[] w) {
            outer:
            for (int i = 0; i + w.length <= b.length; i++) {
                for (int j = 0; j < w.length; j++) if (b[i + j] != w[j]) continue outer;
                return i;
            }
            return -1;
        }

        private static Message parseStart(String l) {
            if (l.startsWith("RTSP/1.0 ")) {
                String rest = l.substring(9);
                int sp = rest.indexOf(' ');
                String code = sp < 0 ? rest : rest.substring(0, sp);
                try {
                    int c = Integer.parseInt(code);
                    if (c < 0 || c > 65535) return null;
                    return Message.response(c, sp < 0 ? "" : rest.substring(sp + 1));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            String[] t = l.trim().split("\\s+");
            if (t.length < 3 || !t[2].equals("RTSP/1.0")) return null;
            return Message.request(t[0], t[1]);
        }
    }

    // ---------- text/parameters ----------

    /** A text/parameters body: name: value lines, or names alone in a GET_PARAMETER. Names keep their order. */
    static final class Params {
        final List<String[]> list = new ArrayList<>();

        static Params parse(String body) {
            Params p = new Params();
            for (String raw : body.split("\n", -1)) {
                String l = raw.trim();
                if (l.isEmpty()) continue;
                int c = l.indexOf(':');
                if (c >= 0) p.list.add(new String[] {l.substring(0, c).trim(), l.substring(c + 1).trim()});
                else p.list.add(new String[] {l, ""});
            }
            return p;
        }

        String get(String k) {
            for (String[] e : list) if (e[0].equalsIgnoreCase(k)) return e[1];
            return null;
        }

        boolean has(String k) {
            return get(k) != null;
        }

        List<String> names() {
            List<String> out = new ArrayList<>();
            for (String[] e : list) out.add(e[0]);
            return out;
        }

        boolean isEmpty() {
            return list.isEmpty();
        }

        Params set(String k, String v) {
            list.add(new String[] {k, v});
            return this;
        }

        /** The body, CRLF after every line. */
        String body() {
            StringBuilder s = new StringBuilder();
            for (String[] e : list) s.append(e[0]).append(e[1].isEmpty() ? "" : ": " + e[1]).append("\r\n");
            return s.toString();
        }
    }

    /** A body of names, for a GET_PARAMETER. */
    static String namesBody(List<String> names) {
        StringBuilder s = new StringBuilder();
        for (String n : names) s.append(n).append("\r\n");
        return s.toString();
    }

    // ---------- video formats ----------

    static final int H264 = 1, H265 = 2;
    static final int CEA = 0, VESA = 1, HH = 2;

    /** One resolution and refresh rate of the tables. */
    static final class Mode {
        final int table, bit, width, height, fps;
        final boolean interlaced;

        Mode(int table, int bit, int width, int height, int fps, boolean interlaced) {
            this.table = table;
            this.bit = bit;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.interlaced = interlaced;
        }

        @Override
        public String toString() {
            return width + "x" + height + (interlaced ? "i" : "p") + fps;
        }
    }

    /** Table 34 (R1, bits 0-16) and Table 71 (R2 adds 4K, bits 17-26). */
    static final Mode[] CEA_MODES;
    /** Table 35: VESA sizes, each at 30 and 60 (but 1920x1200, only 30). */
    static final Mode[] VESA_MODES = new Mode[29];
    /** Table 36: handheld sizes, each at 30 and 60. */
    static final Mode[] HH_MODES = new Mode[12];

    static {
        int[][] cea = {{640, 480, 60, 0}, {720, 480, 60, 0}, {720, 480, 60, 1}, {720, 576, 50, 0}, {720, 576, 50, 1},
                {1280, 720, 30, 0}, {1280, 720, 60, 0}, {1920, 1080, 30, 0}, {1920, 1080, 60, 0}, {1920, 1080, 60, 1},
                {1280, 720, 25, 0}, {1280, 720, 50, 0}, {1920, 1080, 25, 0}, {1920, 1080, 50, 0}, {1920, 1080, 50, 1},
                {1280, 720, 24, 0}, {1920, 1080, 24, 0}, {3840, 2160, 24, 0}, {3840, 2160, 25, 0}, {3840, 2160, 30, 0},
                {3840, 2160, 50, 0}, {3840, 2160, 60, 0}, {4096, 2160, 24, 0}, {4096, 2160, 25, 0}, {4096, 2160, 30, 0},
                {4096, 2160, 50, 0}, {4096, 2160, 60, 0}};
        CEA_MODES = new Mode[cea.length];
        for (int i = 0; i < cea.length; i++) CEA_MODES[i] = new Mode(CEA, i, cea[i][0], cea[i][1], cea[i][2], cea[i][3] == 1);
        int[][] vesa = {{800, 600}, {1024, 768}, {1152, 864}, {1280, 768}, {1280, 800}, {1360, 768}, {1366, 768},
                {1280, 1024}, {1400, 1050}, {1440, 900}, {1600, 900}, {1600, 1200}, {1680, 1024}, {1680, 1050}, {1920, 1200}};
        for (int i = 0; i < 29; i++) VESA_MODES[i] = new Mode(VESA, i, vesa[i / 2][0], vesa[i / 2][1], i % 2 == 0 ? 30 : 60, false);
        int[][] hh = {{800, 480}, {854, 480}, {864, 480}, {640, 360}, {960, 540}, {848, 480}};
        for (int i = 0; i < 12; i++) HH_MODES[i] = new Mode(HH, i, hh[i / 2][0], hh[i / 2][1], i % 2 == 0 ? 30 : 60, false);
    }

    /** One codec tuple of a sink's video formats: a profile, its highest level (a bit), and the modes it shows. */
    static final class Format {
        int codec, profiles, level, latency, minSlice, frameRateControl;
        long cea, vesa, hh;

        List<Mode> modes() {
            List<Mode> out = new ArrayList<>();
            for (Mode m : CEA_MODES) if ((cea & (1L << m.bit)) != 0) out.add(m);
            for (Mode m : VESA_MODES) if ((vesa & (1L << m.bit)) != 0) out.add(m);
            for (Mode m : HH_MODES) if ((hh & (1L << m.bit)) != 0) out.add(m);
            return out;
        }
    }

    /** wfd_video_formats or wfd2_video_formats of an M3 answer. */
    static final class VideoFormats {
        int nativeMode;
        final List<Format> formats = new ArrayList<>();
        boolean r2;
    }

    /** A hex field within {@code max}, or null. */
    private static Long hex(String s, long max) {
        try {
            long v = Long.parseUnsignedLong(s, 16);
            if (max == U64) return v;   // any 64 bits
            return v >= 0 && v <= max ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final long U8 = 0xff, U16 = 0xffff, U32 = 0xffffffffL, U64 = -1;

    private static String[] words(String s) {
        String t = s.trim();
        return t.isEmpty() ? new String[0] : t.split("\\s+");
    }

    /** An R1 tuple from {@code f[at..]}: profile level CEA VESA HH latency min-slice slice-enc frc. */
    private static Format r1(String[] f, int at) {
        Long p = hex(f[at], U8), l = hex(f[at + 1], U16), c = hex(f[at + 2], U64), v = hex(f[at + 3], U64),
                h = hex(f[at + 4], U64), lat = hex(f[at + 5], U8), ms = hex(f[at + 6], U16), frc = hex(f[at + 8], U8);
        if (p == null || l == null || c == null || v == null || h == null || lat == null || ms == null || frc == null) return null;
        Format x = new Format();
        x.codec = H264;
        x.profiles = p.intValue();
        x.level = l.intValue();
        x.cea = c;
        x.vesa = v;
        x.hh = h;
        x.latency = lat.intValue();
        x.minSlice = ms.intValue();
        x.frameRateControl = frc.intValue();
        return x;
    }

    /** wfd_video_formats; "none" (a secondary sink) is null. */
    static VideoFormats videoFormats(String s) {
        String t = s.trim();
        if (t.equalsIgnoreCase("none")) return null;
        String[] tuples = t.split(",", -1);
        String[] first = words(tuples[0]);
        if (first.length < 11) return null;
        Long nat = hex(first[0], U8);
        if (nat == null) return null;
        Format f0 = r1(first, 2);
        if (f0 == null) return null;
        VideoFormats vf = new VideoFormats();
        vf.nativeMode = nat.intValue();
        vf.formats.add(f0);
        for (int i = 1; i < tuples.length; i++) {
            String[] f = words(tuples[i]);
            if (f.length >= 9) {
                Format x = r1(f, 0);
                if (x != null) vf.formats.add(x);
            }
        }
        return vf;
    }

    /** An R2 tuple from {@code f[at..]}: codec profile level CEA VESA HH latency min-slice slice-enc frc. */
    private static Format r2(String[] f, int at) {
        Long codec = hex(f[at], U8);
        if (codec == null || (codec != 1 && codec != 2)) return null;
        Long p = hex(f[at + 1], U8), l = hex(f[at + 2], U16), c = hex(f[at + 3], U64), v = hex(f[at + 4], U64),
                h = hex(f[at + 5], U64), lat = hex(f[at + 6], U8), ms = hex(f[at + 7], U16), frc = hex(f[at + 9], U8);
        if (p == null || l == null || c == null || v == null || h == null || lat == null || ms == null || frc == null) return null;
        Format x = new Format();
        x.codec = codec == 1 ? H264 : H265;
        x.profiles = p.intValue();
        x.level = l.intValue();
        x.cea = c;
        x.vesa = v;
        x.hh = h;
        x.latency = lat.intValue();
        x.minSlice = ms.intValue();
        x.frameRateControl = frc.intValue();
        return x;
    }

    /** wfd2_video_formats, non-transcoding at the end of the last tuple. */
    static VideoFormats wfd2VideoFormats(String s) {
        String t = s.trim();
        if (t.isEmpty() || t.equalsIgnoreCase("none")) return null;
        String[] tuples = t.split(",", -1);
        String[] first = words(tuples[0]);
        if (first.length < 11) return null;
        Long nat = hex(first[0], U8);
        if (nat == null) return null;
        VideoFormats vf = new VideoFormats();
        vf.nativeMode = nat.intValue();
        vf.r2 = true;
        Format f0 = r2(first, 1);
        if (f0 != null) vf.formats.add(f0);
        for (int i = 1; i < tuples.length; i++) {
            String[] f = words(tuples[i]);
            if (f.length >= 10) {
                Format x = r2(f, 0);
                if (x != null) vf.formats.add(x);
            }
        }
        return vf.formats.isEmpty() ? null : vf;
    }

    /** H.264 levels of the WFD bitmaps (Tables 39 and 78) as level_idc; H.265's of Table 78 as general_level_idc / 3. */
    private static final int[] H264_LEVELS = {31, 32, 40, 41, 42, 50, 51, 52}, H265_LEVELS = {31, 40, 41, 50, 51};

    /** The lowest level that carries {@code mode} at our bit rates, as a level number like 42 (4.2). */
    static int neededLevel(int codec, Mode mode) {
        long mbs = (long) ((mode.width + 15) / 16) * ((mode.height + 15) / 16) * mode.fps;
        if (codec == H264) {
            if (mbs <= 108_000) return 31;
            if (mbs <= 216_000) return 32;
            if (mbs <= 245_760) return 40;
            if (mbs <= 522_240) return 42;
            if (mbs <= 983_040) return 51;
            return 52;
        }
        long samples = (long) mode.width * mode.height * mode.fps;
        if (samples <= 33_177_600L) return 31;
        if (samples <= 66_846_720L) return 40;
        if (samples <= 133_693_440L) return 41;
        if (samples <= 267_386_880L) return 50;
        return 51;
    }

    /** The level a sink's bitmap says (its highest bit); -1 for none known. */
    static int levelOf(int codec, int bitmap) {
        int[] t = codec == H264 ? H264_LEVELS : H265_LEVELS;
        for (int b = t.length - 1; b >= 0; b--) if ((bitmap & (1 << b)) != 0) return t[b];
        return -1;
    }

    static int levelBit(int codec, int level) {
        int[] t = codec == H264 ? H264_LEVELS : H265_LEVELS;
        for (int b = 0; b < t.length; b++) if (t[b] == level) return 1 << b;
        return 0;
    }

    /** What we can send: the codecs this phone encodes, the biggest picture, our frame rate. */
    static final class Ours {
        final List<Integer> codecs;
        final int maxW, maxH, fps;
        final boolean baselineOnly;

        Ours(List<Integer> codecs, int maxW, int maxH, int fps, boolean baselineOnly) {
            this.codecs = codecs;
            this.maxW = maxW;
            this.maxH = maxH;
            this.fps = fps;
            this.baselineOnly = baselineOnly;
        }

        Ours baselineOnly(boolean b) {
            return new Ours(codecs, maxW, maxH, fps, baselineOnly || b);
        }
    }

    /** The format chosen for the session. */
    static final class Choice {
        final int codec, profile, level;
        final Mode mode;
        final boolean r2;

        Choice(int codec, int profile, int level, Mode mode, boolean r2) {
            this.codec = codec;
            this.profile = profile;
            this.level = level;
            this.mode = mode;
            this.r2 = r2;
        }

        /** The value for M4: R1 wfd_video_formats or R2 wfd2_video_formats, one tuple with one mode bit. */
        String m4() {
            long bit = 1L << mode.bit;
            long cea = mode.table == CEA ? bit : 0, vesa = mode.table == VESA ? bit : 0, hh = mode.table == HH ? bit : 0;
            int level = levelBit(codec, this.level);
            if (r2) {
                return String.format(Locale.ROOT, "00 %02x %02x %04x %012x %012x %012x 00 0000 0000 00 00",
                        codec == H264 ? 1 : 2, profile, level, cea, vesa, hh);
            }
            return String.format(Locale.ROOT, "00 00 %02x %02x %08x %08x %08x 00 0000 0000 00 none none",
                    profile, level, cea, vesa, hh);
        }
    }

    /** Below this many pixels at our frame rate, a lower rate's bigger picture is taken instead: 1280x720. */
    static final long SMALL_AT_OUR_RATE = 1280 * 720;
    /** The lowest frame rate taken (24 and 25 judder). */
    static final int MIN_FPS = 30;

    private interface RateOk {
        boolean ok(int fps);
    }

    /**
     * The best format both sides have, progressive and up to ours: the most pixels at our frame rate when that is 720p
     * or more; otherwise the most pixels at any rate from 30 up to ours, the higher rate first for the same picture.
     * H.265 only where it gives a bigger picture than H.264, CHP before CBP for the same picture.
     */
    static Choice choose(VideoFormats r1, VideoFormats r2, Ours ours) {
        Choice atOurRate = chooseAt(r1, r2, ours, fps -> fps == ours.fps);
        if (atOurRate != null && (long) atOurRate.mode.width * atOurRate.mode.height >= SMALL_AT_OUR_RATE) return atOurRate;
        Choice any = chooseAt(r1, r2, ours, fps -> fps >= MIN_FPS && fps <= ours.fps);
        return any != null ? any : atOurRate;
    }

    private static Choice chooseAt(VideoFormats r1, VideoFormats r2, Ours ours, RateOk rateOk) {
        Choice best = null;
        long bestPixels = -1;
        int bestFps = -1, bestPref = -1;
        for (VideoFormats vf : new VideoFormats[] {r1, r2}) {
            if (vf == null) continue;
            for (Format f : vf.formats) {
                if (!ours.codecs.contains(f.codec)) continue;
                int maxLevel = levelOf(f.codec, f.level);
                if (maxLevel < 0) continue;
                // CHP where a tuple of its own offers it; CBP otherwise (a Roku's two bits get CBP)
                int profile;
                if (f.codec == H264 && f.profiles == MpegTs.CHP && !ours.baselineOnly) profile = MpegTs.CHP;
                else if ((f.profiles & MpegTs.CBP) != 0) profile = MpegTs.CBP;
                else continue;
                for (Mode mode : f.modes()) {
                    if (mode.interlaced || !rateOk.ok(mode.fps) || mode.width > ours.maxW || mode.height > ours.maxH) continue;
                    int level = neededLevel(f.codec, mode);
                    if (level > maxLevel) continue;
                    long pixels = (long) mode.width * mode.height;
                    int pref = (f.codec == H264 ? 2 : 0) + (profile == MpegTs.CHP ? 1 : 0);
                    boolean better = best == null || pixels > bestPixels || (pixels == bestPixels
                            && (mode.fps > bestFps || (mode.fps == bestFps && pref > bestPref)));
                    if (better) {
                        best = new Choice(f.codec, profile, level, mode, vf.r2);
                        bestPixels = pixels;
                        bestFps = mode.fps;
                        bestPref = pref;
                    }
                }
            }
        }
        return best;
    }

    // ---------- audio ----------

    /** One tuple of wfd_audio_codecs: LPCM 00000003 00. */
    static final class Audio {
        final String format;
        final long modes;
        final int latency;

        Audio(String format, long modes, int latency) {
            this.format = format;
            this.modes = modes;
            this.latency = latency;
        }
    }

    static List<Audio> audioCodecs(String s) {
        List<Audio> out = new ArrayList<>();
        for (String t : s.split(",", -1)) {
            String[] f = words(t);
            if (f.length != 3) continue;
            Long m = hex(f[1], U32), l = hex(f[2], U8);
            if (m == null || l == null) continue;
            out.add(new Audio(f[0].toUpperCase(Locale.ROOT), m, l.intValue()));
        }
        return out;
    }

    /** LPCM 48 kHz, 16 bit, stereo: mode bit 1 of Table 43, the format every sink must play. */
    static final String LPCM_48K = "LPCM 00000002 00";
    /** What M4 names when we send no sound: Samsung ends the session after SETUP when M4 names no codec at all. */
    static final String NO_SOUND = "AAC 00000001 00";

    static boolean playsLpcm(List<Audio> list) {
        for (Audio a : list) if (a.format.equals("LPCM") && (a.modes & 2) != 0) return true;
        return false;
    }

    // ---------- the rest of M3 ----------

    /** The first RTP port of wfd_client_rtp_ports; -1 for TCP or a missing port. */
    static int rtpPort(String s) {
        String[] w = words(s);
        if (w.length < 2 || !w[0].toUpperCase(Locale.ROOT).startsWith("RTP/AVP/UDP")) return -1;
        try {
            int p = Integer.parseInt(w[1]);
            return p > 0 && p <= 65535 ? p : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** wfd_uibc_capability: the categories the sink would send input in; empty for none. */
    static List<String> uibcCategories(String s) {
        for (String p : s.split(";", -1)) {
            String t = p.trim();
            if (!t.startsWith("input_category_list=")) continue;
            List<String> out = new ArrayList<>();
            for (String c : t.substring("input_category_list=".length()).split(",", -1)) {
                String x = c.trim();
                if (!x.isEmpty() && !x.equals("none")) out.add(x);
            }
            return out;
        }
        return Collections.emptyList();
    }

    /** wfd_content_protection: whether the sink has HDCP at all; we send none either way. */
    static boolean hasHdcp(String s) {
        return s.trim().toUpperCase(Locale.ROOT).startsWith("HDCP");
    }

    // ---------- quirks ----------

    /** How a session with a sink goes, beyond the spec (luchd's quirks.rs; each rule seen on a device). */
    static final class Quirks {
        /** M16 keep-alives; a sink that answers one with an error gets no more. */
        boolean keepalive = true;
        /** wfd_sec_low_latency_mode: on after PLAY, once the sink sent a wfd_sec_* (or at once: secUnasked). */
        boolean secLowLatency, secUnasked;
        /** Ask a Samsung in Multi View for the full screen. */
        boolean secFullView;
        /** microsoft_latency_management_capability: low in M4. */
        boolean msLowLatency;
        /** H.264 Constrained Baseline even where the sink names High too. */
        boolean baselineOnly;
        /** How far PTS run ahead of the PCR (ms); the least TS rate, padded with null packets (kbit/s). */
        int leadMs = 100, floorKbps = 4_000;
        /** The rules that matched, by name. */
        final List<String> rules = new ArrayList<>();
    }

    /** The quirks of a sink by what it said of itself: its RTSP User-Agent, its name, its M3 answer. */
    static Quirks quirks(String agent, String name, Params caps) {
        Quirks q = new Quirks();
        String a = agent == null ? "" : agent, n = name == null ? "" : name;
        boolean sec = false;
        for (String k : caps.names()) if (k.startsWith("wfd_sec_")) sec = true;
        if (says(a, n, "SEC-") || says(a, n, "samsung") || sec) {
            q.secLowLatency = true;
            q.secFullView = true;
            q.rules.add("samsung-sec");
        }
        if (a.contains("SEC-")) {
            q.secUnasked = true;
            q.rules.add("samsung-agent");
        }
        if (says(a, n, "SEC-") || says(a, n, "samsung")) {
            q.baselineOnly = true;
            q.rules.add("samsung-cbp");
        }
        if (caps.has("microsoft_latency_management_capability")) {
            q.msLowLatency = true;
            q.rules.add("microsoft-latency");
        }
        if (says(a, n, "microsoft")) {
            q.keepalive = false;
            q.msLowLatency = true;
            q.rules.add("microsoft-adapter");
        }
        return q;
    }

    private static boolean says(String agent, String name, String needle) {
        String l = needle.toLowerCase(Locale.ROOT);
        return agent.toLowerCase(Locale.ROOT).contains(l) || name.toLowerCase(Locale.ROOT).contains(l);
    }
}
