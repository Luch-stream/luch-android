// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * What the phone does with a file the TV cannot play as it is (PROTOCOL.md 4b, "What the TV cannot play"): the plan
 * from what is in the file ({@link Probe}, read by MediaExtractor) and the receiver's welcome. The cheapest way that
 * plays: the file as it is, its streams in another container, its sound converted, or its picture re-encoded in
 * hardware at a size and rate the TV's decoders play. A port of luch-proto's {@code convert} (luchd, luch-win; the
 * Mac's {@code Convert.plan} is another): the same decisions on luch-parity's spec/convert.json and codecs.json. Also
 * what a Cast, AirPlay or DLNA TV plays as such a welcome ({@link #tvWelcome}), the RFC 6381 names of an init piece's
 * tracks ({@link #initCodecs}) and the playlists. Plain Java, for JVM tests; {@code Converter} does the work.
 */
final class Convert {
    private Convert() {
    }

    static final String AVC = "video/avc", HEVC = "video/hevc", AV1 = "video/av01", VP9 = "video/x-vnd.on2.vp9";
    /** The container every conversion goes out in: an HLS playlist of fMP4 pieces made as they are asked for. */
    static final String HLS = "application/vnd.apple.mpegurl";
    static final String AAC = "audio/mp4a-latm", AC3 = "audio/ac3";
    /** Sizes by their short side, as hw.play rates them, largest first. */
    private static final int[][] LADDER = {{3840, 2160}, {2560, 1440}, {1920, 1080}, {1280, 720}, {854, 480}};
    private static final String[] CLASSES = {"2160", "1440", "1080", "720", "480"};
    /** Sound formats an fMP4 piece carries as they are; any other is converted when the container changes. */
    static final List<String> MP4_SOUND = Arrays.asList(AAC, AC3, "audio/eac3", "audio/mpeg", "audio/opus",
            "audio/flac", "audio/alac", "audio/eac3-joc");
    /** Video an fMP4 piece carries as it is. */
    static final List<String> MP4_VIDEO = Arrays.asList(AVC, HEVC, AV1, VP9);
    /** The order a re-encoded picture's codec is chosen in: less data for the same picture first. */
    private static final String[] ENCODE_ORDER = {AV1, HEVC, AVC};
    /**
     * Subtitle tracks of text, as Media3 names them (SubRip, ASS/SSA, MP4's timed text, WebVTT): offered beside a
     * converted film as HLS subtitle renditions of WebVTT.
     */
    static final List<String> TEXT_SUBS = Arrays.asList("application/x-subrip", "text/x-ssa",
            "application/x-quicktime-tx3g", "text/vtt");
    /**
     * Subtitle tracks of pictures (PGS, DVD's VobSub, DVB): no HLS player reads them, so they go beside the film to a
     * receiver that shows them (its welcome's {@code sub_types}), else the one shown first is burnt into the picture
     * when the file marks it forced.
     */
    static final List<String> IMAGE_SUBS = Arrays.asList("application/pgs", "application/vobsub", "application/dvbsubs");
    /** The ways a sound plays that the protocol knows (hw.play.audio's {@code by}). */
    private static final List<String> PLAY_SOUND_BY = Arrays.asList("decoder", "ext", "passthrough");

    /** What is in a file, as the platform's demuxer reads it. */
    static final class Probe {
        /** The container's MIME type: video/mp4, video/x-matroska, video/webm, video/mp2t, video/x-msvideo... */
        String container = "";
        /** Seconds; 0 when unknown. */
        double dur;
        /** The picture; null for a sound alone. */
        VideoTrack v;
        /** The sound tracks; the first is played unless the person chose another. */
        final List<SoundTrack> a = new ArrayList<>();
        /** The subtitle tracks, in the file's order. */
        final List<SubTrack> s = new ArrayList<>();

        static Probe of(JSONObject j) {
            Probe p = new Probe();
            p.container = j.optString("container", "");
            p.dur = j.optDouble("dur", 0);
            JSONObject v = j.optJSONObject("v");
            if (v != null) {
                VideoTrack t = new VideoTrack();
                t.codec = v.optString("codec", "");
                t.profile = v.optString("profile", "");
                t.bits = v.optInt("bits", 0);
                t.w = v.optInt("w", 0);
                t.h = v.optInt("h", 0);
                t.fps = v.optDouble("fps", 0);
                t.hdr = v.optString("hdr", "");
                p.v = t;
            }
            JSONArray a = j.optJSONArray("a");
            for (int i = 0; a != null && i < a.length(); i++) {
                JSONObject s = a.optJSONObject(i);
                if (s == null) continue;
                p.a.add(new SoundTrack(s.optString("codec", ""), s.optInt("ch", 0)));
            }
            JSONArray subs = j.optJSONArray("s");
            for (int i = 0; subs != null && i < subs.length(); i++) {
                JSONObject s = subs.optJSONObject(i);
                if (s == null) continue;
                p.s.add(new SubTrack(s.optString("codec", ""), s.optString("lang", ""), s.optString("title", ""),
                        s.optBoolean("default"), s.optBoolean("forced")));
            }
            return p;
        }
    }

    static final class VideoTrack {
        /** As hw.play names it (video/avc, video/hevc, video/av01, video/x-vnd.on2.vp9) or any other. */
        String codec = "";
        /** baseline, main, high, high10, high422 (H.264), main, main10, rext (HEVC, AV1), 0..3 (VP9); "" unknown. */
        String profile = "";
        int bits = 8, w, h;
        double fps;
        /** hdr10, hlg, dv5, dv8 (Dolby Vision profiles) or "" for SDR. */
        String hdr = "";
    }

    static final class SoundTrack {
        /** As Media3 names it: audio/mp4a-latm, audio/ac3, audio/eac3, audio/vnd.dts, audio/true-hd, audio/flac... */
        final String codec;
        final int ch;
        /** Its language as the file tags it and its title; "" when none (for the master playlist's names). */
        String lang = "", title = "";

        SoundTrack(String codec, int ch) {
            this.codec = codec == null ? "" : codec;
            this.ch = ch;
        }
    }

    /** A subtitle track, as the demuxer reads it. */
    static final class SubTrack {
        /** Its format's MIME type as Media3 names it: one of TEXT_SUBS or IMAGE_SUBS, or any other (left out). */
        final String codec;
        /** Its language as the file tags it and its title; "" when none. */
        final String lang, title;
        /** The file marks it to be shown unless the person chose otherwise; forced: shown whatever was chosen. */
        final boolean isDefault, forced;

        SubTrack(String codec, String lang, String title, boolean isDefault, boolean forced) {
            this.codec = codec == null ? "" : codec;
            this.lang = lang == null ? "" : lang;
            this.title = title == null ? "" : title;
            this.isDefault = isDefault;
            this.forced = forced;
        }
    }

    /** What this phone encodes a picture in, in hardware (MIME types), and which of those in 10 bits. */
    static final class Encoders {
        final List<String> hw, tenBit;

        Encoders(List<String> hw, List<String> tenBit) {
            this.hw = hw;
            this.tenBit = tenBit;
        }
    }

    /** How far a plan goes. */
    enum Way {
        /** The file as it is. */
        DIRECT,
        /** Its streams copied into HLS. */
        REMUX,
        /** The picture copied, the sound converted. */
        SOUND,
        /** The picture re-encoded (the sound converted or copied). */
        VIDEO;

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    static final class VideoOut {
        final String codec;
        final int w, h, bits, kbps;
        final double fps;
        /** HDR into SDR BT.709 (bits 8 from an HDR source); 10 bits keep HDR. */
        final boolean toneMap;

        VideoOut(String codec, int w, int h, double fps, int bits, boolean toneMap, int kbps) {
            this.codec = codec;
            this.w = w;
            this.h = h;
            this.fps = fps;
            this.bits = bits;
            this.toneMap = toneMap;
            this.kbps = kbps;
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("codec", codec).put("w", w).put("h", h).put("fps", fps).put("bits", bits)
                    .put("tone_map", toneMap).put("kbps", kbps);
        }
    }

    static final class SoundOut {
        final String codec;
        final int ch, kbps;

        SoundOut(String codec, int ch, int kbps) {
            this.codec = codec;
            this.ch = ch;
            this.kbps = kbps;
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("codec", codec).put("ch", ch).put("kbps", kbps);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof SoundOut && ((SoundOut) o).codec.equals(codec) && ((SoundOut) o).ch == ch
                    && ((SoundOut) o).kbps == kbps;
        }

        @Override
        public int hashCode() {
            return codec.hashCode() * 31 + ch * 7 + kbps;
        }
    }

    static final class Plan {
        final Way way;
        /** The re-encoded picture; null copies it (or there is none). */
        final VideoOut video;
        /** The converted sound; null copies it (or there is none). */
        final SoundOut sound;
        /** Why it is not direct, in words for the log: "container video/x-msvideo", "sound audio/vnd.dts"... */
        final List<String> why;
        /**
         * The text subtitle tracks offered beside a conversion as HLS subtitle renditions (places in {@link Probe#s});
         * none for a file sent as it is, which keeps its own.
         */
        final List<Integer> subs;
        /**
         * The picture subtitle track burnt into the re-encoded picture (its place in {@link Probe#s}), -1 for none:
         * the one shown first, when it is of pictures, the file marks it forced and the receiver does not show its
         * format beside the film.
         */
        final int burn;
        /**
         * The picture subtitle tracks served beside a conversion, each a Matroska file of that track alone (places in
         * {@link Probe#s}): those of a format the receiver's welcome lists in {@code sub_types}.
         */
        final List<Integer> pics;

        Plan(Way way, VideoOut video, SoundOut sound, List<String> why) {
            this(way, video, sound, why, Collections.<Integer>emptyList(), -1, Collections.<Integer>emptyList());
        }

        Plan(Way way, VideoOut video, SoundOut sound, List<String> why, List<Integer> subs, int burn, List<Integer> pics) {
            this.way = way;
            this.video = video;
            this.sound = sound;
            this.why = Collections.unmodifiableList(new ArrayList<>(why));
            this.subs = Collections.unmodifiableList(new ArrayList<>(subs));
            this.burn = burn;
            this.pics = Collections.unmodifiableList(new ArrayList<>(pics));
        }

        /** The same plan with {@code sound} for its sound (a rendition's, or what this phone can make). */
        Plan withSound(SoundOut s) {
            return new Plan(way, video, s, why, subs, burn, pics);
        }

        /** The same plan with nothing burnt in (the picture made as it would be otherwise). */
        Plan withoutBurn() {
            return new Plan(way, video, sound, why, subs, -1, pics);
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("way", way.wire()).put("video", video == null ? JSONObject.NULL : video.json())
                    .put("sound", sound == null ? JSONObject.NULL : sound.json()).put("why", new JSONArray(why))
                    .put("subs", new JSONArray(subs)).put("burn", burn < 0 ? JSONObject.NULL : burn)
                    .put("pics", new JSONArray(pics));
        }
    }

    // ---- the plan ----

    /** The size class of a picture: the ladder's short side at or above its own (a 1920x800 film is a 1080 one). */
    static String sizeClass(int w, int h) {
        int lng = Math.max(w, h), shrt = Math.min(w, h);
        String out = null;
        for (int i = 0; i < LADDER.length; i++) {
            if (shrt <= LADDER[i][1] && lng <= LADDER[i][0]) out = CLASSES[i];
        }
        return out;
    }

    /** The step a source's rate needs: 23.976 is 24, 29.97 is 30, 59.94 is 60. */
    static int step(double fps) {
        double f = fps > 0 ? fps : 30;
        for (int s : new int[]{24, 25, 30, 50, 60}) if (f <= s + 0.5) return s;
        return 60;
    }

    /** JSON's {@code v[k]} as a whole number of 0 or more (as serde's as_u64), else -1. */
    private static long whole(JSONObject o, String k) {
        Object x = o == null ? null : o.opt(k);
        if (x instanceof Integer || x instanceof Long) {
            long n = ((Number) x).longValue();
            return n >= 0 ? n : -1;
        }
        return -1;
    }

    private static JSONObject path(JSONObject o, String... keys) {
        for (String k : keys) {
            if (o == null) return null;
            o = o.optJSONObject(k);
        }
        return o;
    }

    private static boolean isTrue(JSONObject o, String k) {
        return o != null && Boolean.TRUE.equals(o.opt(k));
    }

    /**
     * The receiver's decoder for {@code codec} plays {@code w}x{@code h} at {@code fps}: hw.play's, by its rate for the
     * size class; without hw.play, {@code decoders} lists it (H.264 by default) and the size is within its max.
     */
    private static boolean playsSize(JSONObject welcome, String codec, int w, int h, double fps) {
        JSONObject play = path(welcome, "hw", "play", "video");
        if (play != null) {
            JSONObject c = play.optJSONObject(codec);
            if (c == null) return false;
            String cl = sizeClass(w, h);
            if (cl == null) return false;
            long f = whole(c.optJSONObject("fps"), cl);
            return Math.max(0, f) >= step(fps);
        }
        JSONArray d = welcome.optJSONArray("decoders");
        boolean listed = d != null ? lists(d, codec) : codec.equals(AVC);
        int[] max = sizeOf(welcome.opt("max") instanceof String ? welcome.optString("max") : null);
        boolean fits = max != null
                ? Math.max(w, h) <= Math.max(max[0], max[1]) && Math.min(w, h) <= Math.min(max[0], max[1])
                : Math.max(w, h) <= 1920 && Math.min(w, h) <= 1080;
        return listed && fits;
    }

    /**
     * Why the video as it is does not play (null: it does): the codec, size and rate; its profile where hw.play lists
     * them; more than 8 bits only where the decoder says 10bit; Dolby Vision 5 only on a TV that decodes it.
     */
    private static String videoPlays(JSONObject welcome, VideoTrack v) {
        if (!playsSize(welcome, v.codec, v.w, v.h, v.fps)) {
            return "video " + v.codec + " " + v.w + "x" + v.h + "@" + step(v.fps);
        }
        JSONObject c = path(welcome, "hw", "play", "video");
        c = c == null ? null : c.optJSONObject(v.codec);
        if (!v.profile.isEmpty() && c != null) {
            JSONArray p = c.optJSONArray("profiles");
            if (p != null && p.length() > 0 && !lists(p, v.profile)) return "profile " + v.profile + " of " + v.codec;
        }
        if (v.bits > 8 && c != null && !isTrue(c, "10bit")) return v.bits + " bits of " + v.codec;
        if (v.bits > 10) return v.bits + " bits";
        if (v.hdr.equals("dv5") && !lists(welcome.optJSONArray("decoders"), "video/dolby-vision")) {
            return "Dolby Vision 5";
        }
        return null;
    }

    static boolean lists(JSONArray a, String s) {
        for (int i = 0; a != null && i < a.length(); i++) if (s.equals(a.opt(i))) return true;
        return false;
    }

    /**
     * The sound format plays there: hw.play.audio lists it by a way the protocol knows, or (an older receiver)
     * hw.audio lists it; a receiver with neither plays AAC and MP3, as every Android does.
     */
    static boolean soundPlays(JSONObject welcome, String codec) {
        JSONObject audio = path(welcome, "hw", "play", "audio");
        if (audio != null) {
            JSONObject e = audio.optJSONObject(codec);
            Object by = e == null ? null : e.opt("by");
            return by instanceof String && PLAY_SOUND_BY.contains(by);
        }
        JSONObject hw = welcome.optJSONObject("hw");
        JSONArray old = hw == null ? null : hw.optJSONArray("audio");
        if (old != null) return lists(old, codec);
        return codec.equals(AAC) || codec.equals("audio/mpeg");
    }

    /** The receiver's player takes the container: media_types lists it (one without the list takes MP4). */
    private static boolean containerPlays(JSONObject welcome, String container) {
        JSONArray t = welcome.optJSONArray("media_types");
        return t != null ? lists(t, container) : container.equals("video/mp4");
    }

    /** "3840x2160@60" as {3840, 2160}; null when it is not such. */
    static int[] sizeOf(String s) {
        if (s == null) return null;
        String a = s.split("@", -1)[0];
        int x = a.indexOf('x');
        if (x < 0) return null;
        try {
            long w = Long.parseLong(a.substring(0, x)), h = Long.parseLong(a.substring(x + 1));
            if (w < 0 || h < 0 || w > 0xffffffffL || h > 0xffffffffL || w > Integer.MAX_VALUE || h > Integer.MAX_VALUE) {
                return null;
            }
            return new int[]{(int) w, (int) h};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The screen a re-encoded picture is sized for: hw.display.output, else current, else 1920x1080; long side first. */
    private static int[] screen(JSONObject welcome) {
        JSONObject d = path(welcome, "hw", "display");
        int[] s = null;
        if (d != null) {
            if (d.opt("output") instanceof String) s = sizeOf(d.optString("output"));
            if (s == null && d.opt("current") instanceof String) s = sizeOf(d.optString("current"));
        }
        if (s == null) return new int[]{1920, 1080};
        return new int[]{Math.max(s[0], s[1]), Math.min(s[0], s[1])};
    }

    /** {@code w}x{@code h} scaled down (never up) to fit {@code lng}x{@code shrt} in its own shape, even sides. */
    static int[] fit(int w, int h, int lng, int shrt) {
        long sl = Math.max(w, h), ss = Math.min(w, h), bl = lng, bs = shrt;
        long nl, ns;
        if (sl <= bl && ss <= bs) {
            nl = sl;
            ns = ss;
        } else if (sl * bs >= ss * bl) {
            nl = bl;
            ns = ss * bl / sl;
        } else {
            nl = sl * bs / ss;
            ns = bs;
        }
        int el = even(nl), es = even(ns);
        return w >= h ? new int[]{el, es} : new int[]{es, el};
    }

    private static int even(long x) {
        return Math.max((int) x, 2) & ~1;
    }

    /**
     * Bit rate for a re-encoded picture: H.264 at 1080p30 takes 8 Mbit/s, more pixels take more, over 30 fps half as
     * much again; HEVC needs 0.6 of that and AV1 0.5.
     */
    static int kbps(String codec, int w, int h, double fps) {
        double px = ((double) w * (double) h) / (1920.0 * 1080.0);
        double rate = fps > 30.5 ? 1.5 : 1.0;
        double k = codec.equals(AV1) ? 0.5 : codec.equals(HEVC) ? 0.6 : 1.0;
        double v = 8000.0 * px * rate * k;
        long n = v >= 4294967295.0 ? 4294967295L : v <= 0 || Double.isNaN(v) ? 0 : (long) v;
        n = Math.max(1500, Math.min(40000, n));
        return (int) (n / 100 * 100);
    }

    private static boolean contains(List<String> l, String s) {
        return l != null && l.contains(s);
    }

    /**
     * The re-encoded picture: for each codec this phone encodes in hardware (AV1, HEVC, H.264), the biggest size, no
     * bigger than the source and the TV's screen, that the TV's decoder plays at the source's rate, stepping down the
     * ladder; at the smallest a rate over 30 halves. A hardware encoder first, then the biggest picture, then the codec
     * order. 10 bits and HDR only where the source has them, the decoder says 10bit, the screen shows that HDR and the
     * encoder makes the codec in 10 bits; else SDR, tone-mapped from HDR. H.264 on the processor at most 1920x1080;
     * with nothing that fits, H.264 720p.
     */
    private static VideoOut videoOut(JSONObject welcome, VideoTrack v, Encoders enc, String avoid) {
        int[] scr = screen(welcome);
        int[] start = fit(Math.max(v.w, 2), Math.max(v.h, 2), scr[0], scr[1]);
        double srcFps = v.fps > 0 ? v.fps : 30;
        VideoOut best = null;
        long[] bestKey = null;
        for (int rank = 0; rank < ENCODE_ORDER.length; rank++) {
            String codec = ENCODE_ORDER[rank];
            boolean hw = contains(enc.hw, codec);
            if (!(hw || codec.equals(AVC)) || codec.equals(avoid)) continue;
            List<int[]> sizes = new ArrayList<>();
            sizes.add(start);
            for (int[] l : LADDER) {
                int[] f = fit(start[0], start[1], l[0], l[1]);
                if ((long) f[0] * f[1] < (long) start[0] * start[1] && !has(sizes, f)) sizes.add(f);
            }
            int[] found = null;
            double foundFps = 0;
            search:
            for (double fps : new double[]{srcFps, srcFps > 30.5 ? srcFps / 2 : 0}) {
                if (fps <= 0) continue;
                for (int[] s : sizes) {
                    if (playsSize(welcome, codec, s[0], s[1], fps)) {
                        found = s;
                        foundFps = fps;
                        break search;
                    }
                }
            }
            if (found == null) continue;
            // H.264 on the processor: at most 1920x1080
            if (!hw) found = fit(found[0], found[1], 1920, 1080);
            JSONObject c = path(welcome, "hw", "play", "video");
            c = c == null ? null : c.optJSONObject(codec);
            JSONObject display = path(welcome, "hw", "display");
            boolean shows = !v.hdr.isEmpty() && !v.hdr.equals("dv5")
                    && lists(display == null ? null : display.optJSONArray("hdr"), hdrShown(v.hdr));
            boolean ten = v.bits > 8 && isTrue(c, "10bit") && contains(enc.tenBit, codec) && hw;
            int bits = ten && (shows || v.hdr.isEmpty()) ? 10 : 8;
            VideoOut out = new VideoOut(codec, found[0], found[1], Math.round(foundFps * 1000.0) / 1000.0, bits,
                    !v.hdr.isEmpty() && bits == 8, kbps(codec, found[0], found[1], foundFps));
            long[] key = {hw ? 1 : 0, (long) found[0] * found[1], ENCODE_ORDER.length - rank};
            if (bestKey == null || greater(key, bestKey)) {
                best = out;
                bestKey = key;
            }
        }
        if (best != null) return best;
        int[] f = fit(start[0], start[1], 1280, 720);
        return new VideoOut(AVC, f[0], f[1], Math.min(srcFps, 30), 8, !v.hdr.isEmpty(), kbps(AVC, f[0], f[1], 30));
    }

    private static boolean has(List<int[]> l, int[] s) {
        for (int[] x : l) if (x[0] == s[0] && x[1] == s[1]) return true;
        return false;
    }

    private static boolean greater(long[] a, long[] b) {
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return a[i] > b[i];
        return false;
    }

    /** The name display.hdr gives the transfer a source's HDR is in. */
    private static String hdrShown(String hdr) {
        switch (hdr) {
            case "hlg": return "hlg";
            case "dv8": return "hdr10";
            default: return hdr;
        }
    }

    /** The converted sound: AC-3 5.1 for a TV that plays AC-3 and a source of more than two channels, else AAC stereo. */
    private static SoundOut soundOut(JSONObject welcome, SoundTrack a) {
        if (a.ch > 2 && soundPlays(welcome, AC3)) return new SoundOut(AC3, 6, 640);
        return aac();
    }

    static SoundOut aac() {
        return new SoundOut(AAC, 2, 192);
    }

    /** The plan for {@code probe} on the receiver of {@code welcome}, playing sound track {@code track} (0 the first). */
    static Plan plan(JSONObject welcome, Probe probe, int track, Encoders enc) {
        return plan(welcome, probe, track, enc, null);
    }

    /**
     * The plan after the receiver said it cannot decode {@code failed} (its format.codec): the picture re-encoded, in
     * another codec than the one that failed where one fits. {@code failed} null: {@link #plan}.
     */
    static Plan plan(JSONObject welcome, Probe probe, int track, Encoders enc, String failed) {
        return plan(welcome, probe, track, enc, failed, true);
    }

    /**
     * {@link #plan}; {@code burning} false: nothing burnt in (a phone that cannot re-encode the picture to burn a
     * track in still sends the film, without it).
     */
    static Plan plan(JSONObject welcome, Probe probe, int track, Encoders enc, String failed, boolean burning) {
        List<String> why = new ArrayList<>();
        boolean containerOk = containerPlays(welcome, probe.container);
        if (!containerOk) why.add("container " + probe.container);
        boolean videoOk;
        if (probe.v == null) {
            videoOk = true;
        } else if (failed != null) {
            why.add("cannot decode " + failed);
            videoOk = false;
        } else {
            String e = videoPlays(welcome, probe.v);
            if (e != null) why.add(e);
            videoOk = e == null;
        }
        SoundTrack a = track >= 0 && track < probe.a.size() ? probe.a.get(track) : probe.a.isEmpty() ? null : probe.a.get(0);
        boolean soundOk = a == null || soundPlays(welcome, a.codec);
        if (!soundOk) why.add("sound " + a.codec);
        // A conversion goes out as HLS: a receiver whose player does not list it (or that lists nothing) gets the
        // file as it is, as it did before conversions.
        if ((containerOk && videoOk && soundOk) || !lists(welcome.optJSONArray("media_types"), HLS)) {
            if (!containerOk || !videoOk || !soundOk) why.add("no HLS to convert to");
            return new Plan(Way.DIRECT, null, null, why);
        }
        // Leaving the container: what fMP4 does not carry is converted too.
        videoOk = videoOk && (probe.v == null || MP4_VIDEO.contains(probe.v.codec));
        soundOk = soundOk && (a == null || MP4_SOUND.contains(a.codec));
        SoundOut sound = !soundOk && a != null ? soundOut(welcome, a) : null;
        // Picture subtitle tracks of a format the receiver shows (its welcome's sub_types) go beside the film as they
        // are, nothing burnt in.
        JSONArray shows = welcome.optJSONArray("sub_types");
        List<Integer> pics = new ArrayList<>();
        for (int k = 0; k < probe.s.size(); k++) if (beside(probe, shows, k)) pics.add(k);
        // Else the subtitle track shown first, when it is of pictures and the file marks it forced, is burnt into the
        // picture: re-encoded even where it could have been copied. One marked default alone is left out.
        int burn = burning ? shownSub(probe) : -1;
        if (burn >= 0 && !(probe.v != null && probe.s.get(burn).forced && IMAGE_SUBS.contains(probe.s.get(burn).codec)
                && !beside(probe, shows, burn))) {
            burn = -1;
        }
        if (burn >= 0) why.add("subtitles " + probe.s.get(burn).codec + " burnt in (the picture re-encoded)");
        VideoOut video = probe.v != null && (!videoOk || burn >= 0) ? videoOut(welcome, probe.v, enc, failed) : null;
        List<Integer> subs = new ArrayList<>();
        for (int k = 0; k < probe.s.size(); k++) if (TEXT_SUBS.contains(probe.s.get(k).codec)) subs.add(k);
        Way way = video != null ? Way.VIDEO : sound != null ? Way.SOUND : Way.REMUX;
        return new Plan(way, video, sound, why, subs, burn, pics);
    }

    /** Picture subtitle track {@code k} goes beside the film: a picture to show it with, and a receiver that does. */
    private static boolean beside(Probe probe, JSONArray shows, int k) {
        String c = probe.s.get(k).codec;
        return probe.v != null && IMAGE_SUBS.contains(c) && lists(shows, c);
    }

    /**
     * The subtitle track shown first (its place in {@code probe.s}): the first the file marks forced, else the first it
     * marks default, else -1.
     */
    static int shownSub(Probe probe) {
        for (int k = 0; k < probe.s.size(); k++) if (probe.s.get(k).forced) return k;
        for (int k = 0; k < probe.s.size(); k++) if (probe.s.get(k).isDefault) return k;
        return -1;
    }

    /**
     * The codec a receiver's {@code cannot_decode} names ({@code format.codec}, PROTOCOL.md 4b); "" when it names none
     * (the picture is re-encoded all the same).
     */
    static String failedCodec(JSONObject said) {
        JSONObject f = said == null ? null : said.optJSONObject("format");
        return f == null ? "" : f.optString("codec", "");
    }

    /** The name a DLNA sink gives HLS ({@code application/x-mpegURL}...), as it is; null when it lists none. */
    static String sinkHls(List<String> sink) {
        for (String p : sink == null ? Collections.<String>emptyList() : sink) {
            String[] f = p.split(":", -1);
            if (f.length >= 3 && f[0].equals("http-get") && sinkMime(f[2]).equals(HLS)) return f[2];
        }
        return null;
    }

    // ---- TVs without Luch ----

    /** A hardware decoder to {@code w}x{@code h} at 60, in every size class up to it; {@code ten}: 10 bits too. */
    private static JSONObject decoder(int w, int h, boolean ten) throws JSONException {
        JSONObject fps = new JSONObject();
        for (int i = 0; i < LADDER.length; i++) if (LADDER[i][0] <= w && LADDER[i][1] <= h) fps.put(CLASSES[i], 60);
        JSONObject d = new JSONObject().put("decoder", "").put("hw", true).put("max", w + "x" + h).put("max_fps", 60)
                .put("fps", fps);
        if (ten) d.put("10bit", true);
        return d;
    }

    /** A DLNA sink's MIME type as the protocol names it. */
    private static String sinkMime(String m) {
        String l = m.toLowerCase(Locale.ROOT);
        switch (l) {
            case "application/x-mpegurl": case "audio/x-mpegurl": case "audio/mpegurl": return HLS;
            case "video/x-mkv": case "video/mkv": return "video/x-matroska";
            case "video/avi": case "video/x-avi": return "video/x-msvideo";
            case "audio/x-ac3": case "audio/vnd.dolby.dd-raw": return AC3;
            case "audio/x-flac": return "audio/flac";
            case "audio/x-wav": return "audio/wav";
            default: return l;
        }
    }

    /** The word {@code w} stands alone in {@code s} (an "HD" model, not "UHD" or "HDR"). */
    private static boolean hasWord(String s, String w) {
        for (String x : s.split("[^A-Za-z0-9]", -1)) if (x.equals(w)) return true;
        return false;
    }

    /**
     * What a Google Cast, AirPlay or DLNA TV plays, as a Luch receiver's welcome would say it (PROTOCOL.md 4b, "Cast,
     * AirPlay and DLNA TVs"): {@code way} "cast", "airplay" or "dlna", {@code model} the model it announces,
     * {@code sink} a DLNA renderer's GetProtocolInfo sink. A model not known to stop short is taken to play HEVC to 4K
     * in 10 bits, as it would have been sent before.
     */
    static JSONObject tvWelcome(String way, String model, List<String> sink) {
        try {
            JSONObject hd = decoder(1920, 1080, false), hd10 = decoder(1920, 1080, true),
                    uhd10 = decoder(3840, 2160, true);
            List<String> types = new ArrayList<>(), sound, pass;
            JSONObject video = new JSONObject();
            if ("cast".equals(way)) {
                // H.264 stops at 1080p on every Cast device; an "HD" one decodes nothing past 1080p
                JSONObject big = hasWord(model, "HD") ? hd10 : uhd10;
                types.addAll(Arrays.asList("video/mp4", "video/webm", "video/ogg", "audio/mpeg", "audio/mp4",
                        "audio/aac", "audio/flac", "audio/ogg", "audio/wav", HLS));
                video.put(AVC, hd).put("video/x-vnd.on2.vp8", hd).put(HEVC, big).put(VP9, big);
                sound = Arrays.asList(AAC, "audio/mpeg", "audio/opus", "audio/vorbis", "audio/flac", "audio/raw");
                pass = Arrays.asList(AC3, "audio/eac3");
            } else if ("airplay".equals(way)) {
                Integer gen = null;
                if (model.startsWith("AppleTV")) {
                    try {
                        long n = Long.parseLong(model.substring(7).split(",", -1)[0]);
                        if (n >= 0 && n <= 0xffffffffL) gen = (int) Math.min(n, Integer.MAX_VALUE);
                    } catch (NumberFormatException ignored) {
                        // not a generation
                    }
                }
                // an Apple TV before the 4K (AppleTV5,3 and older): H.264 to 1080p only
                if (gen != null && gen < 6) video.put(AVC, hd);
                else video.put(AVC, uhd10).put(HEVC, uhd10);
                types.addAll(Arrays.asList("video/mp4", "video/quicktime", "audio/mpeg", "audio/mp4", "audio/aac",
                        "audio/wav", HLS));
                sound = Arrays.asList(AAC, "audio/alac", "audio/mpeg", "audio/raw");
                pass = Arrays.asList(AC3, "audio/eac3");
            } else {
                for (String p : sink == null ? Collections.<String>emptyList() : sink) {
                    String[] f = p.split(":", -1);
                    if (f.length < 3 || !f[0].equals("http-get") || f[2].isEmpty() || f[2].equals("*")) continue;
                    String m = sinkMime(f[2]);
                    if (!types.contains(m)) types.add(m);
                }
                List<String> s = new ArrayList<>(Arrays.asList(AAC, "audio/mpeg"));
                for (String c : new String[]{AC3, "audio/eac3"}) if (types.contains(c)) s.add(c);
                sound = s;
                pass = Collections.emptyList();
                video.put(AVC, uhd10).put(HEVC, uhd10);
            }
            JSONObject audio = new JSONObject();
            for (String c : sound) audio.put(c, new JSONObject().put("by", "decoder"));
            for (String c : pass) audio.put(c, new JSONObject().put("by", "passthrough"));
            // its screen: the biggest its decoders play, HDR where they decode 10 bits at 4K
            boolean uhd = false;
            for (java.util.Iterator<String> k = video.keys(); k.hasNext(); ) {
                if ("3840x2160".equals(video.getJSONObject(k.next()).optString("max"))) uhd = true;
            }
            JSONObject display = uhd
                    ? new JSONObject().put("output", "3840x2160@60").put("hdr", new JSONArray().put("hdr10").put("hlg"))
                    : new JSONObject().put("output", "1920x1080@60");
            return new JSONObject().put("media_types", new JSONArray(types)).put("hw", new JSONObject()
                    .put("display", display).put("play", new JSONObject().put("v", 1).put("video", video)
                            .put("audio", audio)));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- an init piece's codecs ----

    /**
     * The RFC 6381 names of the tracks in an fMP4 init piece, in its order: avc1.64001F, hvc1.2.4.L153.B0,
     * av01.0.08M.10, vp09.00.31.08, mp4a.40.2, ac-3, ec-3, Opus, fLaC, alac. A master playlist's CODECS says them.
     * Empty when a track cannot be named: a CODECS without one of its tracks would say the variant has none such.
     */
    static List<String> initCodecs(byte[] init) {
        List<String> out = new ArrayList<>();
        return walk(init, 0, init.length, out) ? out : new ArrayList<>();
    }

    /** The boxes in d[from, to): {type, body start, body end}. */
    private static List<int[]> boxes(byte[] d, int from, int to) {
        List<int[]> out = new ArrayList<>();
        long i = from;
        while (i + 8 <= to) {
            int at = (int) i;
            long size = u32(d, at);
            int kind = (int) u32(d, at + 4);
            long head, len;
            if (size == 0) {
                head = 8;
                len = to - i;
            } else if (size == 1 && i + 16 <= to) {
                head = 16;
                long big = (u32(d, at + 8) << 32) | u32(d, at + 12);
                len = big;
            } else {
                head = 8;
                len = size;
            }
            if (len < head || len < 0 || i + len > to) break;
            out.add(new int[]{kind, (int) (i + head), (int) (i + len)});
            i += len;
        }
        return out;
    }

    private static long u32(byte[] d, int i) {
        return ((d[i] & 0xffL) << 24) | ((d[i + 1] & 0xffL) << 16) | ((d[i + 2] & 0xffL) << 8) | (d[i + 3] & 0xffL);
    }

    static int fourcc(String s) {
        return (s.charAt(0) << 24) | (s.charAt(1) << 16) | (s.charAt(2) << 8) | s.charAt(3);
    }

    private static String tag(int k) {
        return new String(new char[]{(char) (k >>> 24 & 0xff), (char) (k >>> 16 & 0xff), (char) (k >>> 8 & 0xff),
                (char) (k & 0xff)});
    }

    private static boolean walk(byte[] d, int from, int to, List<String> out) {
        for (int[] b : boxes(d, from, to)) {
            String k = tag(b[0]);
            switch (k) {
                case "moov": case "trak": case "mdia": case "minf": case "stbl":
                    if (!walk(d, b[1], b[2], out)) return false;
                    break;
                case "stsd":
                    // its version and flags, its count, then the sample entries
                    if (b[2] - b[1] < 8) return false;
                    for (int[] e : boxes(d, b[1] + 8, b[2])) {
                        String c = entryCodec(e[0], d, e[1], e[2]);
                        if (c == null) return false;
                        out.add(c);
                    }
                    break;
                default:
                    break;
            }
        }
        return true;
    }

    /** {body start, end} of the first child box {@code want} after {@code skip} bytes of an entry; null if none. */
    private static int[] child(byte[] d, int from, int to, int skip, String want) {
        if (to - from < skip) return null;
        int w = fourcc(want);
        for (int[] b : boxes(d, from + skip, to)) if (b[0] == w) return new int[]{b[1], b[2]};
        return null;
    }

    private static int at(byte[] d, int[] c, int i) {
        return c[0] + i < c[1] ? d[c[0] + i] & 0xff : -1;
    }

    /** A sample entry's name, from its configuration box where the name carries the profile and level. */
    private static String entryCodec(int kind, byte[] d, int from, int to) {
        String t = tag(kind);
        switch (t) {
            case "avc1": case "avc3": {
                int[] c = child(d, from, to, 78, "avcC");
                if (c == null || at(d, c, 3) < 0) return null;
                return String.format(Locale.ROOT, "%s.%02X%02X%02X", t, at(d, c, 1), at(d, c, 2), at(d, c, 3));
            }
            case "hvc1": case "hev1": {
                int[] c = child(d, from, to, 78, "hvcC");
                if (c == null || at(d, c, 12) < 0) return null;
                int b1 = at(d, c, 1);
                String space = new String[]{"", "A", "B", "C"}[b1 >> 6];
                long compat = ((long) at(d, c, 2) << 24) | (at(d, c, 3) << 16) | (at(d, c, 4) << 8) | at(d, c, 5);
                long rev = Integer.reverse((int) compat) & 0xffffffffL;
                char tier = (b1 & 0x20) != 0 ? 'H' : 'L';
                StringBuilder s = new StringBuilder(String.format(Locale.ROOT, "%s.%s%d.%X.%c%d", t, space, b1 & 0x1f,
                        rev, tier, at(d, c, 12)));
                int[] cons = new int[6];
                for (int i = 0; i < 6; i++) cons[i] = at(d, c, 6 + i);
                int n = 6;
                while (n > 0 && cons[n - 1] == 0) n--;
                for (int i = 0; i < n; i++) s.append('.').append(String.format(Locale.ROOT, "%X", cons[i]));
                return s.toString();
            }
            case "av01": {
                int[] c = child(d, from, to, 78, "av1C");
                if (c == null || at(d, c, 2) < 0) return null;
                int b1 = at(d, c, 1), b2 = at(d, c, 2);
                int depth = (b2 & 0x40) != 0 ? ((b2 & 0x20) != 0 ? 12 : 10) : 8;
                char tier = (b2 & 0x80) != 0 ? 'H' : 'M';
                return String.format(Locale.ROOT, "av01.%d.%02d%c.%02d", b1 >> 5, b1 & 0x1f, tier, depth);
            }
            case "vp09": {
                int[] c = child(d, from, to, 78, "vpcC");
                if (c == null || at(d, c, 6) < 0) return null;
                return String.format(Locale.ROOT, "vp09.%02d.%02d.%02d", at(d, c, 4), at(d, c, 5), at(d, c, 6) >> 4);
            }
            case "mp4a": {
                int[] esds = child(d, from, to, 28, "esds");
                if (esds == null || esds[1] - esds[0] < 4) return null;
                int[] types = esdsTypes(d, esds[0] + 4, esds[1]);
                if (types == null) return null;
                // the audio object type is said for MPEG-4 audio (0x40) only
                return types[1] >= 0 && types[0] == 0x40
                        ? String.format(Locale.ROOT, "mp4a.%X.%d", types[0], types[1])
                        : String.format(Locale.ROOT, "mp4a.%X", types[0]);
            }
            case "ac-3": case "ec-3": case "Opus": case "fLaC": case "alac":
                return t;
            default:
                return null;
        }
    }

    /** A descriptor in d[from, to): {tag, body start, body end}; null when it does not parse. */
    private static int[] desc(byte[] d, int from, int to) {
        if (from >= to) return null;
        int tag = d[from] & 0xff;
        long len = 0;
        int i = from + 1;
        while (true) {
            if (i >= to) return null;
            int b = d[i] & 0xff;
            len = (len << 7) | (b & 0x7f);
            i++;
            if ((b & 0x80) == 0 || i - from > 4) break;
        }
        if (i + len > to) return null;
        return new int[]{tag, i, (int) (i + len)};
    }

    /** {object type, audio object type or -1} of an ES descriptor's decoder config. */
    private static int[] esdsTypes(byte[] d, int from, int to) {
        int[] es = desc(d, from, to);
        if (es == null || es[0] != 3) return null;
        int b = es[1];
        if (b + 2 >= es[2]) return null;
        int flags = d[b + 2] & 0xff;
        int i = b + 3;
        if ((flags & 0x80) != 0) i += 2;
        if ((flags & 0x40) != 0) {
            if (i >= es[2]) return null;
            i += 1 + (d[i] & 0xff);
        }
        if ((flags & 0x20) != 0) i += 2;
        if (i > es[2]) return null;
        int[] dc = desc(d, i, es[2]);
        if (dc == null || dc[0] != 4 || dc[1] >= dc[2]) return null;
        int oti = d[dc[1]] & 0xff;
        int aot = -1;
        if (dc[1] + 13 <= dc[2]) {
            int[] dsi = desc(d, dc[1] + 13, dc[2]);
            if (dsi != null && dsi[0] == 5 && dsi[1] < dsi[2]) {
                int a = (d[dsi[1]] & 0xff) >> 3;
                if (a == 31) {
                    if (dsi[1] + 1 < dsi[2]) aot = 32 + (((d[dsi[1]] & 0x07) << 3) | ((d[dsi[1] + 1] & 0xff) >> 5));
                } else {
                    aot = a;
                }
            }
        }
        return new int[]{oti, aot};
    }

    // ---- the playlists ----

    /** A sound track offered as an HLS audio rendition (EXT-X-MEDIA) beside the picture. */
    static final class AudioAlt {
        final String name, lang, uri;
        final int channels;
        final boolean isDefault;

        AudioAlt(String name, String lang, int channels, String uri, boolean isDefault) {
            this.name = name;
            this.lang = lang == null ? "" : lang;
            this.channels = channels;
            this.uri = uri;
            this.isDefault = isDefault;
        }
    }

    /** The name a rendition is listed under: its title, else its language, else "Sound n"; no quote nor line break. */
    static String altName(String title, String lang, int n) {
        return renditionName(title, lang, "Sound " + n);
    }

    /** The name a subtitle rendition is listed under: its title, else its language, else "Subtitles n"; as altName. */
    static String subName(String title, String lang, int n) {
        return renditionName(title, lang, "Subtitles " + n);
    }

    private static String renditionName(String title, String lang, String none) {
        String name = null;
        for (String s : new String[]{title, lang}) {
            String x = trim(s == null ? "" : s);
            if (!x.isEmpty()) {
                name = x;
                break;
            }
        }
        if (name == null) name = none;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            b.append(c == '"' ? '\'' : c == '\r' || c == '\n' ? ' ' : c);
        }
        return b.toString();
    }

    /** Without white space (Unicode's White_Space, as Rust's trim) at either end. */
    private static String trim(String s) {
        int a = 0, z = s.length();
        while (a < z && space(s.charAt(a))) a++;
        while (z > a && space(s.charAt(z - 1))) z--;
        return s.substring(a, z);
    }

    private static boolean space(char c) {
        return Character.isWhitespace(c) || c == 0x85 || c == 0xa0 || c == 0x1680 || c == 0x2007 || c == 0x202f;
    }

    /**
     * Each sound track's rendition of a converted film (the plan with that track chosen): null copies it. A track the
     * TV plays as it is but an fMP4 piece does not carry goes as AAC; and when the renditions would not all be of one
     * codec, every one not AAC goes as AAC stereo.
     */
    static List<SoundOut> renditionSounds(JSONObject welcome, Probe probe, Encoders enc) {
        List<SoundOut> out = new ArrayList<>();
        for (int k = 0; k < probe.a.size(); k++) {
            Plan p = plan(welcome, probe, k, enc);
            boolean carried = MP4_SOUND.contains(probe.a.get(k).codec);
            out.add(p.way == Way.DIRECT && !carried ? aac() : p.sound);
        }
        TreeSet<String> codecs = new TreeSet<>();
        for (int k = 0; k < out.size(); k++) codecs.add(out.get(k) == null ? probe.a.get(k).codec : out.get(k).codec);
        if (codecs.size() > 1) {
            for (int k = 0; k < out.size(); k++) {
                String c = out.get(k) == null ? probe.a.get(k).codec : out.get(k).codec;
                if (!c.equals(AAC)) out.set(k, aac());
            }
        }
        return out;
    }

    /**
     * A master playlist whose one variant, {@code video} (the picture alone), takes its sound from {@code alts}, each
     * its own media playlist (EXT-X-MEDIA, GROUP-ID "a"). With no alts, {@link #masterPlaylist}.
     */
    static String masterPlaylistAlts(String video, List<String> codecs, long bandwidth, int[] size, List<AudioAlt> alts) {
        return masterPlaylistSubs(video, codecs, bandwidth, size, alts, Collections.<SubAlt>emptyList());
    }

    /** A text subtitle track offered as an HLS subtitle rendition (EXT-X-MEDIA, TYPE=SUBTITLES): one WebVTT piece. */
    static final class SubAlt {
        final String name, lang, uri;
        /** The one shown first ({@link #shownSub}); the file marks it forced. */
        final boolean isDefault, forced;

        SubAlt(String name, String lang, String uri, boolean isDefault, boolean forced) {
            this.name = name;
            this.lang = lang == null ? "" : lang;
            this.uri = uri;
            this.isDefault = isDefault;
            this.forced = forced;
        }
    }

    /** {@code LANGUAGE="..."}, for a tag of letters, digits and hyphens; any other is left out. */
    private static String langAttr(String lang) {
        boolean tag = !lang.isEmpty();
        for (int i = 0; i < lang.length(); i++) {
            char c = lang.charAt(i);
            if (!(c < 128 && (Character.isLetterOrDigit(c) || c == '-'))) tag = false;
        }
        return tag ? "LANGUAGE=\"" + lang + "\"," : "";
    }

    /** Every name in a group its own (RFC 8216 4.3.4.1.1): a repeated one gets its place, "eng (2)". */
    private static List<String> uniqueNames(List<String> names) {
        List<String> out = new ArrayList<>();
        for (int k = 0; k < names.size(); k++) {
            String n = names.get(k);
            out.add(out.contains(n) ? n + " (" + (k + 1) + ")" : n);
        }
        return out;
    }

    /**
     * masterPlaylistAlts with the text subtitle tracks too, each a rendition of group "s" (EXT-X-MEDIA,
     * TYPE=SUBTITLES) the variant names. With no {@code alts}, the variant is {@code video} with its sound; with
     * neither, {@link #masterPlaylist}.
     */
    static String masterPlaylistSubs(String video, List<String> codecs, long bandwidth, int[] size, List<AudioAlt> alts,
                                     List<SubAlt> subs) {
        if (alts.isEmpty() && subs.isEmpty()) return masterPlaylist(video, codecs, bandwidth, size);
        StringBuilder out = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n");
        List<String> names = new ArrayList<>();
        for (AudioAlt a : alts) names.add(a.name);
        names = uniqueNames(names);
        for (int k = 0; k < alts.size(); k++) {
            AudioAlt a = alts.get(k);
            out.append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"").append(names.get(k)).append("\",")
                    .append(langAttr(a.lang)).append("DEFAULT=").append(a.isDefault ? "YES" : "NO")
                    .append(",AUTOSELECT=YES,CHANNELS=\"").append(a.channels).append("\",URI=\"").append(a.uri)
                    .append("\"\n");
        }
        names = new ArrayList<>();
        for (SubAlt s : subs) names.add(s.name);
        names = uniqueNames(names);
        for (int k = 0; k < subs.size(); k++) {
            SubAlt s = subs.get(k);
            // FORCED only where it is YES (RFC 8216 4.3.4.1: absent is NO)
            out.append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"").append(names.get(k)).append("\",")
                    .append(langAttr(s.lang)).append("DEFAULT=").append(s.isDefault ? "YES" : "NO")
                    .append(",AUTOSELECT=YES,").append(s.forced ? "FORCED=YES," : "").append("URI=\"").append(s.uri)
                    .append("\"\n");
        }
        out.append("#EXT-X-STREAM-INF:").append(inf(codecs, bandwidth, size));
        if (!alts.isEmpty()) out.append(",AUDIO=\"a\"");
        if (!subs.isEmpty()) out.append(",SUBTITLES=\"s\"");
        return out.append('\n').append(video).append('\n').toString();
    }

    /** A subtitle rendition's media playlist: one WebVTT piece, {@code 0.vtt}, of the whole film ({@code dur} s). */
    static String subsPlaylist(double dur) {
        double d = Math.max(dur, 0.1);
        return "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + (long) Math.ceil(d)
                + "\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:" + String.format(Locale.ROOT, "%.3f", d)
                + ",\n0.vtt\n#EXT-X-ENDLIST\n";
    }

    /** A cue of a text subtitle track: from {@code startUs} to {@code endUs} (-1: until the next, at most 5 s on). */
    static final class TextCue {
        final long startUs, endUs;
        /** Its text in WebVTT's markup: {@code <i>}, {@code <b>}, {@code <u>}, the rest escaped ({@link #vttEscape}). */
        final String text;

        TextCue(long startUs, long endUs, String text) {
            this.startUs = startUs;
            this.endUs = endUs;
            this.text = text == null ? "" : text;
        }
    }

    /** {@code s} as WebVTT text: its {@code &}, {@code <} and {@code >} as character references. */
    static String vttEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * A text subtitle track's cues as one WebVTT file (PROTOCOL.md 4b, "Subtitles of a converted film"): in order of
     * their start, each with no blank line in it (one would end it), its {@code X-TIMESTAMP-MAP} mapping its times (from
     * the film's start) onto the pieces', which are the film's own times here; a cue with no end lasts until the next
     * one, at most 5 s; one that ends before the film starts, or has no text, is left out.
     */
    static String webvtt(List<TextCue> cues) {
        List<TextCue> in = new ArrayList<>(cues);
        Collections.sort(in, (x, y) -> Long.compare(x.startUs, y.startUs));
        StringBuilder out = new StringBuilder("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n\n");
        for (int i = 0; i < in.size(); i++) {
            TextCue c = in.get(i);
            String text = tidy(c.text);
            if (text.isEmpty()) continue;
            long end = c.endUs;
            if (end <= c.startUs) {
                end = c.startUs + 5_000_000L;
                for (int j = i + 1; j < in.size(); j++) {
                    if (in.get(j).startUs > c.startUs) {
                        end = Math.min(end, in.get(j).startUs);
                        break;
                    }
                }
            }
            if (end <= 0) continue;
            out.append(vttTime(Math.max(0, c.startUs))).append(" --> ").append(vttTime(end)).append('\n')
                    .append(text).append("\n\n");
        }
        return out.toString();
    }

    /** A cue's text with no blank line in it and none around it, no space at its end. */
    private static String tidy(String t) {
        StringBuilder w = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '\r') continue;
            if (c == '\n' && (w.length() == 0 || w.charAt(w.length() - 1) == '\n')) continue;
            w.append(c);
        }
        int n = w.length();
        while (n > 0 && (w.charAt(n - 1) == '\n' || w.charAt(n - 1) == ' ')) n--;
        return w.substring(0, n);
    }

    private static String vttTime(long us) {
        long ms = Math.round(us / 1000.0);
        if (ms < 0) ms = 0;
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000);
    }

    /** A master playlist of one variant, {@code media}, with its CODECS, BANDWIDTH and RESOLUTION. */
    static String masterPlaylist(String media, List<String> codecs, long bandwidth, int[] size) {
        return "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-STREAM-INF:" + inf(codecs, bandwidth, size)
                + "\n" + media + "\n";
    }

    private static String inf(List<String> codecs, long bandwidth, int[] size) {
        StringBuilder s = new StringBuilder("BANDWIDTH=").append(bandwidth);
        if (!codecs.isEmpty()) {
            s.append(",CODECS=\"");
            for (int i = 0; i < codecs.size(); i++) s.append(i > 0 ? "," : "").append(codecs.get(i));
            s.append('"');
        }
        if (size != null) s.append(",RESOLUTION=").append(size[0]).append('x').append(size[1]);
        return s.toString();
    }

    /** A piece's length: a re-encoded picture is cut exactly there; a copied one at the first key frame past it. */
    static final double PIECE_S = 4.0;

    /**
     * Where the pieces start: every PIECE_S seconds for a re-encoded picture, else at the first key frame at least
     * PIECE_S after the last start (luchd's conv::starts).
     */
    static List<Double> starts(double dur, List<Double> keys) {
        List<Double> out = new ArrayList<>();
        out.add(0.0);
        if (keys != null && keys.size() > 1) {
            for (double t : keys) if (t - out.get(out.size() - 1) >= PIECE_S - 1e-6) out.add(t);
            return out;
        }
        for (double t = PIECE_S; t < dur - 0.5; t += PIECE_S) out.add(t);
        return out;
    }

    /** The VOD playlist of pieces starting at {@code starts}, the last one ending at {@code dur}. */
    static String playlist(List<Double> starts, double dur) {
        double[] lens = new double[starts.size()];
        double target = 1;
        for (int i = 0; i < lens.length; i++) {
            double s = starts.get(i);
            double end = i + 1 < starts.size() ? starts.get(i + 1) : Math.max(dur, s + 0.1);
            lens[i] = end - s;
            target = Math.max(target, lens[i]);
        }
        StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:")
                .append((long) Math.ceil(target)).append("\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n")
                .append("#EXT-X-MAP:URI=\"init.mp4\"\n");
        for (int i = 0; i < lens.length; i++) {
            b.append("#EXTINF:").append(String.format(Locale.ROOT, "%.3f", lens[i])).append(",\n").append(i)
                    .append(".m4s\n");
        }
        return b.append("#EXT-X-ENDLIST\n").toString();
    }

    /** What a media message's src says of a conversion: the playlist, its codec, size and rate. */
    static JSONObject src(String url, Probe probe, Plan plan) throws JSONException {
        JSONObject s = new JSONObject().put("url", url).put("mime", HLS);
        String codec = null;
        int w = 0, h = 0;
        double fps = 0;
        if (plan.video != null) {
            codec = plan.video.codec;
            w = plan.video.w;
            h = plan.video.h;
            fps = plan.video.fps;
        } else if (probe.v != null) {
            codec = probe.v.codec;
            w = probe.v.w;
            h = probe.v.h;
            fps = probe.v.fps;
        }
        if (codec != null) {
            String c = codec.startsWith("video/") ? codec.substring(6) : codec;
            s.put("codec", c.replace("av01", "av1").replace("x-vnd.on2.", "")).put("w", w).put("h", h);
            if (fps > 0) s.put("fps", Math.round(fps * 1000.0) / 1000.0);
        }
        return s;
    }
}
