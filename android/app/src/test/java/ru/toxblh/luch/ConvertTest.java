// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * {@link Convert} against luch-parity's spec/convert.json (cases and tvs) and spec/codecs.json (rows and masters),
 * copied into resources/parity/: the same plans, names and master playlists as luchd, the Mac and luch-win.
 */
public class ConvertTest {
    private static JSONObject spec(String name) throws Exception {
        try (InputStream in = ConvertTest.class.getResourceAsStream("/parity/" + name)) {
            return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    static Convert.Encoders encoders(JSONObject c) {
        JSONObject e = c.optJSONObject("encoders");
        return new Convert.Encoders(strings(e == null ? null : e.optJSONArray("hw")),
                strings(e == null ? null : e.optJSONArray("ten_bit")));
    }

    /** What differs between a plan and the spec's want, as the runner's same_plan says it. */
    static List<String> differs(Convert.Plan p, JSONObject want) throws Exception {
        List<String> why = new ArrayList<>();
        JSONObject got = p.json();
        if (!want.getString("way").equals(got.getString("way"))) why.add("way " + got.get("way"));
        for (String part : new String[]{"video", "sound"}) {
            Object g = got.opt(part), w = want.opt(part);
            boolean gn = g == null || g == JSONObject.NULL, wn = w == null || w == JSONObject.NULL;
            if (gn != wn) {
                why.add(part + " " + g + ", expected " + w);
                continue;
            }
            if (wn) continue;
            JSONObject gj = (JSONObject) g, wj = (JSONObject) w;
            for (java.util.Iterator<String> it = wj.keys(); it.hasNext(); ) {
                String k = it.next();
                Object wv = wj.get(k), gv = gj.opt(k);
                boolean ok;
                if (wv instanceof Number && gv instanceof Number) {
                    ok = Math.abs(((Number) wv).doubleValue() - ((Number) gv).doubleValue()) < 0.01;
                } else {
                    ok = String.valueOf(wv).equals(String.valueOf(gv));
                }
                if (!ok) why.add(part + "." + k + " " + gv + ", expected " + wv);
            }
        }
        return why;
    }

    @Test
    public void everyCaseOfConvertJson() throws Exception {
        JSONArray cases = spec("convert.json").getJSONArray("cases");
        assertTrue(cases.length() >= 23);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            Convert.Probe probe = Convert.Probe.of(c.getJSONObject("probe"));
            String failed = c.isNull("failed") ? null : c.optString("failed", null);
            Convert.Plan p = Convert.plan(c.getJSONObject("welcome"), probe, c.optInt("track", 0), encoders(c), failed);
            assertEquals(c.getString("id") + ": " + p.why, Collections.emptyList(), differs(p, c.getJSONObject("want")));
        }
    }

    @Test
    public void everyTvOfConvertJson() throws Exception {
        JSONArray tvs = spec("convert.json").getJSONArray("tvs");
        assertTrue(tvs.length() >= 11);
        for (int i = 0; i < tvs.length(); i++) {
            JSONObject c = tvs.getJSONObject(i);
            JSONObject tv = c.getJSONObject("tv");
            JSONObject w = Convert.tvWelcome(tv.optString("way"), tv.optString("model"), strings(tv.optJSONArray("sink")));
            Convert.Plan p = Convert.plan(w, Convert.Probe.of(c.getJSONObject("probe")), 0, encoders(c));
            assertEquals(c.getString("id") + ": " + p.why, Collections.emptyList(), differs(p, c.getJSONObject("want")));
        }
    }

    @Test
    public void everyInitPieceOfCodecsJson() throws Exception {
        JSONArray rows = spec("codecs.json").getJSONArray("rows");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            byte[] init = Base64.getDecoder().decode(r.getString("init"));
            assertEquals(r.getString("id"), strings(r.getJSONArray("want")), Convert.initCodecs(init));
        }
        assertTrue(Convert.initCodecs("not an init piece".getBytes(StandardCharsets.US_ASCII)).isEmpty());
    }

