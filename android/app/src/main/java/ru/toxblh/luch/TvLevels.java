// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.os.Build;

import org.json.JSONObject;

import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A TV's volume, and its battery when it has one, as the phone shows them under its name (PROTOCOL.md 4e): from the
 * welcome of a short probe when the TVs page opens (a TV without Luch: its Cast status or its DLNA volume), and from
 * what a show hears after it. The reading and the text are
 * the same on every sender (luch-parity's spec/levels.json); the instance part is plain Java with a JVM test.
 */
final class TvLevels {
    /** How long a TV has to answer the probe, connecting and answering together; one that does not keeps what was known. */
    static final int ASK_MS = 1500;
    /** A TV asked this recently, answered or not, is not asked again (PROTOCOL.md 4e, "Whom it asks"). */
    static final long AGAIN_MS = 5_000;
    /** A failed query keeps values younger than this, and clears older ones. */
    static final long STALE_MS = 120_000;

    private Integer volume;
    private boolean muted;
    private Integer battery;
    private boolean charging;

    /**
     * The welcome's {@code volume} and {@code hw.device}. Each value is kept until a good one replaces it: a welcome
     * without a volume, or with {@code "volume":null}, keeps the one known.
     */
    void welcome(JSONObject w) {
        JSONObject v = w.optJSONObject("volume");
        if (v != null) volume(v);
        JSONObject hw = w.optJSONObject("hw");
        JSONObject device = hw == null ? null : hw.optJSONObject("device");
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

    /** A Cast receiver's status: {@code volume.level} 0..1 and {@code volume.muted}, each kept when missing or bad. */
    void cast(JSONObject status) {
        JSONObject v = status.optJSONObject("volume");
        if (v == null) return;
        Double level = number(v.opt("level"));
        if (level != null) volume = percent(level * 100);
        Boolean m = bool(v.opt("muted"));
        if (m != null) muted = m;
    }

    /** A DLNA renderer's GetVolume and GetMute answers, as their text; one missing or unreadable keeps its value. */
    void dlna(String currentVolume, String currentMute) {
        Double level = null;
        try {
            if (currentVolume != null) level = Double.valueOf(currentVolume.trim());
        } catch (NumberFormatException ignored) {
        }
        if (level != null && !level.isNaN() && !level.isInfinite()) volume = percent(level);
        String m = currentMute == null ? "" : currentMute.trim();
        if ("1".equals(m) || "true".equalsIgnoreCase(m)) muted = true;
        else if ("0".equals(m) || "false".equalsIgnoreCase(m)) muted = false;
    }

    /** A query of this TV failed {@code heardAgoMs} after its values were last heard: old ones are cleared. */
    void probeFailed(long heardAgoMs) {
        if (heardAgoMs < STALE_MS) return;
        volume = null;
        muted = false;
        battery = null;
        charging = false;
    }

    /** "🔊 35% · 🔋 80%" as this system shows it: 🪫 only from Android 13, which has it. */
    String text() {
        return text(Build.VERSION.SDK_INT >= 33);
    }

    /**
     * "🔊 35% · 🔋 80%", the same on every sender; empty when nothing is known. {@code lowGlyph}: the system has 🪫
     * (U+1FAAB, Emoji 14); without it a low battery reads "🔋 15% !". A full battery (100%) is not shown.
     */
    String text(boolean lowGlyph) {
        StringBuilder sb = new StringBuilder();
        if (volume != null) sb.append(muted ? "🔇 " : "🔊 ").append(volume).append('%');
        if (battery != null && battery < 100) {
            if (sb.length() > 0) sb.append(" · ");
            boolean low = !charging && battery <= 20;
            sb.append(charging ? "🔌 " : low && lowGlyph ? "🪫 " : "🔋 ").append(battery).append('%');
            if (low && !lowGlyph) sb.append(" !");
        }
        return sb.toString();
    }

    /**
     * Whether a TV is asked now (PROTOCOL.md 4e, luch-parity's levels.json "ask"): it speaks the probe ({@code tls}:
     * its last welcome carried tls_port or its TXT tls), this phone is not connected or sending to it, and it was not
     * asked in the last 5 s ({@code askedAgoMs} null: never).
     */
    static boolean shouldAsk(boolean tls, boolean connected, Long askedAgoMs) {
        return tls && !connected && (askedAgoMs == null || askedAgoMs >= AGAIN_MS);
    }

    private void volume(JSONObject v) {
        Double level = number(v.opt("level"));
        if (level != null) volume = percent(level);
        Boolean m = bool(v.opt("muted"));
        if (m != null) muted = m;
    }

    private void device(JSONObject d) {
        Double b = number(d.opt("battery"));
        if (b != null) battery = percent(b);
        Boolean c = bool(d.opt("charging"));
        if (c != null) charging = c;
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

    /** One TV as the phone knows it; read and changed only while holding {@link #KNOWN}. */
    private static final class Tv {
        final TvLevels levels = new TvLevels();
        /** What it shows (PROTOCOL.md 4o), from the same welcomes and pushes. */
        final TvShow show = new TvShow();
        /** When its values were last heard, and when it was last asked (ms on {@link #clock()}); null: never. */
        Long heardAt, askedAt;
        /** Its last welcome carried tls_port: it speaks the probe. */
        boolean tls;
        /** Its last welcome's modes (what it shows, PROTOCOL.md 4p's "Move to"); null: not known. */
        java.util.List<String> modes;
    }

    /** Every TV's state; the probes' threads, the shows' readers and the screen all go through this lock. */
    private static final Map<String, Tv> KNOWN = new HashMap<>();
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

    private static long clock() {
        return System.nanoTime() / 1_000_000;
    }

    /** Held: {@link #KNOWN}. */
    private static Tv tv(String receiverId) {
        Tv t = KNOWN.get(receiverId);
        if (t == null) KNOWN.put(receiverId, t = new Tv());   // computeIfAbsent is Android 7+
        return t;
    }

    /** The text for a TV, empty when nothing is known of it. */
    static String text(String receiverId) {
        synchronized (KNOWN) {
            Tv t = KNOWN.get(receiverId);
            return t == null ? "" : t.levels.text();
        }
    }

    /** What a TV shows as {@code ownId} sees it (PROTOCOL.md 4o): its line, "" when nothing is known. */
    static String showText(String receiverId, String ownId) {
        synchronized (KNOWN) {
            Tv t = KNOWN.get(receiverId);
            return t == null ? "" : t.show.text(ownId);
        }
    }

    /** A Luch receiver's modes from its last welcome; null when not known (taken as able, 4p). */
    static java.util.List<String> modes(String receiverId) {
        synchronized (KNOWN) {
            Tv t = KNOWN.get(receiverId);
            return t == null || t.modes == null ? null : new java.util.ArrayList<>(t.modes);
        }
    }

    /** The controls a TV's show offers now; empty when none. */
    static java.util.List<TvShow.Button> buttons(String receiverId) {
        synchronized (KNOWN) {
            Tv t = KNOWN.get(receiverId);
            return t == null ? new java.util.ArrayList<>() : t.show.buttons();
        }
    }

    /** Both lines of a TV as they read now, to tell whether a line changed anything. */
    private static String said(Tv t) {
        return t.levels.text() + "\n" + t.show.text("") + t.show.buttons().size();
    }

    /** A show to this TV heard a line: its volume, battery, stats and show keep the TVs page current. */
    static void heard(String receiverId, JSONObject m) {
        String type = m.optString("t");
        if (!"volume".equals(type) && !"device".equals(type) && !"stats".equals(type) && !"show_state".equals(type)) {
            return;
        }
        boolean differs;
        synchronized (KNOWN) {
            Tv t = tv(receiverId);
            String before = said(t);
            t.levels.heard(m);
            t.show.heard(m);
            t.heardAt = clock();
            differs = !before.equals(said(t));
        }
        if (differs) tell(receiverId);
    }

    /** For tests: nothing known. */
    static void forget() {
        synchronized (KNOWN) {
            KNOWN.clear();
        }
    }

    /**
     * Asks each TV for its welcome with a probe (PROTOCOL.md 1b, 4e), all at once, and never waits: each answer is told
     * as it comes. Only those {@link #shouldAsk} lets through: not the one this phone shows on (its show keeps it
     * current), not one older than 0.5 (it would take the probe for a sender and run its bench), not one asked in
     * the last 5 s. A failed probe keeps young values and clears old ones.
     */
    static void ask(Context context, List<Luch.Receiver> tvs) {
        String busy = busyWith();
        List<Luch.Receiver> go = new java.util.ArrayList<>();
        Map<String, OtherTv> others = new HashMap<>();
        for (Luch.Receiver r : tvs) {
            if (!OtherTvs.isOther(r.id)) continue;
            OtherTvs.Row row = OtherTvs.row(r.id, Luch.receivers());
            OtherTv way = row == null ? null : row.levels();
            if (way != null) others.put(r.id, way);
        }
        long now = clock();
        synchronized (KNOWN) {
            for (Luch.Receiver r : tvs) {
                Tv t = tv(r.id);
                Long ago = t.askedAt == null ? null : now - t.askedAt;
                // a Cast TV or a DLNA renderer always takes its question; one without either tells nothing
                boolean speaks = OtherTvs.isOther(r.id) ? others.containsKey(r.id) : r.tlsPort > 0 || t.tls;
                if (!shouldAsk(speaks, r.id.equals(busy), ago)) continue;
                t.askedAt = now;
                go.add(r);
            }
        }
        for (Luch.Receiver r : go) {
            OtherTv way = others.get(r.id);
            if (way != null) {
                ASKS.execute(() -> askOther(r.id, way));
                continue;
            }
            ASKS.execute(() -> {
                // A paired TV over TLS with this phone's key: its welcome says what it shows (4o).
                JSONObject w = Link.query(context, r, ASK_MS);
                boolean ok = w != null && "welcome".equals(w.optString("t"));
                boolean differs;
                synchronized (KNOWN) {
                    Tv t = tv(r.id);
                    String before = said(t);
                    if (ok) {
                        t.levels.welcome(w);
                        t.show.welcome(w);
                        t.heardAt = clock();
                        t.tls = w.optInt("tls_port") > 0;
                        org.json.JSONArray modes = w.optJSONArray("modes");
                        t.modes = null;
                        if (modes != null) {
                            t.modes = new java.util.ArrayList<>();
                            for (int k = 0; k < modes.length(); k++) t.modes.add(modes.optString(k));
                        }
                    } else {
                        long ago = t.heardAt == null ? Long.MAX_VALUE : clock() - t.heardAt;
                        t.levels.probeFailed(ago);
                        t.show.probeFailed(ago);
                    }
                    differs = !before.equals(said(t));
                }
                if (differs) tell(r.id);
            });
        }
    }

    /**
     * A TV without Luch asked as luchd asks it (PROTOCOL.md 4e, "Other TVs"): a Cast TV its RECEIVER_STATUS, a DLNA
     * renderer GetVolume and GetMute; within the same 1.5 s, and a failure handled as a probe's.
     */
    static void askOther(String id, OtherTv way) {   // package: luch-parity asks through it
        JSONObject cast = null;
        String[] dlna = null;
        try {
            if (OtherTv.CAST.equals(way.way)) cast = CastV2.status(way, ASK_MS);
            else dlna = Dlna.volume(way, ASK_MS);
        } catch (java.io.IOException | RuntimeException failed) {
            // as a probe that got no welcome
        }
        boolean differs;
        synchronized (KNOWN) {
            Tv t = tv(id);
            String before = t.levels.text();
            if (cast != null || dlna != null) {
                if (cast != null) t.levels.cast(cast);
                else t.levels.dlna(dlna[0], dlna[1]);
                t.heardAt = clock();
            } else {
                t.levels.probeFailed(t.heardAt == null ? Long.MAX_VALUE : clock() - t.heardAt);
            }
            differs = !before.equals(t.levels.text());
        }
        if (differs) tell(id);
    }

    /** The TV this phone shows its screen or a show on now, or null. */
    private static String busyWith() {
        Sender.Session s = Sender.current;
        if (s != null && !s.ended) return s.to.id;
        CastService.Now n = CastService.now();
        return n == null || !n.keepsLevels ? null : n.receiverId;
    }

    private static void tell(String receiverId) {
        Changed c = changed;
        if (c != null) c.changed(receiverId);
    }
}
