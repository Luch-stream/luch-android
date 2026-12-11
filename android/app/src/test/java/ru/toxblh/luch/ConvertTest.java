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
        // A film's subtitles (PROTOCOL.md 4b), where the row says: the text tracks offered, the picture track burnt in,
        // those sent beside, and what the plan says of it.
        for (String k : new String[]{"subs", "pics"}) {
            if (!want.has(k)) continue;
            JSONArray g = got.optJSONArray(k);
            if (!String.valueOf(g == null ? new JSONArray() : g).equals(String.valueOf(want.getJSONArray(k)))) {
                why.add(k + " " + g + ", expected " + want.get(k));
            }
        }
        if (want.has("burn") && !String.valueOf(got.opt("burn")).equals(String.valueOf(want.get("burn")))) {
            why.add("burn " + got.opt("burn") + ", expected " + want.get("burn"));
        }
        JSONArray says = want.optJSONArray("why_has");
        for (int i = 0; says != null && i < says.length(); i++) {
            if (!p.why.contains(says.getString(i))) why.add("why " + p.why + ", expected it to say " + says.get(i));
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
            List<Convert.SubAlt> subs = new ArrayList<>();
            JSONArray s = r.optJSONArray("subs");
            for (int k = 0; s != null && k < s.length(); k++) {
                JSONObject x = s.getJSONObject(k);
                subs.add(new Convert.SubAlt(Convert.subName(x.optString("title"), x.optString("lang"), x.optInt("n", 1)),
                        x.optString("lang"), x.optString("uri"), x.optBoolean("default"), x.optBoolean("forced")));
            }
            JSONArray size = r.optJSONArray("size");
            String text = Convert.masterPlaylistSubs(r.getString("video"), strings(r.getJSONArray("codecs")),
                    r.getLong("bandwidth"), size == null ? null : new int[]{size.getInt(0), size.getInt(1)}, alts, subs);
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

    @Test
    public void aSubtitleRenditionIsNamedAsASoundOne() {
        assertEquals("Signs 'only'", Convert.subName("Signs \"only\"", "eng", 2));
        assertEquals("eng", Convert.subName("", "eng", 1));
        assertEquals("Subtitles 3", Convert.subName(" ", "", 3));
    }

    @Test
    public void aSubtitleRenditionIsOneWebVttPieceOfTheWholeFilm() {
        assertEquals("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:61\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:60.500,\n"
                + "0.vtt\n#EXT-X-ENDLIST\n", Convert.subsPlaylist(60.5));
        String vtt = Convert.webvtt(Arrays.asList(
                new Convert.TextCue(5_500_000, -1, "Two lines,\n\nthe second \n"),
                new Convert.TextCue(1_000_000, 3_000_000, "Hello <i>world</i> " + Convert.vttEscape("& <friends>")),
                new Convert.TextCue(7_000_000, -1, "  "),
                new Convert.TextCue(6_000_000, -1, "the last: 5 s"),
                new Convert.TextCue(-2_000_000, -1_000_000, "before the film")));
        assertEquals("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n\n"
                + "00:00:01.000 --> 00:00:03.000\nHello <i>world</i> &amp; &lt;friends&gt;\n\n"
                + "00:00:05.500 --> 00:00:06.000\nTwo lines,\nthe second\n\n"
                + "00:00:06.000 --> 00:00:07.000\nthe last: 5 s\n\n", vtt);
    }

    // ---- a picture track's Matroska file ----

    /** EBML elements of {@code d} from {@code from} to {@code to}: id, start of data, length of data, start. */
    private static List<long[]> ebml(byte[] d, int from, int to) {
        List<long[]> out = new ArrayList<>();
        int i = from;
        while (i < to) {
            int begin = i;
            int first = d[i] & 0xff, n = Integer.numberOfLeadingZeros(first) - 23;
            long id = 0;
            for (int k = 0; k < n; k++) id = id << 8 | (d[i + k] & 0xff);
            i += n;
            int s = d[i] & 0xff, m = Integer.numberOfLeadingZeros(s) - 23;
            long len = s & (0xff >> m);
            for (int k = 1; k < m; k++) len = len << 8 | (d[i + k] & 0xff);
            i += m;
            out.add(new long[]{id, i, len, begin});
            i += (int) len;
        }
        assertEquals("elements end where their parent does", to, i);
        return out;
    }

    private static long[] child(byte[] d, long[] parent, long id) {
        for (long[] e : ebml(d, (int) parent[1], (int) (parent[1] + parent[2]))) if (e[0] == id) return e;
        return null;
    }

    private static long uint(byte[] d, long[] e) {
        long v = 0;
        for (int k = 0; k < e[2]; k++) v = v << 8 | (d[(int) e[1] + k] & 0xff);
        return v;
    }

    @Test
    public void aPictureTrackGoesBesideAsAMatroskaFileOfItAlone() {
        Mks m = new Mks("application/pgs", null, "eng", "Signs", true, true);
        assertTrue(m.add(1_000_000, new byte[]{1, 2, 3}));
        assertTrue(m.add(3_000_000, new byte[]{4}));
        assertTrue("going back: left out", !m.add(2_000_000, new byte[]{5}));
        assertTrue(m.add(40_000_000, new byte[]{6, 7}));
        byte[] d = m.bytes(60_000_000);
        List<long[]> top = ebml(d, 0, d.length);
        assertEquals(2, top.size());
        assertEquals(0x1A45DFA3L, top.get(0)[0]);
        long[] seg = top.get(1);
        assertEquals(0x18538067L, seg[0]);
        List<long[]> in = ebml(d, (int) seg[1], (int) (seg[1] + seg[2]));
        // Info, Tracks, Cues, then a cluster for 1..31 s and one from 40 s
        assertEquals(Arrays.asList(0x1549A966L, 0x1654AE6BL, 0x1C53BB6BL, 0x1F43B675L, 0x1F43B675L),
                Arrays.asList(in.get(0)[0], in.get(1)[0], in.get(2)[0], in.get(3)[0], in.get(4)[0]));
        long[] entry = child(d, in.get(1), 0xAE);
        assertEquals("S_HDMV/PGS", new String(d, (int) child(d, entry, 0x86)[1], (int) child(d, entry, 0x86)[2],
                StandardCharsets.US_ASCII));
        assertEquals(0x11, uint(d, child(d, entry, 0x83)));
        assertEquals(1, uint(d, child(d, entry, 0x88)));
        assertEquals(1, uint(d, child(d, entry, 0x55AA)));
        assertEquals("eng", new String(d, (int) child(d, entry, 0x22B59C)[1], 3, StandardCharsets.US_ASCII));
        // each cue point names its cluster's time and place from the segment's data
        List<long[]> points = ebml(d, (int) in.get(2)[1], (int) (in.get(2)[1] + in.get(2)[2]));
        assertEquals(2, points.size());
        for (int k = 0; k < 2; k++) {
            long[] cluster = in.get(3 + k);
            long[] pos = child(d, child(d, points.get(k), 0xB7), 0xF1);
            assertEquals(cluster[3] - seg[1], uint(d, pos));
            assertEquals(k == 0 ? 1000 : 40000, uint(d, child(d, points.get(k), 0xB3)));
            assertEquals(k == 0 ? 1000 : 40000, uint(d, child(d, cluster, 0xE7)));
        }
        // the first cluster's second block: 2000 ms after its start, a key frame, its packet as it was
        List<long[]> blocks = new ArrayList<>();
        for (long[] e : ebml(d, (int) in.get(3)[1], (int) (in.get(3)[1] + in.get(3)[2]))) if (e[0] == 0xA3) blocks.add(e);
        assertEquals(2, blocks.size());
        int b = (int) blocks.get(1)[1];
        assertEquals(0x81, d[b] & 0xff);
        assertEquals(2000, ((d[b + 1] & 0xff) << 8) | (d[b + 2] & 0xff));
        assertEquals(0x80, d[b + 3] & 0xff);
        assertEquals(4, d[b + 4]);
        assertEquals(0, new Mks("application/vobsub", new byte[]{1}, "", "", false, false).size());
    }
}