    @Test
    public void everyMasterOfCodecsJson() throws Exception {
        JSONArray rows = spec("codecs.json").getJSONArray("masters");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            List<Convert.AudioAlt> alts = new ArrayList<>();
            JSONArray a = r.getJSONArray("alts");
            for (int k = 0; k < a.length(); k++) {
                JSONObject x = a.getJSONObject(k);
                alts.add(new Convert.AudioAlt(Convert.altName(x.optString("title"), x.optString("lang"), x.optInt("n", 1)),
                        x.optString("lang"), x.optInt("channels", 2), x.optString("uri"), x.optBoolean("default")));
            }
            JSONArray size = r.optJSONArray("size");
            String text = Convert.masterPlaylistAlts(r.getString("video"), strings(r.getJSONArray("codecs")),
                    r.getLong("bandwidth"), size == null ? null : new int[]{size.getInt(0), size.getInt(1)}, alts);
            assertEquals(r.getString("id"), r.getString("want"), text);
        }
    }

    // ---- the phone's own cases, beside the table ----

    private static JSONObject tv4k() throws Exception {
        return new JSONObject("{\"media_types\":[\"video/mp4\",\"application/vnd.apple.mpegurl\"],"
                + "\"hw\":{\"display\":{\"output\":\"3840x2160@60\"},\"play\":{\"v\":1,"
                + "\"video\":{\"video/avc\":{\"fps\":{\"1080\":60,\"720\":60,\"480\":60}},"
                + "\"video/hevc\":{\"fps\":{\"2160\":60,\"1440\":60,\"1080\":60,\"720\":60,\"480\":60}}},"
                + "\"audio\":{\"audio/mp4a-latm\":{\"by\":\"decoder\"}}}}}");
    }

    @Test
    public void aPhoneWithoutAHardwareHevcEncoderMakesH264() throws Exception {
        Convert.Probe p = Convert.Probe.of(new JSONObject("{\"container\":\"video/webm\",\"dur\":10,"
                + "\"v\":{\"codec\":\"video/x-vnd.on2.vp9\",\"bits\":8,\"w\":3840,\"h\":2160,\"fps\":30},"
                + "\"a\":[{\"codec\":\"audio/opus\",\"ch\":2}]}"));
        Convert.Plan plan = Convert.plan(tv4k(), p, 0, new Convert.Encoders(Collections.singletonList(Convert.AVC),
                Collections.<String>emptyList()));
        assertEquals(Convert.Way.VIDEO, plan.way);
        assertEquals(Convert.AVC, plan.video.codec);
        assertEquals(1920, plan.video.w);
        assertEquals("Opus is not on this TV: AAC", Convert.AAC, plan.sound.codec);
    }

    @Test
    public void piecesStartAtKeyFramesOrEveryFourSeconds() {
        assertEquals(Arrays.asList(0.0, 4.0, 8.0), Convert.starts(10, null));
        assertEquals(Arrays.asList(0.0, 5.0, 10.0), Convert.starts(12, Arrays.asList(0.0, 2.5, 5.0, 7.5, 10.0)));
        String pl = Convert.playlist(Arrays.asList(0.0, 4.0), 6.5);
        assertTrue(pl, pl.contains("#EXT-X-TARGETDURATION:4\n"));
        assertTrue(pl, pl.contains("#EXTINF:4.000,\n0.m4s\n#EXTINF:2.500,\n1.m4s\n#EXT-X-ENDLIST\n"));
        assertTrue(pl, pl.contains("#EXT-X-MAP:URI=\"init.mp4\""));
    }

    @Test
    public void theSrcSaysWhatTheConversionCarries() throws Exception {
        Convert.Probe p = Convert.Probe.of(new JSONObject("{\"container\":\"video/x-msvideo\",\"dur\":10,"
                + "\"v\":{\"codec\":\"video/x-vnd.on2.vp9\",\"bits\":8,\"w\":1280,\"h\":720,\"fps\":29.97}}"));
        Convert.Plan plan = Convert.plan(tv4k(), p, 0, new Convert.Encoders(Arrays.asList(Convert.HEVC, Convert.AVC),
                Collections.<String>emptyList()));
        JSONObject s = Convert.src("http://x/index.m3u8", p, plan);
        assertEquals("hevc", s.getString("codec"));
        assertEquals(1280, s.getInt("w"));
        assertEquals(29.97, s.getDouble("fps"), 1e-9);
        assertEquals(Convert.HLS, s.getString("mime"));
        assertNull(plan.sound);
    }

    @Test
    public void aRenditionNameHasNoQuote() {
        assertEquals("Director's 'cut'", Convert.altName("Director's \"cut\"\n", "", 1));
        assertEquals("fre", Convert.altName("  ", "fre", 1));
        assertEquals("Sound 3", Convert.altName("", "", 3));
    }
}
