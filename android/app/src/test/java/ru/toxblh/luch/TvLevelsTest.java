// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The TV's levels next to its name (PROTOCOL.md 4e), read from luch-parity's spec/levels.json (copied into the test
 * resources), so that the phone says what every other sender says for the same welcome and messages.
 */
public class TvLevelsTest {
    @Test
    public void everyRowOfTheSharedTableReads() throws Exception {
        JSONArray rows = new JSONObject(resource("/levels.json")).getJSONArray("rows");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            TvLevels l = new TvLevels();
            JSONArray in = row.getJSONArray("in");
            for (int j = 0; j < in.length(); j++) {
                JSONObject step = in.getJSONObject(j);
                if (step.has("welcome")) l.welcome(step.getJSONObject("welcome"));
                if (step.has("msg")) l.heard(step.getJSONObject("msg"));
                if (step.has("cast")) l.cast(step.getJSONObject("cast"));
                if (step.has("dlna")) {
                    JSONObject d = step.getJSONObject("dlna");
                    l.dlna(d.optString("CurrentVolume", null), d.optString("CurrentMute", null));
                }
                if (step.has("failed")) {
                    l.probeFailed(Math.round(step.getJSONObject("failed").getDouble("heard_s_ago") * 1000));
                }
            }
            String name = row.getString("name");
            assertEquals(name, row.getString("text"), l.text(true));
            assertEquals(name + " (no 🪫)", row.optString("text_no_low", row.getString("text")), l.text(false));
        }
    }

    @Test
    public void whomTheQueryAsksFollowsTheSharedTable() throws Exception {
        JSONArray rows = new JSONObject(resource("/levels.json")).getJSONArray("ask");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            Long ago = row.isNull("asked_s_ago") ? null : Math.round(row.getDouble("asked_s_ago") * 1000);
            assertEquals(row.getString("name"), row.getBoolean("ask"),
                    TvLevels.shouldAsk(row.getBoolean("tls"), row.getBoolean("connected"), ago));
        }
    }

    @Test
    public void othersMessagesChangeNothing() throws Exception {
        TvLevels l = new TvLevels();
        l.welcome(new JSONObject("{\"volume\":{\"level\":35,\"muted\":false}}"));
        l.heard(new JSONObject("{\"t\":\"photo_index\",\"index\":2,\"level\":90}"));
        assertEquals("🔊 35%", l.text(true));
    }

    @Test
    public void whatAShowHearsIsKeptPerTv() throws Exception {
        TvLevels.forget();
        TvLevels.heard("tv-1", new JSONObject("{\"t\":\"volume\",\"level\":40,\"muted\":false}"));
        TvLevels.heard("tv-1", new JSONObject("{\"t\":\"device\",\"battery\":64,\"charging\":false}"));
        assertEquals("🔊 40% · 🔋 64%", TvLevels.text("tv-1"));
        assertEquals("", TvLevels.text("tv-2"));
    }

    private static String resource(String name) throws Exception {
        try (InputStream in = TvLevelsTest.class.getResourceAsStream(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
