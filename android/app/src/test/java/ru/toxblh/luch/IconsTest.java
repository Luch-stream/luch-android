package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Which symbolic icon the phone and the TV draw, the same as every platform: luch-parity's spec/icons.json, copied
 * into the test resources as icons_cases.json. The drawings are luch-linux's (icons.copies, check-icons.py).
 */
public class IconsTest {
    @Test
    public void theTrayIsTheSameStateAsEverywhere() throws Exception {
        List<String> bad = new ArrayList<>();
        JSONArray cases = spec().getJSONArray("tray");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i), now = c.getJSONObject("now");
            String got = Icons.tray(now.optBoolean("attention"), now.optBoolean("busy"), now.optBoolean("paused"),
                    now.optBoolean("showing"), now.optBoolean("receiving"));
            if (!got.equals(c.getString("want"))) bad.add(c.getString("id") + ": " + got);
        }
        assertEquals(List.of(), bad);
    }

    @Test
    public void aDeviceIsTheSameKindAsEverywhere() throws Exception {
        List<String> bad = new ArrayList<>();
        JSONArray cases = spec().getJSONArray("kind");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i), row = c.getJSONObject("row");
            Boolean screen = row.has("screen") ? row.getBoolean("screen") : null;
            String got = Icons.kind(row.optString("name"), row.optString("model"), screen, row.optBoolean("group"),
                    "sender".equals(c.getString("role")));
            if (!got.equals(c.getString("want"))) bad.add(c.getString("id") + ": " + got);
        }
        assertEquals(List.of(), bad);
    }

    @Test
    public void aRowStartsWithTheSameIconAsEverywhere() throws Exception {
        List<String> bad = new ArrayList<>();
        JSONArray cases = spec().getJSONArray("row");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i), row = c.getJSONObject("row");
            Boolean screen = row.has("screen") ? row.getBoolean("screen") : null;
            String got = Icons.row(row.optString("way", null), row.optBoolean("showing"), row.optBoolean("paused"),
                    row.optBoolean("asleep"), row.optBoolean("group"), row.optString("name"), row.optString("model"), screen);
            if (!got.equals(c.getString("want"))) bad.add(c.getString("id") + ": " + got);
        }
        assertEquals(List.of(), bad);
    }

    @Test
    public void everyIdHasItsDrawing() throws Exception {
        JSONObject ids = spec().getJSONObject("ids");
        for (String group : new String[]{"tray", "kind", "state"}) {
            JSONArray list = ids.getJSONArray(group);
            for (int i = 0; i < list.length(); i++) {
                assertNotEquals(list.getString(i), 0, Icons.drawable(list.getString(i)));
            }
        }
        for (String way : new String[]{"luch", "cast", "miracast", "mice", "airplay", "browser", "dlna"}) {
            assertNotEquals(way, 0, Icons.drawable("way-" + way));
        }
        assertEquals(0, Icons.drawable("way-unknown"));
    }

    @Test
    public void theWordsAreTheSpecsWords() throws Exception {
        JSONObject words = spec().getJSONObject("words");
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (java.util.Iterator<String> it = words.keys(); it.hasNext(); ) keys.add(it.next());
        assertEquals(java.util.Set.of("console", "projector", "phone", "computer", "whole_words", "order"), keys);
        for (String k : keys) {
            JSONArray w = words.getJSONArray(k);
            List<String> want = new ArrayList<>();
            for (int i = 0; i < w.length(); i++) want.add(w.getString(i));
            assertEquals(k, want, Icons.words(k));
        }
    }

    @Test
    public void aTvRowIsShowingOnlyOnceItsPictureIsUp() {
        // Connecting, pairing or asking: the TV's kind, not state-showing (spec/icons.json: only showing rows).
        assertEquals("kind-tv", Icons.castRow(true, false, false, "Living Room", "BRAVIA"));
        assertEquals("kind-projector", Icons.castRow(true, false, false, "Bedroom", "XGIMI MoGo 4"));
        assertEquals("state-showing", Icons.castRow(true, true, false, "Living Room", "BRAVIA"));
        assertEquals("state-paused", Icons.castRow(true, true, true, "Living Room", "BRAVIA"));
        // Another TV's show: this row is its kind.
        assertEquals("kind-tv", Icons.castRow(false, true, false, "Kitchen", ""));
    }

    @Test
    public void theReceiversMarkFollowsWhatComesIn() {
        assertEquals("tray-idle", Icons.receiverTray(false, false, false));
        assertEquals("tray-receiving", Icons.receiverTray(false, false, true));
        // A sender's offer to tap, or a pairing question, wants the person first.
        assertEquals("tray-attention", Icons.receiverTray(true, false, false));
        assertEquals("tray-attention", Icons.receiverTray(false, true, true));
    }

    @Test
    public void theShowTilesMarkFollowsTheScreenAndAFileOnATv() {
        assertEquals("tray-idle", Icons.senderTray(false, false, false, false, false));
        assertEquals("tray-showing", Icons.senderTray(true, false, false, false, false));
        // A file going to a TV: starting, then showing, then paused.
        assertEquals("tray-busy", Icons.senderTray(false, true, false, false, false));
        assertEquals("tray-showing", Icons.senderTray(false, true, true, false, false));
        assertEquals("tray-paused", Icons.senderTray(false, true, true, true, false));
        assertEquals("tray-receiving", Icons.senderTray(false, false, false, false, true));
    }

    private static JSONObject spec() throws Exception {
        try (InputStream in = IconsTest.class.getResourceAsStream("/icons_cases.json")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }
}
