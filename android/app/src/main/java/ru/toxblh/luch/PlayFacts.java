// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * What one playback of cast media really did (PROTOCOL.md 6, a report's {@code play.last}): the decoder the player
 * took, the codec, size and rate, how long the decoder took to start, frames shown and dropped while playing. Set
 * against the criteria ({@link PlayCaps}): a format they called playable that drops a tenth of its frames lowers them
 * for next time, one that plays a minute smoothly at a lowered size raises them again. Plain Java.
 */
final class PlayFacts {
    enum Outcome { NONE, DROPS, SMOOTH }

    /** Below this much playing, or this many frames, a playback says nothing. */
    static final long MIN_MS = 20_000;
    static final int MIN_FRAMES = 300;
    /** A tenth of the frames dropped: too much for the size and rate. */
    static final double DROPS_AT = 0.10;
    /** At most 1 % dropped over a minute: it plays. */
    static final double SMOOTH_AT = 0.01;
    static final long SMOOTH_MS = 60_000;
    private static final double[] RATES = {24, 25, 30, 50, 60};

    final String mime, decoder;
    final boolean hw;
    final int w, h;
    /** The stream's own rate, or 0 or less when it does not say. */
    final float formatFps;
    long initMs = -1;
    long playedMs;
    int rendered, dropped;

    PlayFacts(String mime, String decoder, boolean hw, int w, int h, float fps) {
        this.mime = mime;
        this.decoder = decoder;
        this.hw = hw;
        this.w = w;
        this.h = h;
        this.formatFps = fps;
    }

    void update(long playedMs, int rendered, int dropped) {
        this.playedMs = playedMs;
        this.rendered = rendered;
        this.dropped = dropped;
    }

    /** The stream's rate; when it does not say, counted from the frames, as the nearest usual rate. */
    double fps() {
        if (formatFps > 0) return formatFps;
        if (playedMs <= 0) return 0;
        double r = (rendered + dropped) * 1000.0 / playedMs;
        double best = Math.round(r * 100) / 100.0, off = Double.MAX_VALUE;
        for (double c : RATES) {
            double d = Math.abs(c - r);
            if (d <= c * 0.1 && d < off) {
                best = c;
                off = d;
            }
        }
        return best;
    }

    Outcome outcome() {
        int frames = rendered + dropped;
        if (playedMs < MIN_MS || frames < MIN_FRAMES) return Outcome.NONE;
        double ratio = (double) dropped / frames;
        if (ratio >= DROPS_AT) return Outcome.DROPS;
        if (ratio <= SMOOTH_AT && playedMs >= SMOOTH_MS) return Outcome.SMOOTH;
        return Outcome.NONE;
    }

    private double dropPct() {
        int frames = rendered + dropped;
        return frames == 0 ? 0 : Math.round(dropped * 1000.0 / frames) / 10.0;
    }

    JSONObject toJson() {
        try {
            return new JSONObject()
                    .put("decoder", decoder)
                    .put("hw", hw)
                    .put("codec", mime)
                    .put("size", w + "x" + h)
                    .put("fps", Math.round(fps() * 100) / 100.0)
                    .put("init_ms", initMs)
                    .put("rendered", rendered)
                    .put("dropped", dropped)
                    .put("drop_pct", dropPct())
                    .put("played_s", playedMs / 1000)
                    .put("outcome", outcome().name().toLowerCase(Locale.ROOT));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** "VP9 2160p by c2.android.vp9.decoder (sw), 30 fps, init 45 ms: 180 of 900 dropped (20.0%) in 30 s". */
    String line() {
        double f = fps();
        String rate = f == Math.rint(f) ? String.valueOf((long) f) : String.format(Locale.ROOT, "%.2f", f);
        return PlayCaps.describe(mime, w, h, f) + " by " + decoder + (hw ? " (hw)" : " (sw)") + ", " + rate + " fps"
                + (initMs >= 0 ? ", init " + initMs + " ms" : "") + ": " + dropped + " of " + (rendered + dropped)
                + " dropped (" + String.format(Locale.ROOT, "%.1f", dropPct()) + "%) in " + playedMs / 1000 + " s";
    }
}
