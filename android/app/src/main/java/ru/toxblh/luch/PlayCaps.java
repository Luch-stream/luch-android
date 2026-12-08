// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What this TV plays (PROTOCOL.md 5, {@code hw.play}): per codec, the largest size at each frame rate its decoders
 * can do, hardware first and software as the fallback, with profiles, 10-bit and HDR. The rate of a size comes from
 * the decoder's performance points (Android 10+) where it lists any, else from its measured ("achievable") rates for
 * that size, else from what it declares; a size and rate a playback here dropped too many frames at is taken back
 * ({@link Learned}, kept per firmware). Plain Java: {@link PlayProbe} reads Android's decoders into it.
 */
final class PlayCaps {
    /** The video codecs the criteria cover; any other type is {@link Level#UNKNOWN}, for the player to try. */
    static final String[] CODECS = {"video/avc", "video/hevc", "video/x-vnd.on2.vp9", "video/av01", "video/x-vnd.on2.vp8"};
    /** The sizes the criteria list, by their short side. */
    static final int[][] LADDER = {{3840, 2160}, {2560, 1440}, {1920, 1080}, {1280, 720}, {854, 480}};
    /** The frame rates a size is checked at, highest first. */
    static final int[] STEPS = {60, 50, 30, 25, 24};
    /** A measured rate this close under a step still counts as that step (58 measured is a 60 fps decoder). */
    static final double MEASURED_SLACK = 0.9;
    private static final List<String> TEN_BIT = Arrays.asList("main10", "high10", "2", "3");

    /** One decoder for one MIME type, as MediaCodecList describes it. */
    interface Decoder {
        String name();

        String mime();

        boolean hardware();

        boolean sizeSupported(int w, int h);

        /** Whether its performance points cover this; null when it lists none (before Android 10, or none given). */
        Boolean points(int w, int h, int fps);

        /** The upper bound of its measured frame rates for this size; null when not measured. */
        Double measured(int w, int h);

        /** What it declares it supports (areSizeAndRateSupported). */
        boolean declared(int w, int h, int fps);

        /** Profile names: "baseline", "main", "high", "high10" (AVC), "main", "main10" (HEVC, AV1), "0".."3" (VP9). */
        List<String> profiles();

        /** HDR formats its profiles decode: "hdr10", "hdr10plus". */
        List<String> hdr();
    }

    /** How well a format fits; {@code rank} orders them, lower is better. */
    enum Level {
        /** A hardware decoder can. */
        HARDWARE(0),
        /** Only a software decoder can. */
        SOFTWARE(1),
        /** A decoder says it can, but dropped too many frames at this size and rate here. */
        LOWERED(2),
        /** No decoder can: the TV's limit. */
        NO(3),
        /** Not a codec the criteria cover (or no size given): for the player to find out. */
        UNKNOWN(0);

        final int rank;

        Level(int rank) {
            this.rank = rank;
        }
    }

    static final class Fit {
        final Level level;
        /** The decoder that would play it, or null. */
        final String decoder;

        Fit(Level level, String decoder) {
            this.level = level;
            this.decoder = decoder;
        }
    }

    private final Map<String, List<Decoder>> byMime = new LinkedHashMap<>();
    private final Map<String, Long> limits;
    /**
     * A hardware Dolby Vision decoder is here: it plays every profile (MediaLink). The criteria do not list it, as
     * its sizes and rates are its HEVC or AV1 decoder's.
     */
    final boolean dolbyVision;

    private PlayCaps(List<Decoder> decoders, Map<String, Long> limits, boolean dolbyVision) {
        this.limits = limits;
        this.dolbyVision = dolbyVision;
        for (String m : CODECS) byMime.put(m, new ArrayList<>());
        // Hardware first, each kind in the system's order (its preferred decoder first).
        for (boolean hw : new boolean[]{true, false}) {
            for (Decoder d : decoders) {
                List<Decoder> l = byMime.get(d.mime());
                if (l != null && d.hardware() == hw) l.add(d);
            }
        }
    }

    static PlayCaps of(List<Decoder> decoders, Learned learned) {
        return of(decoders, learned, false);
    }

