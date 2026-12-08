// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The Android side of {@link PlayCaps}: reads the decoders from MediaCodecList once, keeps what playbacks taught
 * ({@link PlayCaps.Learned}, per firmware) in the preferences, counts formats this TV could not decode, and holds the
 * last playback's facts ({@link PlayFacts}) for the reports (PROTOCOL.md 6, a report's {@code play}).
 */
final class PlayProbe {
    private static final String LEARNED = "play_learned", CANNOT = "play_cannot_decode";
    private static List<PlayCaps.Decoder> decoders;
    private static PlayCaps.Learned learned;
    /** A hardware Dolby Vision decoder is here (PlayCaps.dolbyVision). */
    private static boolean dolbyVision;
    private static volatile PlayCaps current;
    /** The playback now or last: its facts as a report carries them. */
    private static volatile JSONObject last;

    private PlayProbe() {
    }

    /** The criteria, read once (and logged); again after a playback changed them. */
    static PlayCaps caps(Context context) {
        PlayCaps c = current;
        if (c != null) return c;
        synchronized (PlayProbe.class) {
            if (current == null) {
                decoders = read();
                dolbyVision = Luch.mediaDecoders().contains(MediaLink.DOLBY_VISION);
                learned = PlayCaps.Learned.fromJson(prefs(context).getString(LEARNED, null), Build.FINGERPRINT);
                current = PlayCaps.of(decoders, learned, dolbyVision);
                Log.i(LuchService.TAG, "play criteria: " + current.summary());
            }
            return current;
        }
    }

    /** Whether the decoder of that name is a hardware one, as the criteria counted it. */
    static synchronized boolean hardware(Context context, String name) {
        caps(context);
        for (PlayCaps.Decoder d : decoders) if (d.name().equals(name)) return d.hardware();
        return !LowLatencyDecoder.softwareName(name);
    }

    /** The playback's facts so far, for the reports. */
    static void now(PlayFacts f) {
        last = f.toJson();
    }

    /** A playback (or one size of it) is over: its facts are logged and set against the criteria. */
    static void finished(Context context, PlayFacts f) {
        last = f.toJson();
        PlayFacts.Outcome o = f.outcome();
        PlayCaps before = caps(context);
        PlayCaps.Fit fit = before.fit(f.mime, f.w, f.h, f.fps());
        Log.i(LuchService.TAG, "played: " + f.line() + " → " + o.name().toLowerCase(Locale.ROOT)
                + " (criteria: " + fit.level.name().toLowerCase(Locale.ROOT) + ")");
        synchronized (PlayProbe.class) {
            if (!learned.learn(f.mime, f.decoder, f.w, f.h, f.fps(), o)) return;
            prefs(context).edit().putString(LEARNED, learned.toJson().toString()).apply();
            current = PlayCaps.of(decoders, learned, dolbyVision);
        }
        Log.i(LuchService.TAG, "play criteria " + (o == PlayFacts.Outcome.DROPS ? "lowered" : "raised") + " for "
                + f.decoder + ": " + current.summary());
    }

    /**
     * A format this TV's decoders cannot play: not Luch's fault, so no report; counted here (and in the reports'
     * context), logged, and sent as a metric where reports go by themselves. {@code where}: "src" (refused before
     * playing, from the sender's sizes) or "player" (the player found it out).
     */
    static void cannotDecode(Context context, String mime, int w, int h, double fps, String where) {
        String what = PlayCaps.describe(mime, w, h, fps);
        int n;
        synchronized (PlayProbe.class) {
            SharedPreferences p = prefs(context);
            JSONObject counts;
            try {
                counts = new JSONObject(p.getString(CANNOT, "{}"));
            } catch (JSONException e) {
                counts = new JSONObject();
            }
            n = counts.optInt(what) + 1;
            try {
                counts.put(what, n);
            } catch (JSONException ignored) {
            }
            p.edit().putString(CANNOT, counts.toString()).apply();
        }
        Log.i(LuchService.TAG, "cannot decode " + what + " (" + where + ", " + n + " times here); criteria: "
                + caps(context).summary());
        try {
            int s = Math.min(w, h);
            JSONObject tags = new JSONObject().put("codec", mime).put("size", s > 0 ? s + "p" : "?").put("where", where);
            AutoReports.metric(context, "cannot_decode", mime + "|" + (s > 0 ? s + "p" : "?"),
                    "cannot decode: " + what, tags, new JSONObject().put("play", reportContext(context)));
        } catch (JSONException ignored) {
        }
    }

