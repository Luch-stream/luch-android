// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What a TV shows, as this phone knows it, and the line and the controls it offers for it (PROTOCOL.md 4o; parity's
 * spec/show.json holds every sender to the same). Plain Java: TvLevels keeps one per TV beside its levels.
 */
final class TvShow {
    static final List<String> KINDS = Arrays.asList("none", "busy", "mirror", "audio", "media", "photo", "doc", "app");
    /** The longest title shown, in code points; a longer one is cut and gets "…". */
    static final int TITLE_MAX = 60;
    /** A show older than this is forgotten when a query of its TV fails, as the levels are (4e). */
    static final long STALE_MS = 120_000;

    /** The show object as the TV last said it; null: nothing known. */
    private JSONObject show;

    /** A welcome: its show replaces what was known; one without, from an older receiver, clears it. */
    void welcome(JSONObject w) {
        Object s = w.opt("show");
        show = s instanceof JSONObject ? (JSONObject) s : null;
    }

    /** A pushed line: a show_state replaces what was known when its show is an object. */
    void heard(JSONObject m) {
        if (!"show_state".equals(m.optString("t"))) return;
        Object s = m.opt("show");
        if (s instanceof JSONObject) show = (JSONObject) s;
    }

    /** A query of the TV failed {@code heardAgoMs} after it was last heard. */
    void probeFailed(long heardAgoMs) {
        if (heardAgoMs > STALE_MS) show = null;
    }

    private String kind() {
        String k = show == null ? null : show.opt("kind") instanceof String ? show.optString("kind") : null;
        return k != null && KINDS.contains(k) ? k : null;
    }

    /** The line next to the TV's name; "" for none. {@code ownId}: this phone's id, whose shows say "this device". */
    String text(String ownId) {
        String kind = kind();
        if (kind == null || kind.equals("none")) return "";
        if (kind.equals("busy")) return "▶ busy";
        String what = title(show.opt("title"));
        if (what.isEmpty()) what = word(kind);
        if (kind.equals("photo") || kind.equals("doc")) {
            Object at = show.opt("at"), of = show.opt("of");
            if (at instanceof Number && of instanceof Number) {
                what += " " + (((Number) at).longValue() + 1) + "/" + ((Number) of).longValue();
            }
        }
        String who = "another device";
        Object from = show.opt("from");
        if (from instanceof JSONObject) {
            Object id = ((JSONObject) from).opt("id"), name = ((JSONObject) from).opt("name");
            String n = name instanceof String ? EpisodeNav.text((String) name, EpisodeNav.TEXT_MAX) : "";
            if (id instanceof String && id.equals(ownId)) who = "this device";
            else if (!n.isEmpty()) who = n;
        }
        return (paused() ? "⏸ paused " : "▶ showing ") + what + " from " + who;
    }

    private boolean paused() {
        return "paused".equals(show.opt("state"));
    }

    /** A name or title by the text rule of 4b, at most 60 code points with "…" (as luch-proto's show::short). */
    static String title(Object t) {
        if (!(t instanceof String)) return "";
        String s = EpisodeNav.text((String) t, EpisodeNav.TEXT_MAX);
        if (s.codePointCount(0, s.length()) <= TITLE_MAX) return s;
        return s.substring(0, s.offsetByCodePoints(0, TITLE_MAX)).trim() + "…";
    }

    private static String word(String kind) {
        switch (kind) {
            case "mirror":
                return "screen";
            case "audio":
                return "sound";
            case "media":
                return "video";
            case "photo":
                return "photos";
            case "app":
                return "an app";
            default:
                return "document";
        }
    }

    /** One control: the media_cmd it sends ({@code what}, and {@code by} for skip) and its label. */
    static final class Button {
        final String what, label;
        final Integer by;

        Button(String what, Integer by, String label) {
            this.what = what;
            this.by = by;
            this.label = label;
        }

        JSONObject command() {
            JSONObject c = new JSONObject();
            try {
                c.put("t", "media_cmd").put("do", what);
                if (by != null) c.put("by", by);
            } catch (org.json.JSONException ignored) {
                // cannot happen
            }
            return c;
        }
    }

    /** The TV's controls, in the order every sender offers them, only what the show's can has. */
    List<Button> buttons() {
        List<Button> out = new ArrayList<>();
        String kind = kind();
        if (kind == null || kind.equals("none") || kind.equals("busy")) return out;
        List<String> can = new ArrayList<>();
        Object c = show.opt("can");
        if (c instanceof JSONArray) {
            for (int i = 0; i < ((JSONArray) c).length(); i++) {
                Object x = ((JSONArray) c).opt(i);
                if (x instanceof String) can.add((String) x);
            }
        }
        if (can.contains("prev")) out.add(new Button("prev", null, "Previous"));
        String one = paused() ? "play" : "pause";
        if (can.contains(one)) out.add(new Button(one, null, paused() ? "Play" : "Pause"));
        else if (can.contains("toggle")) out.add(new Button("toggle", null, paused() ? "Play" : "Pause"));
        if (can.contains("skip")) {
            out.add(new Button("skip", -10, "Back 10 s"));
            out.add(new Button("skip", 10, "Forward 10 s"));
        }
        if (can.contains("next")) out.add(new Button("next", null, "Next"));
        if (can.contains("stop")) out.add(new Button("stop", null, "Stop the show"));
        return out;
    }
}