    static PlayCaps of(List<Decoder> decoders, Learned learned, boolean dolbyVision) {
        return new PlayCaps(decoders, learned.snapshot(), dolbyVision);
    }

    // ---- what a decoder does at a size ----------------------------------------------------------------------

    /** Where the rate of a size came from: "points", "measured" or "declared"; null when the decoder cannot. */
    private static String can(Decoder d, int w, int h, int fps) {
        if (!d.sizeSupported(w, h)) return null;
        Boolean p = d.points(w, h, fps);
        if (p != null) return p ? "points" : null;
        Double m = d.measured(w, h);
        if (m != null) return m >= fps * MEASURED_SLACK ? "measured" : null;
        return d.declared(w, h, fps) ? "declared" : null;
    }

    private long limit(Decoder d) {
        Long l = limits.get(key(d.mime(), d.name()));
        return l == null ? 0 : l;
    }

    private static boolean under(long limit, int w, int h, int fps) {
        return limit <= 0 || (long) w * h * fps < limit;
    }

    /** A rate not given is taken as 30, the usual rate of web video. */
    static final int UNKNOWN_FPS = 30;

    private static int need(double fps) {
        return fps > 0 ? (int) Math.max(1, Math.round(fps)) : UNKNOWN_FPS;
    }

    /** How a format would play here: {@code fps} 0 or less when unknown (taken as 30); no size: any decoder will do. */
    Fit fit(String mime, int w, int h, double fps) {
        List<Decoder> ds = mime == null ? null : byMime.get(mime.toLowerCase(Locale.ROOT));
        if (ds == null) return new Fit(Level.UNKNOWN, null);
        if (ds.isEmpty()) return new Fit(Level.NO, null);
        if (w <= 0 || h <= 0) {
            Decoder d = ds.get(0);
            return new Fit(d.hardware() ? Level.HARDWARE : Level.SOFTWARE, d.name());
        }
        int lw = Math.max(w, h), lh = Math.min(w, h);
        int f = need(fps);
        Decoder lowered = null;
        for (Decoder d : ds) {
            if (can(d, lw, lh, f) == null) continue;
            if (!under(limit(d), lw, lh, f)) {
                if (lowered == null) lowered = d;
                continue;
            }
            return new Fit(d.hardware() ? Level.HARDWARE : Level.SOFTWARE, d.name());
        }
        return lowered != null ? new Fit(Level.LOWERED, lowered.name()) : new Fit(Level.NO, null);
    }

    /**
     * The player's decoders for a format ({@code names}, in the system's order) with the one the criteria picked
     * first: the player takes the first that says it can, which would be a lowered hardware decoder that drops
     * frames again where a software one plays it. The others stay behind it, in their order. As indexes into
     * {@code names}, which may name a decoder twice (under another MIME type): its first is the one moved.
     */
    List<Integer> order(String mime, int w, int h, double fps, List<String> names) {
        Fit fit = fit(mime, w, h, fps);
        int pick = (fit.level == Level.HARDWARE || fit.level == Level.SOFTWARE) && fit.decoder != null
                ? names.indexOf(fit.decoder) : -1;
        List<Integer> out = new ArrayList<>(names.size());
        if (pick > 0) out.add(pick);
        for (int i = 0; i < names.size(); i++) if (i != pick || pick <= 0) out.add(i);
        return out;
    }

    // ---- the criteria as sent -------------------------------------------------------------------------------

    /** A decoder's ladder: the highest step at each size, as declared and as it stands after what was learned. */
    private static final class Ladder {
        final Decoder d;
        final int[] declared = new int[LADDER.length], now = new int[LADDER.length];
        final String[] by = new String[LADDER.length];

        Ladder(Decoder d, long limit) {
            this.d = d;
            for (int i = 0; i < LADDER.length; i++) {
                int w = LADDER[i][0], h = LADDER[i][1];
                for (int s : STEPS) {
                    String src = can(d, w, h, s);
                    if (src == null) continue;
                    if (declared[i] == 0) declared[i] = s;
                    if (under(limit, w, h, s)) {
                        now[i] = s;
                        by[i] = src;
                        break;
                    }
                }
            }
        }

