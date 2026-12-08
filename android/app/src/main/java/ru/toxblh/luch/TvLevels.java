// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A TV's volume, and its battery when it has one, as the phone shows them under its name (PROTOCOL.md 4e): from the
 * welcome of a short probe when the TVs page opens, and from what a show hears after it. The reading and the text are
 * the same on every sender (luch-parity's spec/levels.json); the instance part is plain Java with a JVM test.
 */
final class TvLevels {
    /** How long a TV has to answer the probe; one that does not keeps what was known. */
    static final int ASK_MS = 1500;
    /** A TV asked this recently is not asked again when the page draws itself anew. */
    private static final long AGAIN_MS = 10_000;

    Integer volume;
    boolean muted;
    Integer battery;
    boolean charging;

    /** The welcome's {@code volume} and {@code hw.device}. */
    void welcome(JSONObject w) {
        Object v = w.opt("volume");
        volume = null;
        muted = false;
        if (v instanceof JSONObject) volume((JSONObject) v);
        JSONObject hw = w.optJSONObject("hw");
        JSONObject device = hw == null ? null : hw.optJSONObject("device");
        battery = null;
        charging = false;
        if (device != null) device(device);
    }

    /** A line the TV sent: {@code volume}, {@code device} or {@code stats}; any other changes nothing. */
    void heard(JSONObject m) {
        switch (m.optString("t")) {
            case "volume":
                volume(m);
                break;
            case "device":
            case "stats":
                device(m);
                break;
            default:
                break;
        }
    }

    /** A Cast receiver's status: {@code volume.level} 0..1 and {@code volume.muted}. */
    void cast(JSONObject status) {
        JSONObject v = status.optJSONObject("volume");
        Double level = v == null ? null : number(v.opt("level"));
        volume = level == null ? null : percent(level * 100);
        muted = v != null && Boolean.TRUE.equals(bool(v.opt("muted")));
    }

    /** A DLNA renderer's GetVolume and GetMute answers, as their text. */
    void dlna(String currentVolume, String currentMute) {
        Double level = null;
        try {
            if (currentVolume != null) level = Double.valueOf(currentVolume.trim());
        } catch (NumberFormatException ignored) {
        }
        volume = level == null || level.isNaN() ? null : percent(level);
        String m = currentMute == null ? "" : currentMute.trim();
        muted = "1".equals(m) || "true".equalsIgnoreCase(m);
    }

    /** "🔊 35% · 🔋 80%", the same on every sender; empty when nothing is known. */
    String text() {
        StringBuilder sb = new StringBuilder();
        if (volume != null) sb.append(muted ? "🔇 " : "🔊 ").append(volume).append('%');
        if (battery != null) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(charging ? "🔌 " : battery <= 20 ? "🪫 " : "🔋 ").append(battery).append('%');
        }
        return sb.toString();
    }

    private void volume(JSONObject v) {
        Double level = number(v.opt("level"));
        if (level == null) {
            // A volume line without a level that reads says nothing of the level; a muted one still says that.
            if (v.has("level")) volume = null;
        } else {
            volume = percent(level);
        }
        if (v.has("muted") || v.has("level")) muted = Boolean.TRUE.equals(bool(v.opt("muted")));
    }

    private void device(JSONObject d) {
        if (d.has("battery")) {
            Double b = number(d.opt("battery"));
            battery = b == null ? null : percent(b);
        }
        if (d.has("charging")) charging = Boolean.TRUE.equals(bool(d.opt("charging")));
    }

    private static Double number(Object o) {
        if (!(o instanceof Number)) return null;
        double d = ((Number) o).doubleValue();
        return Double.isNaN(d) || Double.isInfinite(d) ? null : d;
    }

    private static Boolean bool(Object o) {
        return o instanceof Boolean ? (Boolean) o : null;
    }

    /** A whole percent, halves up, held to 0..100. */
    private static int percent(double d) {
        return (int) Math.max(0, Math.min(100, Math.floor(d + 0.5)));
    }

    // ---- what the phone knows of each TV --------------------------------------------------------------------------

    private static final Map<String, TvLevels> KNOWN = new ConcurrentHashMap<>();
    private static final Map<String, Long> ASKED = new ConcurrentHashMap<>();
    private static final ExecutorService ASKS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "luch-levels");
        t.setDaemon(true);
        return t;
    });

    /** Told when a TV's levels changed, on the thread that heard it. */
    interface Changed {
        void changed(String receiverId);
    }

    private static volatile Changed changed;

    static void onChange(Changed c) {
        changed = c;
    }

    /** The text for a TV, empty when nothing is known of it. */
    static String text(String receiverId) {
        TvLevels l = KNOWN.get(receiverId);
        return l == null ? "" : l.text();
    }

    /** A show to this TV heard a line: its volume, battery and stats keep the TVs page current. */
    static void heard(String receiverId, JSONObject m) {
        String t = m.optString("t");
        if (!"volume".equals(t) && !"device".equals(t) && !"stats".equals(t)) return;
        String before = text(receiverId);
        TvLevels l = KNOWN.get(receiverId);
        if (l == null) KNOWN.put(receiverId, l = new TvLevels());   // computeIfAbsent is Android 7+
        l.heard(m);
        if (!before.equals(text(receiverId))) tell(receiverId);
    }

    /** For tests: nothing known. */
    static void forget() {
        KNOWN.clear();
        ASKED.clear();
    }

    /**
     * Asks each TV for its welcome with a probe (PROTOCOL.md 1b, 4e), all at once, and never waits: each answer is told
     * as it comes. A TV asked in the last ten seconds is skipped, so drawing the page anew asks nothing.
     */
    static void ask(Context context, List<Luch.Receiver> tvs) {
        long now = SystemClock.elapsedRealtime();
        for (Luch.Receiver r : tvs) {
            Long at = ASKED.get(r.id);
            if (at != null && now - at < AGAIN_MS) continue;
            ASKED.put(r.id, now);
            ASKS.execute(() -> {
                JSONObject w = Link.probe(context, r, ASK_MS);
                if (w == null || !"welcome".equals(w.optString("t"))) return;
                String before = text(r.id);
                TvLevels l = new TvLevels();
                l.welcome(w);
                KNOWN.put(r.id, l);
                if (!before.equals(text(r.id))) tell(r.id);
            });
        }
    }

    private static void tell(String receiverId) {
        Changed c = changed;
        if (c != null) c.changed(receiverId);
    }
}
