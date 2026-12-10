// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Every row of luch-parity's spec/move.json (PROTOCOL.md 4p; copied into resources/parity/move.json) through
 * Handover: the TVs offered and why one is greyed out, the new TV's start, its tracks and the order of the move.
 */
public class HandoverTest {
    static JSONObject spec() throws Exception {
        try (InputStream in = HandoverTest.class.getResourceAsStream("/parity/move.json")) {
            return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    static List<String> strings(JSONArray a) throws JSONException {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.getString(i));
        return out;
    }

    static List<Handover.Tv> tvs(JSONArray a) throws JSONException {
        List<Handover.Tv> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject t = a.getJSONObject(i);
            out.add(new Handover.Tv(t.getString("id"), t.getString("name"), strings(t.optJSONArray("ways")),
                    t.has("modes") ? strings(t.optJSONArray("modes")) : null));
        }
        return out;
    }

    static Handover.Plan wanted(JSONObject w) {
        Object sub = w.opt("sub");
        return new Handover.Plan(0, 1, false, Handover.Track.of(w.opt("audio")),
                "off".equals(sub) ? Handover.SUB_OFF : Handover.Track.of(sub));
    }

    static JSONArray did(JSONObject row) throws Exception {
        Handover h = new Handover(row.getString("from"), row.getString("to"));
        JSONArray out = new JSONArray();
        JSONArray events = row.getJSONArray("events");
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            String detail = e.optString("detail", null);
            List<String> d;
            switch (e.getString("ev")) {
                case "start": d = h.start(); break;
                case "new": d = h.newState(e.getString("state"), detail); break;
                case "failed": d = h.failed(detail); break;
                case "timeout": d = h.timeout(); break;
                case "old_gone": d = h.oldGone(); break;
                default: throw new AssertionError("unknown event " + e);
            }
            out.put(new JSONArray(d));
        }
        return out;
    }

    /** JSON equality, a number by its value (1 and 1.0 are the same). */
    static boolean equal(Object a, Object b) {
        if (a instanceof Number && b instanceof Number) {
            return Math.abs(((Number) a).doubleValue() - ((Number) b).doubleValue()) < 1e-9;
        }
        if (a instanceof JSONArray && b instanceof JSONArray) {
            JSONArray x = (JSONArray) a, y = (JSONArray) b;
            if (x.length() != y.length()) return false;
            for (int i = 0; i < x.length(); i++) if (!equal(x.opt(i), y.opt(i))) return false;
            return true;
        }
        if (a instanceof JSONObject && b instanceof JSONObject) {
            JSONObject x = (JSONObject) a, y = (JSONObject) b;
            if (x.length() != y.length()) return false;
            for (java.util.Iterator<String> k = x.keys(); k.hasNext(); ) {
                String key = k.next();
                if (!y.has(key) || !equal(x.opt(key), y.opt(key))) return false;
            }
            return true;
        }
        return a == null ? b == null : a.equals(b);
    }

    private static void same(Object want, Object got, String name) {
        assertTrue(name + ": got " + got + ", expected " + want, equal(want, got));
    }

    @Test
    public void targetsAsTheSpecSays() throws Exception {
        JSONArray rows = spec().getJSONArray("targets");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            JSONArray got = new JSONArray();
            for (Handover.Item it : Handover.targets(r.getJSONObject("show").getString("kind"), r.getString("on"),
                    tvs(r.getJSONArray("tvs")), strings(r.optJSONArray("mirrors")))) {
                got.put(it.json());
            }
            same(r.getJSONArray("items"), got, r.getString("name"));
        }
    }

    @Test
    public void plansAsTheSpecSays() throws Exception {
        JSONArray rows = spec().getJSONArray("plan");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            JSONObject got = Handover.plan(r.getJSONObject("state"), r.getString("way"), r.getDouble("elapsed_s")).json();
            same(r.getJSONObject("want"), got, r.getString("name"));
        }
    }

    @Test
    public void tracksAsTheSpecSays() throws Exception {
        JSONArray rows = spec().getJSONArray("tracks");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            JSONArray got = new JSONArray();
            for (JSONObject c : Handover.tracks(wanted(r.getJSONObject("want")), r.getJSONObject("state"))) {
                assertEquals("media_cmd", c.getString("t"));
                got.put(new JSONObject().put("do", c.get("do")).put("id", c.get("id")));
            }
            same(r.getJSONArray("cmds"), got, r.getString("name"));
        }
    }

    @Test
    public void stepsAsTheSpecSays() throws Exception {
        JSONArray rows = spec().getJSONArray("steps");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            same(r.getJSONArray("did"), did(r), r.getString("name"));
        }
    }

    @Test
    public void everyTableHasRows() throws Exception {
        JSONObject s = spec();
        for (String t : new String[]{"targets", "plan", "tracks", "steps"}) assertTrue(t, s.getJSONArray(t).length() > 0);
    }
}
