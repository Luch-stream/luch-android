// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Every case of luch-parity's spec/no_picture.json (PROTOCOL.md 4, "When sound comes and no picture"; copied into
 * resources/parity/no_picture.json) through {@link NoPicture}.
 */
public class NoPictureTest {
    private static String resource(String name) throws Exception {
        try (InputStream in = NoPictureTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    public void everyParityCase() throws Exception {
        JSONObject spec = new JSONObject(resource("/parity/no_picture.json"));
        assertEquals(spec.getLong("after_ms"), NoPicture.AFTER_MS);
        JSONArray cases = spec.getJSONArray("cases");
        assertEquals("luch-parity spec/no_picture.json has 14 cases", 14, cases.length());
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String id = c.getString("id");
            long start = 1_000_000;   // any clock: the judge counts from its start
            NoPicture judge = new NoPicture(start);
            JSONArray events = c.getJSONArray("events");
            JSONArray checks = c.getJSONArray("checks");
            int e = 0;
            long late = -1;
            for (int k = 0; k < checks.length(); k++) {
                JSONObject check = checks.getJSONObject(k);
                long at = check.getLong("at_ms");
                while (e < events.length() && events.getJSONObject(e).getLong("at_ms") <= at) {
                    JSONObject ev = events.getJSONObject(e++);
                    long t = start + ev.getLong("at_ms");
                    if (ev.optBoolean("audio")) judge.audio(t);
                    if (ev.optBoolean("video")) {
                        long l = judge.video(t);
                        if (l >= 0) late = l;
                    }
                    JSONObject s = ev.optJSONObject("stats");
                    if (s != null) judge.senderStats(s.has("fps") ? s.getDouble("fps") : -1, s.optString("capture", null));
                }
                NoPicture.Why got = judge.check(start + at);
                String want = check.isNull("want") ? null : check.getString("want");
                if (want == null) assertNull(id + " at " + at, got);
                else assertEquals(id + " at " + at, want, got == null ? null : got.wire);
            }
            assertEquals(id + ": the picture's delay logged", c.optLong("late_ms", -1), late);
        }
    }

    @Test
    public void sayOnceAWhyThenQuiet() {
        NoPicture j = new NoPicture(0);
        j.audio(100);
        assertEquals(NoPicture.Why.UNKNOWN, j.changed(5000));
        assertNull("the same verdict again is not said again", j.changed(6000));
        j.senderStats(0, null);
        assertEquals(NoPicture.Why.NOT_MADE, j.changed(7000));
        j.video(8000);
        assertNull(j.changed(9000));
        assertEquals("the picture came: what was said goes", true, j.cleared());
    }
}
