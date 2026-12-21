// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A mirror's frame rate (PROTOCOL.md 5, "Frame rate"): as fast as both screens, the encoder and the decoder go, by
 * the rule every sender shares (luch-parity spec/fps.json; luchd's luch_proto::rate). The receiver's side is the
 * panel's fastest mode of its own size, which {@link MirrorActivity} switches to for a session.
 */
final class FrameRate {
    /** A receiver that says nothing of its screen, and a screen whose refresh is not known, are taken at this. */
    static final int DEFAULT = 60;
    /** The most a mirror carries (protocol/schema/start.json). */
    static final int MAX = 240;
    /** The rates tried on an encoder, fastest first: the screens there are. */
    private static final int[] RATES = {240, 165, 144, 120, 90, 60};
    /** The sender's "Frame rate": 0 for Auto, else the most a second. */
    static final String PREF = "sender_fps";
    /** The choices it offers (StatusActivity), Auto first. */
    static final int[] CHOICES = {0, 120, 60, 30};

    private FrameRate() {
    }

    /** The person's top rate, 0 for Auto. */
    static int chosen(Context context) {
        return context.getSharedPreferences("luch", Context.MODE_PRIVATE).getInt(PREF, 0);
    }

    /** The rate of "WxH@Hz", rounded; 0 when it has none that reads. */
    static int hzOf(String mode) {
        if (mode == null) return 0;
        int at = mode.indexOf('@');
        if (at < 0) return 0;
        try {
            double hz = Double.parseDouble(mode.substring(at + 1).trim());
            return Double.isNaN(hz) || Double.isInfinite(hz) || hz < 0.5 ? 0 : (int) Math.round(hz);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The sides of "WxH" or "WxH@Hz", long side first; null when it does not read (PROTOCOL.md 5, rule 1). */
    static int[] longFirst(String mode) {
        if (mode == null) return null;
        String size = mode.split("@", 2)[0];
        String[] p = size.split("[xX]", -1);
        if (p.length != 2 || !p[0].matches("[0-9]+") || !p[1].matches("[0-9]+")) return null;
        try {
            int w = Integer.parseInt(p[0]), h = Integer.parseInt(p[1]);
            if (w <= 0 || h <= 0) return null;
            return new int[] {Math.max(w, h), Math.min(w, h)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The fastest the receiver's screen shows a picture at: the largest of {@code refresh}, {@code current}'s rate and
     * the rates of the {@code modes} of its panel's size ({@code output}'s, else {@code current}'s, long side first);
     * 0 when it says none.
     */
    static int receiverHz(JSONObject welcome) {
        JSONObject hw = welcome == null ? null : welcome.optJSONObject("hw");
        JSONObject d = hw == null ? null : hw.optJSONObject("display");
        if (d == null) return 0;
        String current = d.opt("current") instanceof String ? d.optString("current") : null;
        String output = d.opt("output") instanceof String ? d.optString("output") : null;
        int[] panel = longFirst(output);
        if (panel == null) panel = longFirst(current);
        int best = hzOf(current);
        Object refresh = d.opt("refresh");
        if (refresh instanceof Integer || refresh instanceof Long) best = Math.max(best, ((Number) refresh).intValue());
        JSONArray modes = d.optJSONArray("modes");
        for (int i = 0; panel != null && modes != null && i < modes.length(); i++) {
            if (!(modes.opt(i) instanceof String)) continue;
            String m = modes.optString(i);
            int[] s = longFirst(m);
            if (s != null && s[0] == panel[0] && s[1] == panel[1]) best = Math.max(best, hzOf(m));
        }
        return best;
    }

    /** A decoder flag of hw.video[codec]: true, false, or null when it is not there (unknown, PROTOCOL.md 5). */
    private static Boolean flag(JSONObject decoder, String name) {
        Object v = decoder == null ? null : decoder.opt(name);
        return v instanceof Boolean ? (Boolean) v : null;
    }

    /**
     * The rate of a mirror of {@code w}x{@code h} in {@code mime} to the receiver of {@code welcome}: the smallest of
     * its screen's (60 when it says none), {@code screenHz} (this phone's; 0: unknown, 60), {@code encoderMax},
     * {@code chosen} (0: Auto) and 240, held down by the decoder's flags at that size.
     */
    static int pick(JSONObject welcome, String mime, int w, int h, int screenHz, int encoderMax, int chosen) {
        int receiver = receiverHz(welcome);
        int fps = Math.min(receiver > 0 ? receiver : DEFAULT, screenHz > 0 ? screenHz : DEFAULT);
        fps = Math.min(fps, encoderMax);
        if (chosen > 0) fps = Math.min(fps, chosen);
        fps = Math.max(1, Math.min(fps, MAX));
        JSONObject hw = welcome == null ? null : welcome.optJSONObject("hw");
        JSONObject video = hw == null ? null : hw.optJSONObject("video");
        JSONObject decoder = video == null ? null : video.optJSONObject(mime);
        boolean big = (long) w * h > 1920L * 1088;
        Boolean at60 = flag(decoder, big ? "2160p60" : "1080p60");
        Boolean at120 = flag(decoder, big ? "2160p120" : "1080p120");
        if (fps > 60 && Boolean.FALSE.equals(at120)) fps = 60;
        if (fps > 30 && Boolean.FALSE.equals(at60)) fps = 30;
        return fps;
    }

    /** The bit rate for {@code bps} (a size's, at 60) at {@code fps}: times √(fps/60) above 60, as luchd's. */
    static int bitRateAt(int bps, int fps) {
        if (fps <= DEFAULT) return bps;
        return (int) Math.round(bps * Math.sqrt(fps / (double) DEFAULT));
    }

    /**
     * The id of the fastest of {@code modes} ({id, width, height, rate} each) of the panel's own size
     * {@code width}x{@code height}: one the system switches to without a resize; -1 for none.
     */
    static int fastestMode(int[][] modes, int width, int height) {
        int fastest = 0, id = -1;
        for (int[] m : modes) {
            if (m[1] == width && m[2] == height && m[3] > fastest) {
                fastest = m[3];
                id = m[0];
            }
        }
        return id;
    }

    /** {@code d}'s modes as {@link #fastestMode} takes them (Android 6+; empty before). */
    static int[][] modes(Display d) {
        if (Build.VERSION.SDK_INT < 23) return new int[0][];
        Display.Mode[] all = d.getSupportedModes();
        int[][] out = new int[all.length][];
        for (int i = 0; i < all.length; i++) {
            Display.Mode m = all[i];
            out[i] = new int[] {m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(), Math.round(m.getRefreshRate())};
        }
        return out;
    }

    /** The fastest this phone's screen draws at its own size: the rate a mirror of it can have; 0 when unknown. */
    static int screenHz(Display d) {
        if (d == null) return 0;
        int now = Math.round(d.getRefreshRate());
        if (Build.VERSION.SDK_INT < 23) return now;
        Display.Mode mode = d.getMode();
        int best = now;
        for (int[] m : modes(d)) {
            if (m[1] == mode.getPhysicalWidth() && m[2] == mode.getPhysicalHeight()) best = Math.max(best, m[3]);
        }
        return best;
    }

    /**
     * The most a second the encoder {@code name} says it makes {@code mime} at {@code w}x{@code h} (Android's own
     * software encoders: 60, as the processor's in every sender); 60 when it does not say.
     */
    static int encoderMax(String name, String mime, int w, int h, boolean software) {
        if (software || name == null) return DEFAULT;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.getName().equals(name)) continue;
                MediaCodecInfo.VideoCapabilities v = info.getCapabilitiesForType(mime).getVideoCapabilities();
                for (int r : RATES) if (v.areSizeAndRateSupported(w, h, r)) return r;
            }
        } catch (RuntimeException ignored) {
        }
        return DEFAULT;
    }
}
