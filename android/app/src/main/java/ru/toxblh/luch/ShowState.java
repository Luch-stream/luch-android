// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.List;

/**
 * What the TV shows, as every paired sender sees it, and what another sender's {@code media_cmd} may do to it
 * (PROTOCOL.md 4o). Plain logic: {@link ShowWatch} reads the shows into it and sends what it makes.
 */
final class ShowState {
    private ShowState() {
    }

    /** The do's anyone paired may send, when the show's can has them. */
    static final List<String> SHARED = Arrays.asList("play", "pause", "toggle", "seek", "skip", "next", "prev", "stop");

    /** A seek: pos this far from where rate × elapsed would put it is told at once. */
    static final double JUMP_S = 2.0;

    /** One show as read from the receiver: kind and owner, and what each kind has. */
    static final class Facts {
        String kind = "none";
        String fromId, fromName;
        String title;
        /** loading, playing, paused or null. */
        String state;
        /** NaN when unknown; dur is NaN for live or unknown. */
        double pos = Double.NaN, dur = Double.NaN, rate = Double.NaN;
        Boolean live;
        /** Photos and documents: the one shown and how many (of 0: unknown). */
        int at = -1, of;
        String[] can = new String[0];
    }

    /** The show object of the welcome and show_state; {@code paired} false says only none or busy. */
    static JSONObject show(Facts f, boolean paired) throws JSONException {
        JSONObject o = new JSONObject();
        if (f == null || "none".equals(f.kind)) return o.put("kind", "none");
        if (!paired) return o.put("kind", "busy");
        o.put("kind", f.kind);
        if (f.fromId != null && !f.fromId.isEmpty()) {
            JSONObject from = new JSONObject().put("id", cut(f.fromId, 64));
            if (f.fromName != null) from.put("name", cut(f.fromName, 200));
            o.put("from", from);
        }
        if (f.title != null && !f.title.isEmpty()) o.put("title", cut(f.title, 400));
        if (f.state != null) o.put("state", f.state);
        if (!Double.isNaN(f.pos) && !Double.isInfinite(f.pos)) o.put("pos", Math.max(0, f.pos));
        if (f.live != null) {
            o.put("live", f.live.booleanValue());
            o.put("dur", f.live || Double.isNaN(f.dur) || Double.isInfinite(f.dur) ? JSONObject.NULL : Math.max(0, f.dur));
        } else if (!Double.isNaN(f.dur) && !Double.isInfinite(f.dur)) {
            o.put("dur", Math.max(0, f.dur));
        }
        if (!Double.isNaN(f.rate) && !Double.isInfinite(f.rate) && f.rate > 0) o.put("rate", f.rate);
        if (f.at >= 0) o.put("at", f.at);
        if (f.of > 0) o.put("of", f.of);
        JSONArray can = new JSONArray();
        for (String c : f.can) can.put(c);
        return o.put("can", can);
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max);
    }

    // ---- can, by kind ---------------------------------------------------------------------------------------

    static String[] mediaCan(boolean live, boolean hasPrev, boolean hasNext) {
        java.util.List<String> c = new java.util.ArrayList<>(Arrays.asList("play", "pause", "toggle"));
        if (!live) c.addAll(Arrays.asList("seek", "skip"));
        if (hasNext) c.add("next");
        if (hasPrev) c.add("prev");
        c.add("stop");
        return c.toArray(new String[0]);
    }

    /** A mirror or sound: what its sender's last now_playing.can lets the remote's keys do, and stop. */
    static String[] sessionCan(JSONObject nowPlaying) {
        java.util.List<String> c = new java.util.ArrayList<>();
        JSONArray np = nowPlaying == null ? null : nowPlaying.optJSONArray("can");
        for (int i = 0; np != null && i < np.length(); i++) {
            switch (np.optString(i)) {
                case "play_pause":
                    add(c, "play", "pause", "toggle");
                    break;
                case "next":
                    add(c, "next");
                    break;
                case "previous":
                    add(c, "prev");
                    break;
                case "seek":
                    add(c, "skip");
                    break;
                default:
                    break;
            }
        }
        c.add("stop");
        return c.toArray(new String[0]);
    }

    /** Photos or a document's pages: next and prev within them, stop. {@code of} 0: how many is not known yet. */
    static String[] pagesCan(int at, int of) {
        java.util.List<String> c = new java.util.ArrayList<>();
        if (of > 0 && at < of - 1) c.add("next");
        if (at > 0) c.add("prev");
        c.add("stop");
        return c.toArray(new String[0]);
    }

    /**
     * One of the TV's own apps a sender opened: it plays on its own, only stopping it (going home) is the TV's, and only
     * when Android lets Luch start the home screen from the background ({@code mayLeave}).
     */
    static String[] appCan(boolean mayLeave) {
        return mayLeave ? new String[] {"stop"} : new String[0];
    }

    private static void add(java.util.List<String> c, String... what) {
        for (String w : what) if (!c.contains(w)) c.add(w);
    }

    /** A now_playing's title with its artist after " — ", or null. */
    static String nowPlayingTitle(JSONObject np) {
        if (np == null) return null;
        String t = np.optString("title").trim(), a = np.optString("artist").trim();
        if (t.isEmpty()) return a.isEmpty() ? null : a;
        return a.isEmpty() ? t : t + " — " + a;
    }

    /** now_playing's state as a show's: stopped and unknown say nothing. */
    static String nowPlayingState(JSONObject np) {
        String s = np == null ? "" : np.optString("state");
        return "playing".equals(s) || "paused".equals(s) ? s : null;
    }

    // ---- when to tell ----------------------------------------------------------------------------------------

    /**
     * Whether {@code now} is news after {@code last} was told {@code elapsedS} ago: anything but pos changed, or pos
     * jumped (a seek) from where playing at its rate would have put it.
     */
    static boolean news(JSONObject last, JSONObject now, double elapsedS) throws JSONException {
        if (last == null) return true;
        JSONObject a = new JSONObject(last.toString()), b = new JSONObject(now.toString());
        Object pa = a.remove("pos"), pb = b.remove("pos");
        if (!same(a, b)) return true;
        if (pa == null || pb == null) return pa != pb;
        double expected = ((Number) pa).doubleValue();
        if ("playing".equals(last.optString("state"))) expected += elapsedS * last.optDouble("rate", 1);
        return Math.abs(((Number) pb).doubleValue() - expected) > JUMP_S;
    }

    private static boolean same(JSONObject a, JSONObject b) {
        // org.json keeps no order of its own: compare as sorted maps.
        return new java.util.TreeMap<>(toMap(a)).equals(new java.util.TreeMap<>(toMap(b)));
    }

    private static java.util.Map<String, Object> toMap(JSONObject o) {
        java.util.Map<String, Object> m = new java.util.TreeMap<>();
        java.util.Iterator<String> k = o.keys();
        while (k.hasNext()) {
            String key = k.next();
            Object v = o.opt(key);
            if (v instanceof JSONObject) v = toMap((JSONObject) v);
            else if (v instanceof JSONArray) v = v.toString();
            else if (v instanceof Number) v = ((Number) v).doubleValue();
            m.put(key, v);
        }
        return m;
    }

    // ---- who may do what -------------------------------------------------------------------------------------

    /**
     * Why a media_cmd that is not the show's own sender's is refused, as its error code, or null when it goes:
     * {@code mine} it comes from the show's connection, {@code paired} its connection is paired over TLS.
     */
    static String refusal(JSONObject show, String what, boolean mine, boolean paired) {
        String kind = show == null ? "none" : show.optString("kind", "none");
        if ("none".equals(kind)) return "nothing_shown";
        if (!mine && !paired) return "not_allowed";
        if (mine && "stop".equals(what)) return null;
        JSONArray can = show.optJSONArray("can");
        for (int i = 0; can != null && i < can.length(); i++) if (what.equals(can.optString(i))) return null;
        return "cannot";
    }

    static String refusalDetail(String code, String what) {
        switch (code) {
            case "not_allowed":
                return "only a paired device controls another's show";
            case "nothing_shown":
                return "nothing is shown";
            default:
                return "this show cannot " + what + " now";
        }
    }

    /** The media_key (PROTOCOL.md 4d) a mirror's or sound's sender gets for a do, or null. */
    static String mediaKey(String what, double by) {
        switch (what) {
            case "toggle":
                return "play_pause";
            case "play":
            case "pause":
            case "next":
                return what;
            case "prev":
                return "previous";
            case "skip":
                return by < 0 ? "seek_back" : "seek_forward";
            default:
                return null;
        }
    }

    /** What the show's sender hears when another device stopped it. */
    static JSONObject stoppedElsewhere(String who) throws JSONException {
        JSONObject s = new JSONObject().put("t", "stop").put("by", "receiver").put("reason", "stopped_elsewhere");
        if (who != null && !who.isEmpty()) s.put("who", who);
        return s;
    }
}
