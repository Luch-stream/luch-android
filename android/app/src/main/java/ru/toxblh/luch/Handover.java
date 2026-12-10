// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Moving what plays to another TV in one step (PROTOCOL.md 4p): which TVs "Move to" offers for this phone's own show
 * and why one is greyed out ({@link #targets}), what the new TV is asked to start from the old one's last
 * {@code media_state} ({@link #plan}), the tracks it is then asked for ({@link #tracks}), and the order of the move
 * itself: the new TV first, the old one stopped only once the new one plays (the instance). The same rule as
 * luch-proto's handover.rs (luchd, luch-win) and the Mac's; luch-parity's spec/move.json holds them all to it.
 */
final class Handover {
    /** How long the new TV has to start playing before the move is given up and the old one plays on. */
    static final long TIMEOUT_MS = 30_000;

    static final String NO_VIDEO = "does not play videos";
    static final String NO_SCREEN = "cannot show this screen";
    static final String NO_SOUND = "cannot play this sound";

    /** What the sender does at a step of the move: {@code start_new}, {@code stop_old}, {@code stop_new}, {@code say:<words>}. */
    static final String START_NEW = "start_new", STOP_OLD = "stop_old", STOP_NEW = "stop_new", SAY = "say:";

    // ---- where to ----

    /**
     * A TV as the menu knows it: its ways, best first ({@code luch}, {@code cast}, {@code dlna}, {@code airplay},
     * {@code miracast}), and for a Luch receiver its welcome's modes (null or empty: not known, taken as able).
     */
    static final class Tv {
        final String id, name;
        final List<String> ways;
        final List<String> modes;

        Tv(String id, String name, List<String> ways, List<String> modes) {
            this.id = id;
            this.name = name;
            this.ways = ways;
            this.modes = modes;
        }
    }

    /** One entry under "Move to": the TV, its label and, when greyed out, why (null when offered). */
    static final class Item {
        final String id, label, reason;

        Item(String id, String label, String reason) {
            this.id = id;
            this.label = label;
            this.reason = reason;
        }

        boolean enabled() {
            return reason == null;
        }

        /** As spec/move.json writes it. */
        JSONObject json() throws JSONException {
            JSONObject o = new JSONObject().put("id", id).put("label", label).put("enabled", enabled());
            if (reason != null) o.put("reason", reason);
            return o;
        }
    }

    private static boolean has(List<String> modes, String m) {
        return modes == null || modes.isEmpty() || modes.contains(m);
    }

    /** Why {@code way} cannot take a show of {@code kind}, or null when it can. {@code mirrors}: the ways this phone mirrors to. */
    private static String refusal(String kind, String way, List<String> modes, List<String> mirrors) {
        switch (kind) {
            case "media":
                // a file or a link plays on these only: Miracast and a TV's browser take the screen alone
                boolean plays = way.equals("cast") || way.equals("dlna") || way.equals("airplay")
                        || way.equals("luch") && has(modes, "media");
                return plays ? null : NO_VIDEO;
            case "mirror":
                return !mirrors.contains(way) || way.equals("luch") && !has(modes, "mirror") ? NO_SCREEN : null;
            default:
                return way.equals("luch") && has(modes, "audio") ? null : NO_SOUND;
        }
    }

    /** Whether a show of {@code kind} moves at all: photos and documents do not. */
    static boolean moves(String kind) {
        return "media".equals(kind) || "mirror".equals(kind) || "audio".equals(kind);
    }

    /**
     * The TVs a show of {@code kind} on the TV {@code on} may move to, in the order given (the TV it is on left out);
     * none for a kind that does not move. A TV is offered when any of its ways takes the show; when none does, it is
     * greyed out with its best way's reason.
     */
    static List<Item> targets(String kind, String on, List<Tv> tvs, List<String> mirrors) {
        List<Item> out = new ArrayList<>();
        if (!moves(kind)) return out;
        for (Tv tv : tvs) {
            if (tv.id.equals(on)) continue;
            String reason = null, first = null;
            boolean any = false;
            for (int i = 0; i < tv.ways.size(); i++) {
                String why = refusal(kind, tv.ways.get(i), tv.modes, mirrors);
                if (i == 0) first = why;
                if (why == null) any = true;
            }
            if (!any) {
                reason = first != null ? first : "media".equals(kind) ? NO_VIDEO : "mirror".equals(kind) ? NO_SCREEN : NO_SOUND;
            }
            String name = name(tv.name);
            out.add(new Item(tv.id, reason == null ? name : name + " — " + reason, reason));
        }
        return out;
    }

    // ---- what the new TV is asked ----

    /** A track asked for by what it is, not by its id (ids differ from TV to TV). */
    static final class Track {
        final String lang, label;

        Track(String lang, String label) {
            this.lang = lang;
            this.label = label;
        }

        /** The {lang, label} of {@code t}, or null when it is no object. */
        static Track of(Object t) {
            if (!(t instanceof JSONObject)) return null;
            JSONObject o = (JSONObject) t;
            return new Track(text(o.opt("lang")), text(o.opt("label")));
        }

        JSONObject json() throws JSONException {
            JSONObject o = new JSONObject();
            if (lang != null) o.put("lang", lang);
            if (label != null) o.put("label", label);
            return o;
        }
    }

    /** Subtitles off: {@link Plan#sub} as this, not null (null is "not known": the new TV's own choice stays). */
    static final Track SUB_OFF = new Track(null, null);

    /** What the new TV is asked to start. */
    static final class Plan {
        /** Seconds from the start; NaN for a live stream. */
        final double start;
        final double rate;
        final boolean paused;
        /** Null: not known. */
        final Track audio;
        /** Null: not known; {@link #SUB_OFF}: off. */
        final Track sub;

        Plan(double start, double rate, boolean paused, Track audio, Track sub) {
            this.start = start;
            this.rate = rate;
            this.paused = paused;
            this.audio = audio;
            this.sub = sub;
        }

        /** As spec/move.json writes it. */
        JSONObject json() throws JSONException {
            return new JSONObject().put("start", Double.isNaN(start) ? JSONObject.NULL : (Object) start).put("rate", rate)
                    .put("paused", paused).put("audio", audio == null ? JSONObject.NULL : audio.json())
                    .put("sub", sub == null ? JSONObject.NULL : sub == SUB_OFF ? "off" : sub.json());
        }
    }

    private static double num(Object v) {
        if (!(v instanceof Number)) return Double.NaN;
        double d = ((Number) v).doubleValue();
        return Double.isInfinite(d) ? Double.NaN : d;
    }

    private static String text(Object v) {
        return v instanceof String ? (String) v : null;
    }

    private static JSONArray list(JSONObject state, String kind) {
        JSONObject t = state.optJSONObject("tracks");
        JSONArray a = t == null ? null : t.optJSONArray(kind);
        return a == null ? new JSONArray() : a;
    }

    /** The track of {@code kind} ("audio", "sub") whose id is selected in a {@code media_state}. */
    private static Track selected(JSONObject state, String kind, String id) {
        JSONArray a = list(state, kind);
        for (int i = 0; i < a.length(); i++) {
            JSONObject t = a.optJSONObject(i);
            if (t != null && id.equals(t.opt("id"))) return Track.of(t);
        }
        return null;
    }

    /**
     * What the new TV is asked to start, from the old one's last {@code media_state}, heard {@code elapsedS} seconds
     * ago, for a TV reached by {@code way}: the position moved on while it played, the speed where the way keeps it
     * (Luch and Cast), paused as it was, and the selected tracks by language and label.
     */
    static Plan plan(JSONObject state, String way, double elapsedS) {
        double rate = num(state.opt("rate"));
        if (!(rate > 0)) rate = 1;
        Object st = state.opt("state");
        double start = Double.NaN;
        if (!Boolean.TRUE.equals(state.opt("live"))) {
            double at = num(state.opt("pos"));
            if (Double.isNaN(at)) at = 0;
            if ("playing".equals(st)) at += rate * elapsedS;
            double dur = num(state.opt("dur"));
            if (dur > 0) at = Math.min(at, dur);
            start = Math.round(Math.max(0, at) * 1000) / 1000.0;
        }
        JSONObject sel = state.optJSONObject("sel");
        Track audio = null, sub = null;
        if (sel != null) {
            Object a = sel.opt("audio"), s = sel.opt("sub");
            if (a instanceof String) audio = selected(state, "audio", (String) a);
            if (s == JSONObject.NULL) sub = SUB_OFF;
            else if (s instanceof String) sub = selected(state, "sub", (String) s);
        }
        boolean keeps = "luch".equals(way) || "cast".equals(way);
        return new Plan(start, keeps ? rate : 1, "paused".equals(st), audio, sub);
    }

    /**
     * A language's own part (before {@code -} or {@code _}), lowercased: {@code en-US} and {@code EN} are the same.
     * {@code und} and an empty tag are no language (null).
     */
    static String language(String tag) {
        if (tag == null) return null;
        int cut = tag.length();
        for (int i = 0; i < tag.length(); i++) {
            char c = tag.charAt(i);
            if (c == '-' || c == '_') {
                cut = i;
                break;
            }
        }
        String l = tag.substring(0, cut).toLowerCase(Locale.ROOT);
        return l.isEmpty() || l.equals("und") ? null : l;
    }

    /**
     * The id of the track among {@code list} that is {@code want}: the same language and label, else the first of
     * the language; by label alone when {@code want} has no language.
     */
    private static String matching(Track want, JSONArray list) {
        JSONObject found = null;
        String lang = language(want.lang);
        for (int i = 0; i < list.length(); i++) {
            JSONObject t = list.optJSONObject(i);
            if (t == null) continue;
            boolean label = want.label != null && want.label.equals(t.opt("label"));
            if (lang == null) {
                if (label) {
                    found = t;
                    break;
                }
                continue;
            }
            if (!lang.equals(language(text(t.opt("lang"))))) continue;
            if (label) {
                found = t;
                break;
            }
            if (found == null) found = t;
        }
        return found == null ? null : text(found.opt("id"));
    }

    /**
     * The {@code media_cmd}s that give the new TV the tracks of {@code plan}, from a {@code media_state} of it that
     * lists its tracks: nothing for a track it does not have or has selected already. Each is {"do","id"} (id null:
     * subtitles off).
     */
    static List<JSONObject> tracks(Plan plan, JSONObject state) throws JSONException {
        List<JSONObject> out = new ArrayList<>();
        JSONObject sel = state.optJSONObject("sel");
        Object audioSel = sel == null ? null : sel.opt("audio"), subSel = sel == null ? null : sel.opt("sub");
        if (plan.audio != null) {
            String id = matching(plan.audio, list(state, "audio"));
            if (id != null && !id.equals(audioSel)) out.add(cmd("audio", id));
        }
        if (plan.sub == SUB_OFF) {
            if (subSel instanceof String) out.add(cmd("sub", null));
        } else if (plan.sub != null) {
            String id = matching(plan.sub, list(state, "sub"));
            if (id != null && !id.equals(subSel)) out.add(cmd("sub", id));
        }
        return out;
    }

    private static JSONObject cmd(String what, String id) throws JSONException {
        return new JSONObject().put("t", "media_cmd").put("do", what).put("id", id == null ? JSONObject.NULL : id);
    }

    // ---- the order of the move ----

    private final String to, from;
    private boolean oldGone, over;

    /** One move, from the TV named {@code from} to the one named {@code to}. */
    Handover(String from, String to) {
        this.from = name(from);
        this.to = name(to);
    }

    /** A TV's name in the words: by the text rule, {@code TV} when nothing is left (as under "Move to"). */
    static String name(String n) {
        String t = TvShow.title(n);
        return t.isEmpty() ? "TV" : t;
    }

    /** The move begins. */
    synchronized List<String> start() {
        List<String> did = new ArrayList<>();
        if (!over) did.add(START_NEW);
        return did;
    }

    /** The new TV's state: {@code playing} and {@code paused} are taken; {@code error} and {@code ended} before then are refusals. */
    synchronized List<String> newState(String state, String detail) {
        if (over) return new ArrayList<>();
        switch (state) {
            case "playing":
            case "paused": {
                over = true;
                List<String> did = new ArrayList<>();
                if (!oldGone) did.add(STOP_OLD);
                did.add(SAY + "Moved to " + to);
                return did;
            }
            case "error":
            case "ended":
                return failed(detail);
            default:
                return new ArrayList<>();
        }
    }

    /** The new TV refused, or could not be reached. */
    synchronized List<String> failed(String detail) {
        String why = detail == null ? "" : EpisodeNav.text(detail, EpisodeNav.TEXT_MAX);
        // the words end with their own full stop: the refusal's is not doubled
        int end = why.length();
        while (end > 0 && ".!… ".indexOf(why.charAt(end - 1)) >= 0) end--;
        why = why.substring(0, end);
        return giveUp(why.isEmpty() ? "it did not start" : why);
    }

    /** {@link #TIMEOUT_MS} went by without the new TV playing. */
    synchronized List<String> timeout() {
        return giveUp("it did not start within 30 s");
    }

    /** The old show ended or was stopped meanwhile: nothing to stop once the new one plays. */
    synchronized List<String> oldGone() {
        oldGone = true;
        return new ArrayList<>();
    }

    /** Whether the move is over (taken or given up). */
    synchronized boolean over() {
        return over;
    }

    private List<String> giveUp(String why) {
        List<String> did = new ArrayList<>();
        if (over) return did;
        over = true;
        did.add(STOP_NEW);
        // "Still on" only while the old show is there to be on
        did.add(SAY + "Could not move to " + to + ": " + why + "." + (oldGone ? "" : " Still on " + from + "."));
        return did;
    }
}