    /**
     * What a report carries about playing (PROTOCOL.md 6): the criteria (one line and in full), the last playback's
     * facts, the formats this TV could not decode. Null before the criteria were read: a crash must not wait for
     * MediaCodecList.
     */
    static JSONObject reportContext(Context context) {
        PlayCaps c = current;
        if (c == null) return null;
        try {
            JSONObject o = new JSONObject().put("criteria", c.summary()).put("hw_play", c.toJson());
            JSONObject l = last;
            if (l != null) o.put("last", l);
            String counts = prefs(context).getString(CANNOT, null);
            if (counts != null) o.put("cannot_decode", new JSONObject(counts));
            return o;
        } catch (JSONException | RuntimeException e) {
            return null;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("luch", Context.MODE_PRIVATE);
    }

    // ---- MediaCodecList -------------------------------------------------------------------------------------

    private static List<PlayCaps.Decoder> read() {
        List<PlayCaps.Decoder> out = new ArrayList<>();
        List<String> wanted = java.util.Arrays.asList(PlayCaps.CODECS);
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                String name = info.getName();
                if (name.endsWith(".secure")) continue;   // for protected content only
                if (Build.VERSION.SDK_INT >= 29 && info.isAlias()) continue;
                boolean hw = Build.VERSION.SDK_INT >= 29 ? info.isHardwareAccelerated() && !info.isSoftwareOnly()
                        : !LowLatencyDecoder.softwareName(name);
                for (String type : info.getSupportedTypes()) {
                    String mime = type.toLowerCase(Locale.ROOT);
                    if (!wanted.contains(mime)) continue;
                    try {
                        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                        MediaCodecInfo.VideoCapabilities v = caps.getVideoCapabilities();
                        if (v != null) out.add(new Android(name, mime, hw, v, caps));
                    } catch (RuntimeException e) {
                        Log.w(LuchService.TAG, "play criteria: " + name + " unreadable: " + e);
                    }
                }
            }
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "play criteria: no decoder list: " + e);
        }
        return out;
    }

    /** One MediaCodecInfo for one type. */
    private static final class Android implements PlayCaps.Decoder {
        private final String name, mime;
        private final boolean hw;
        private final MediaCodecInfo.VideoCapabilities v;
        private final List<String> profiles = new ArrayList<>(), hdr = new ArrayList<>();

        Android(String name, String mime, boolean hw, MediaCodecInfo.VideoCapabilities v,
                MediaCodecInfo.CodecCapabilities caps) {
            this.name = name;
            this.mime = mime;
            this.hw = hw;
            this.v = v;
            MediaCodecInfo.CodecProfileLevel[] levels = caps.profileLevels;
            for (int i = 0; levels != null && i < levels.length; i++) {
                add(profiles, profileName(mime, levels[i].profile));
                add(hdr, hdrName(mime, levels[i].profile));
            }
        }

        private static void add(List<String> l, String s) {
            if (s != null && !l.contains(s)) l.add(s);
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String mime() {
            return mime;
        }

        @Override
        public boolean hardware() {
            return hw;
        }

        @Override
        public boolean sizeSupported(int w, int h) {
            return v.isSizeSupported(w, h);
        }

        @Override
        public Boolean points(int w, int h, int fps) {
            if (Build.VERSION.SDK_INT < 29) return null;
            List<MediaCodecInfo.VideoCapabilities.PerformancePoint> pts = v.getSupportedPerformancePoints();
            if (pts == null || pts.isEmpty()) return null;
            MediaCodecInfo.VideoCapabilities.PerformancePoint need =
                    new MediaCodecInfo.VideoCapabilities.PerformancePoint(w, h, fps);
            for (MediaCodecInfo.VideoCapabilities.PerformancePoint p : pts) if (p.covers(need)) return true;
            return false;
        }

        @Override
        public Double measured(int w, int h) {
            if (Build.VERSION.SDK_INT < 23) return null;
            try {
                android.util.Range<Double> r = v.getAchievableFrameRatesFor(w, h);
                return r == null ? null : r.getUpper();
            } catch (IllegalArgumentException e) {
                return null;   // a size it does not take
            }
        }

        @Override
        public boolean declared(int w, int h, int fps) {
            return v.areSizeAndRateSupported(w, h, fps);
        }

        @Override
        public List<String> profiles() {
            return Collections.unmodifiableList(profiles);
        }

        @Override
        public List<String> hdr() {
            return Collections.unmodifiableList(hdr);
        }
    }

    // The profile constants are plain ints; those added after Android 5 are written out as numbers, so lint has
    // nothing to say and old systems are not asked for fields they lack (the values are fixed by the platform).

    static String profileName(String mime, int p) {
        switch (mime) {
            case "video/avc":
                if (p == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline || p == 0x10000) return "baseline";
                if (p == MediaCodecInfo.CodecProfileLevel.AVCProfileMain) return "main";
                if (p == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh || p == 0x80000) return "high";
                if (p == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10) return "high10";
                return null;
            case "video/hevc":
                if (p == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain) return "main";
                if (p == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 || p == 0x1000 || p == 0x2000) {
                    return "main10";   // Main10, Main10HDR10, Main10HDR10Plus
                }
                return null;
            case "video/x-vnd.on2.vp9":
                if (p == 0x01) return "0";
                if (p == 0x02) return "1";
                if (p == 0x04 || p == 0x1000 || p == 0x4000) return "2";   // 2, 2HDR, 2HDR10Plus
                if (p == 0x08 || p == 0x2000 || p == 0x8000) return "3";
                return null;
            case "video/av01":
                if (p == 0x1) return "main";
                if (p == 0x2 || p == 0x1000 || p == 0x2000) return "main10";
                return null;
            default:
                return null;
        }
    }

    static String hdrName(String mime, int p) {
        switch (mime) {
            case "video/hevc":
                return p == 0x1000 ? "hdr10" : p == 0x2000 ? "hdr10plus" : null;
            case "video/x-vnd.on2.vp9":
                return p == 0x1000 || p == 0x2000 ? "hdr10" : p == 0x4000 || p == 0x8000 ? "hdr10plus" : null;
            case "video/av01":
                return p == 0x1000 ? "hdr10" : p == 0x2000 ? "hdr10plus" : null;
            default:
                return null;
        }
    }
}