        /** The largest size it plays (index into LADDER), or -1. */
        int top() {
            for (int i = 0; i < LADDER.length; i++) if (now[i] > 0) return i;
            return -1;
        }

        /** Larger sizes first, then higher rates. */
        boolean beats(Ladder o) {
            for (int i = 0; i < LADDER.length; i++) {
                if (now[i] != o.now[i]) return now[i] > o.now[i];
            }
            return false;
        }

        JSONObject json() throws JSONException {
            JSONObject o = new JSONObject().put("decoder", d.name()).put("hw", d.hardware());
            int top = top();
            o.put("max", top < 0 ? "" : LADDER[top][0] + "x" + LADDER[top][1]);
            o.put("max_fps", top < 0 ? 0 : now[top]);
            JSONObject fps = new JSONObject();
            for (int i = 0; i < LADDER.length; i++) fps.put(String.valueOf(LADDER[i][1]), now[i]);
            o.put("fps", fps);
            return o;
        }
    }

    /**
     * {@code {"v":1,"video":{"<mime>":{decoder, hw, max, max_fps, fps:{"2160":30,...}, by, profiles, 10bit, hdr,
     * lowered?, fallback?}}}}: PROTOCOL.md 5.
     */
    JSONObject toJson() {
        JSONObject video = new JSONObject();
        try {
            for (Map.Entry<String, List<Decoder>> e : byMime.entrySet()) {
                Ladder best = null, sw = null;
                for (Decoder d : e.getValue()) {
                    Ladder l = new Ladder(d, limit(d));
                    if (d.hardware()) {
                        if (best == null || l.beats(best)) best = l;
                    } else if (sw == null || l.beats(sw)) {
                        sw = l;
                    }
                }
                if (best == null) {
                    best = sw;
                    sw = null;
                }
                if (best == null) continue;
                JSONObject c = best.json();
                int top = best.top();
                c.put("by", top < 0 ? "declared" : best.by[top]);
                c.put("profiles", new JSONArray(best.d.profiles()));
                boolean ten = false;
                for (String p : best.d.profiles()) ten |= TEN_BIT.contains(p);
                c.put("10bit", ten);
                c.put("hdr", new JSONArray(best.d.hdr()));
                JSONObject lowered = new JSONObject();
                for (int i = 0; i < LADDER.length; i++) {
                    if (best.declared[i] > best.now[i]) lowered.put(String.valueOf(LADDER[i][1]), best.declared[i]);
                }
                if (lowered.length() > 0) c.put("lowered", lowered);
                if (sw != null && sw.top() >= 0) c.put("fallback", sw.json());
                video.put(e.getKey(), c);
            }
            return new JSONObject().put("v", 1).put("video", video);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** One line for the log: "VP9 1080p60 hw, 1080p60 sw; HEVC 2160p60 hw 10bit hdr10; ...". */
    String summary() {
        JSONObject video = toJson().optJSONObject("video");
        if (video == null) return "";
        StringBuilder b = new StringBuilder();
        for (String m : CODECS) {
            JSONObject c = video.optJSONObject(m);
            if (b.length() > 0) b.append("; ");
            b.append(codecName(m)).append(' ');
            if (c == null) {
                b.append("none");
                continue;
            }
            b.append(size(c)).append(c.optBoolean("hw") ? " hw" : " sw");
            if (c.optBoolean("10bit")) b.append(" 10bit");
            JSONArray hdr = c.optJSONArray("hdr");
            for (int i = 0; hdr != null && i < hdr.length(); i++) b.append(' ').append(hdr.optString(i));
            JSONObject fb = c.optJSONObject("fallback");
            if (fb != null) b.append(", ").append(size(fb)).append(" sw");
            if (c.has("lowered")) b.append(" (lowered ").append(c.optJSONObject("lowered")).append(')');
        }
        return b.toString();
    }

    private static String size(JSONObject c) {
        String max = c.optString("max");
        int x = max.indexOf('x');
        return x < 0 ? "-" : max.substring(x + 1) + "p" + c.optInt("max_fps");
    }

    // ---- names and verdicts ---------------------------------------------------------------------------------

    static String codecName(String mime) {
        switch (mime == null ? "" : mime.toLowerCase(Locale.ROOT)) {
            case "video/avc": return "H.264";
            case "video/hevc": return "HEVC";
            case "video/x-vnd.on2.vp9": return "VP9";
            case "video/x-vnd.on2.vp8": return "VP8";
            case "video/av01": return "AV1";
            case "video/dolby-vision": return "Dolby Vision";
            default: return mime == null ? "?" : mime;
        }
    }

    /** "VP9 2160p", "HEVC 2160p60": the short side, and the rate when above 30. */
    static String describe(String mime, int w, int h, double fps) {
        int s = Math.min(w, h);
        if (s <= 0) return codecName(mime);
        String out = codecName(mime) + " " + s + "p";
        return fps > 30.5 ? out + Math.round(fps) : out;
    }

    /** What the sender is told, in the protocol's {@code detail}. */
    static String cannotDecodeDetail(String mime, int w, int h, double fps) {
        return "this TV cannot decode " + describe(mime, w, h, fps);
    }

    private static final List<String> DECODER_ERRORS = Arrays.asList("ERROR_CODE_DECODER_INIT_FAILED",
            "ERROR_CODE_DECODER_QUERY_FAILED", "ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES",
            "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED");

    /**
     * Whether a player error is the TV's limit, not Luch's fault: a decoder error ({@code code}, the player's error
     * name) on a format the player had found beyond its decoders ({@code handled} false) or the criteria said no
     * decoder plays. A decoder that said it can and failed is a report.
     */
    static boolean cannotDecode(String code, boolean handled, Level level) {
        return DECODER_ERRORS.contains(code) && (!handled || level == Level.NO);
    }

    static String key(String mime, String decoder) {
        return mime.toLowerCase(Locale.ROOT) + "|" + decoder;
    }

    // ---- what was learned -----------------------------------------------------------------------------------

    /**
     * Sizes and rates a decoder dropped too many frames at here: per codec and decoder, the lowest pixel rate
     * (width × height × fps) that dropped; from it up the decoder is {@link Level#LOWERED}. A smooth playback at or
     * above it takes it away. Kept for one firmware ({@code fingerprint}): an update may bring other decoders.
     */
    static final class Learned {
        final String fingerprint;
        private final Map<String, Long> limits = new HashMap<>();

        Learned(String fingerprint) {
            this.fingerprint = fingerprint == null ? "" : fingerprint;
        }

        /** Takes a playback's outcome; true when the criteria changed. */
        synchronized boolean learn(String mime, String decoder, int w, int h, double fps, PlayFacts.Outcome o) {
            if (mime == null || decoder == null || w <= 0 || h <= 0) return false;
            String k = key(mime, decoder);
            long rate = (long) w * h * need(fps);
            Long old = limits.get(k);
            if (o == PlayFacts.Outcome.DROPS) {
                if (old != null && old <= rate) return false;
                limits.put(k, rate);
                return true;
            }
            if (o == PlayFacts.Outcome.SMOOTH && old != null && rate >= old) {
                limits.remove(k);
                return true;
            }
            return false;
        }

        synchronized Map<String, Long> snapshot() {
            return Collections.unmodifiableMap(new HashMap<>(limits));
        }

        synchronized JSONObject toJson() {
            JSONObject l = new JSONObject();
            try {
                for (Map.Entry<String, Long> e : limits.entrySet()) l.put(e.getKey(), e.getValue());
                return new JSONObject().put("fingerprint", fingerprint).put("limits", l);
            } catch (JSONException e) {
                return new JSONObject();
            }
        }

        /** What was kept, or nothing when it was for another firmware or unreadable. */
        static Learned fromJson(String s, String fingerprint) {
            Learned out = new Learned(fingerprint);
            if (s == null || s.isEmpty()) return out;
            try {
                JSONObject o = new JSONObject(s);
                if (!out.fingerprint.equals(o.optString("fingerprint"))) return out;
                JSONObject l = o.optJSONObject("limits");
                for (Iterator<String> it = l == null ? null : l.keys(); it != null && it.hasNext(); ) {
                    String k = it.next();
                    long v = l.optLong(k);
                    if (v > 0) out.limits.put(k, v);
                }
            } catch (JSONException ignored) {
                // unreadable: start again
            }
            return out;
        }
    }
}
