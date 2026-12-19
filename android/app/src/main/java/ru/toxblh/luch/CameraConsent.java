// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * What this phone's person decided about its camera and microphone for computers (PROTOCOL.md 4q, 6): whether they
 * are offered at all, and per paired computer (by its certificate's fingerprint) whether a camera_start is asked
 * about, started at once or refused. Plain Java with a JVM test; the app keeps it in its preferences.
 */
final class CameraConsent {
    interface Store {
        String load();

        void save(String json);
    }

    /** What a camera_start from a computer gets. */
    enum Rule { ASK, START, NEVER }

    private final Store store;
    private boolean offered = true;
    /** The microphone alone: no computer gets the picture. */
    private boolean micOnly;
    /** The tallest picture (its shorter side) and the highest rate any computer gets; 0: what it asks. */
    private int maxHeight, maxFps;
    /** "front" or "back": the lens for a computer that names none and has none of its own yet; "": the back one. */
    private String facing = "";
    private final JSONObject rules = new JSONObject(), lenses = new JSONObject();

    CameraConsent(Store store) {
        this.store = store;
        try {
            String json = store.load();
            if (json == null || json.isEmpty()) return;
            JSONObject o = new JSONObject(json);
            offered = o.optBoolean("offered", true);
            micOnly = o.optBoolean("mic_only", false);
            maxHeight = Math.max(0, o.optInt("max_height", 0));
            maxFps = Math.max(0, o.optInt("max_fps", 0));
            facing = o.optString("facing", "");
            copy(o.optJSONObject("rules"), rules);
            copy(o.optJSONObject("lenses"), lenses);
        } catch (JSONException broken) {
            // a damaged file asks everyone again
        }
    }

    private static void copy(JSONObject from, JSONObject to) throws JSONException {
        if (from == null) return;
        for (Iterator<String> i = from.keys(); i.hasNext(); ) {
            String k = i.next();
            to.put(k, from.optString(k));
        }
    }

    /** "Camera for computers": off, the welcome says no camera and every camera_start is refused. */
    synchronized boolean offered() {
        return offered;
    }

    synchronized void setOffered(boolean on) {
        offered = on;
        save();
    }

    synchronized boolean micOnly() {
        return micOnly;
    }

    synchronized void setMicOnly(boolean on) {
        micOnly = on;
        save();
    }

    synchronized int maxHeight() {
        return maxHeight;
    }

    synchronized void setMaxHeight(int h) {
        maxHeight = Math.max(0, h);
        save();
    }

    synchronized int maxFps() {
        return maxFps;
    }

    synchronized void setMaxFps(int fps) {
        maxFps = Math.max(0, fps);
        save();
    }

    /** "front", "back" or "" (the phone's choice: the back one). */
    synchronized String facing() {
        return facing;
    }

    synchronized void setFacing(String f) {
        facing = "front".equals(f) || "back".equals(f) ? f : "";
        save();
    }

    /** {@code w}x{@code h} (the longer side first) and {@code fps} held to the caps: what may be asked of the lens. */
    synchronized int[] cap(int w, int h, int fps) {
        if (maxHeight > 0 && h > maxHeight) {
            w = Math.max(16, (int) ((long) w * maxHeight / h));
            h = maxHeight;
        }
        if (maxFps > 0 && fps > maxFps) fps = maxFps;
        return new int[] {w, h, fps};
    }

    /** Every computer with a rule of its own (started at once or never), by fingerprint, as said. */
    synchronized Map<String, Rule> rules() {
        Map<String, Rule> out = new LinkedHashMap<>();
        for (Iterator<String> i = rules.keys(); i.hasNext(); ) {
            String k = i.next();
            Rule r = rule(k);
            if (r != Rule.ASK) out.put(k, r);
        }
        return out;
    }

    synchronized Rule rule(String fp) {
        if (fp == null) return Rule.NEVER;
        switch (rules.optString(fp)) {
            case "start":
                return Rule.START;
            case "never":
                return Rule.NEVER;
            default:
                return Rule.ASK;
        }
    }

    synchronized void setRule(String fp, Rule r) {
        try {
            if (r == Rule.ASK) rules.remove(fp);
            else rules.put(fp, r == Rule.START ? "start" : "never");
        } catch (JSONException ignored) {
            // a string under a string
        }
        save();
    }

    /** The lens last used for this computer: what a camera_start without one gets. */
    synchronized String lens(String fp) {
        String l = lenses.optString(fp);
        return l.isEmpty() ? null : l;
    }

    synchronized void setLens(String fp, String lens) {
        if (lens == null || lens.equals(lenses.optString(fp))) return;
        try {
            lenses.put(fp, lens);
        } catch (JSONException ignored) {
            // a string under a string
        }
        save();
    }

    /** Forgetting a computer's pairing forgets its setting: only {@code paired} keep theirs. */
    synchronized void keepOnly(Set<String> paired) {
        boolean changed = false;
        for (JSONObject o : new JSONObject[] {rules, lenses}) {
            for (Iterator<String> i = o.keys(); i.hasNext(); ) {
                if (!paired.contains(i.next())) {
                    i.remove();
                    changed = true;
                }
            }
        }
        if (changed) save();
    }

    private void save() {
        try {
            store.save(new JSONObject().put("offered", offered).put("mic_only", micOnly).put("max_height", maxHeight)
                    .put("max_fps", maxFps).put("facing", facing).put("rules", rules).put("lenses", lenses).toString());
        } catch (JSONException ignored) {
            // only strings, numbers and booleans go in
        }
    }
}
