// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * A video's sound tracks and subtitles as the TV says them in {@code media_state} (PROTOCOL.md 4b), which are chosen,
 * and the size it plays at: what the phone's speed, sound and subtitle choices list. Plain Java, for JVM tests.
 */
final class MediaTracks {
    /** The speeds offered, as the TV's player takes them. */
    static final double[] RATES = {0.5, 0.75, 1, 1.25, 1.5, 2};

    static final MediaTracks NONE = new MediaTracks(Collections.emptyList(), Collections.emptyList(), null, null, 0, 0);

    static final class Track {
        final String id, lang, label;

        Track(String id, String lang, String label) {
            this.id = id;
            this.lang = lang == null ? "" : lang;
            this.label = label == null ? "" : label;
        }

        /** What the person reads: the track's label, else its language's name, else its number. */
        String name(int i) {
            if (!label.isEmpty()) return label;
            if (!lang.isEmpty() && !"und".equals(lang)) {
                String n = new Locale(lang).getDisplayLanguage();
                return n.isEmpty() ? lang : Character.toUpperCase(n.charAt(0)) + n.substring(1);
            }
            return "#" + (i + 1);
        }
    }

    final List<Track> audio, subs;
    /** The chosen sound track and subtitles; null: none chosen (subtitles off). */
    final String audioId, subId;
    /** The picture's size as played on the TV, 0 when not said. */
    final int w, h;

    MediaTracks(List<Track> audio, List<Track> subs, String audioId, String subId, int w, int h) {
        this.audio = Collections.unmodifiableList(audio);
        this.subs = Collections.unmodifiableList(subs);
        this.audioId = audioId;
        this.subId = subId;
        this.w = w;
        this.h = h;
    }

    /** From a {@code media_state}; what it leaves out stays as {@code was} had it (the state sent every 5 s may). */
    static MediaTracks of(JSONObject state, MediaTracks was) {
        JSONObject tracks = state.optJSONObject("tracks");
        JSONObject sel = state.optJSONObject("sel");
        List<Track> audio = tracks == null ? was.audio : list(tracks.optJSONArray("audio"));
        List<Track> subs = tracks == null ? was.subs : list(tracks.optJSONArray("sub"));
        String a = sel == null ? was.audioId : id(sel, "audio");
        String s = sel == null ? was.subId : id(sel, "sub");
        int w = state.optInt("w", was.w), h = state.optInt("h", was.h);
        return new MediaTracks(audio, subs, a, s, w, h);
    }

    private static List<Track> list(JSONArray a) {
        List<Track> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject t = a.optJSONObject(i);
            if (t == null || t.optString("id").isEmpty()) continue;
            out.add(new Track(t.optString("id"), t.optString("lang"), t.optString("label")));
        }
        return out;
    }

    private static String id(JSONObject sel, String key) {
        if (!sel.has(key) || sel.isNull(key)) return null;
        String v = sel.optString(key);
        return v.isEmpty() ? null : v;
    }

    /** Where {@code id} is among {@code tracks}, -1 when it is not. */
    static int indexOf(List<Track> tracks, String id) {
        for (int i = 0; id != null && i < tracks.size(); i++) if (id.equals(tracks.get(i).id)) return i;
        return -1;
    }

    /** The offered speed nearest to {@code rate}: the one ticked in the list. */
    static int rateIndex(double rate) {
        int best = 0;
        for (int i = 1; i < RATES.length; i++) if (Math.abs(RATES[i] - rate) < Math.abs(RATES[best] - rate)) best = i;
        return best;
    }

    /** "1×", "1.5×", "0.75×". */
    static String rateLabel(double rate) {
        String s = rate == Math.floor(rate) ? String.valueOf((long) rate)
                : String.valueOf(Math.round(rate * 100) / 100.0);
        return s + "×";
    }
}
