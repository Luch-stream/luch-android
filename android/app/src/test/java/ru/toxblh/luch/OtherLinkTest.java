// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * A show on each kind of TV without Luch, through OtherLink as CastService drives it (Luch's messages in, Luch's
 * messages out), against the fake TVs: the TV is told what luchd tells it, fetches the file from the phone's
 * ShareServer, and what it does comes back as media_state, volume and stop.
 */
public class OtherLinkTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private static ShareServer.Source bytes(String s) {
        byte[] d = s.getBytes(StandardCharsets.UTF_8);
        return new ShareServer.Source() {
            @Override
            public long length() {
                return d.length;
            }

            @Override
            public InputStream open(long from) {
                return new ByteArrayInputStream(d, (int) from, d.length - (int) from);
            }
        };
    }

    private static JSONObject media(String url, String mime) throws Exception {
        return new JSONObject().put("t", "media").put("via", "sender").put("title", "Holiday")
                .put("src", new JSONArray().put(new JSONObject().put("url", url).put("mime", mime)));
    }

    private static JSONObject photos(List<String> urls, int index) throws Exception {
        JSONArray items = new JSONArray();
        for (String u : urls) items.put(new JSONObject().put("url", u).put("mime", "image/jpeg").put("name", "p.jpg"));
        return new JSONObject().put("t", "photo").put("index", index).put("items", items);
    }

    /** Messages until one of type {@code t} (within {@code ms}); the ones before it are added to {@code seen}. */
    private static JSONObject until(TvLink l, String t, long ms, List<JSONObject> seen) throws IOException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            JSONObject m;
            try {
                m = l.next(200);
            } catch (SocketTimeoutException quiet) {
                continue;
            }
            if (t.equals(m.optString("t"))) return m;
            if (seen != null) seen.add(m);
        }
        throw new AssertionError("no " + t + " within " + ms + " ms; seen " + seen);
    }

    @Test
    public void aVideoOnCastLaunchesLoadsTellsAndStops() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("not really a film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            JSONObject w = l.hello(new JSONObject(), "x", null, null);
            assertEquals(Arrays.asList("media", "photo"), list(w.getJSONArray("modes")));
            // the TV's volume, as a receiver pushes it: for the TVs page (PROTOCOL.md 4e)
            JSONObject v = until(l, "volume", 2000, null);
            assertEquals(35.0, v.getDouble("level"), 0.001);
            assertEquals("media_ready", l.request(media(url, "video/mp4"), "media_ready", null).getString("t"));
            assertTrue(tv.saw("LAUNCH", 1000));
            assertTrue(tv.saw("LOAD video/mp4 BUFFERED", 1000));
            assertTrue("the TV fetched the film from the phone", tv.fetchedOk(3000));
            assertEquals("playing", until(l, "media_state", 3000, null).getString("state"));
            l.send(new JSONObject().put("t", "media_cmd").put("do", "pause"));
            assertTrue(tv.saw("PAUSE", 2000));
            tv.volumeTo(0.5);
            assertEquals(50.0, until(l, "volume", 3000, null).getDouble("level"), 0.001);
            l.send(new JSONObject().put("t", "stop"));
            assertTrue("the app is stopped: the TV goes back to its home", tv.saw("STOP", 2000));
            l.close();
        }
    }

    @Test
    public void aVideoPlayedOutOnCastEndsTheShow() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(media(url, "video/mp4"), "media_ready", null);
            until(l, "media_state", 3000, null);
            tv.playOut();
            List<JSONObject> seen = new ArrayList<>();
            JSONObject stop = until(l, "stop", 4000, seen);
            assertEquals("ended", stop.getString("reason"));
            boolean ended = false;
            for (JSONObject m : seen) ended |= "ended".equals(m.optString("state"));
            assertTrue("media_state ended before the stop: " + seen, ended);
            try {
                l.next(300);
                fail("the show is over");
            } catch (EOFException expected) {
                // as a receiver that closed
            }
            l.close();
        }
    }

    @Test
    public void photosOnCastTurnByLoadAndSayWhichIsUp() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            List<String> urls = new ArrayList<>();
            for (int i = 0; i < 3; i++) urls.add(srv.share(bytes("jpeg " + i), "image/jpeg", "p" + i + ".jpg", "127.0.0.1"));
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(urls, 1), "photo_ready", null);
            assertEquals(1, until(l, "photo_index", 2000, null).getInt("index"));
            assertTrue(tv.saw("LOAD image/jpeg NONE", 1000));
            l.send(new JSONObject().put("t", "photo_index").put("index", 2));
            assertEquals(2, until(l, "photo_index", 2000, null).getInt("index"));
            // zoom has no Cast counterpart: "unknown", as an older receiver says
            l.send(new JSONObject().put("t", "photo_view").put("index", 2).put("zoom", 2));
            JSONObject e = until(l, "error", 2000, null);
            assertEquals("unknown", e.getString("code"));
            assertEquals("photo_view", e.getString("for"));
            l.close();
        }
    }

    @Test
    public void aVideoOnDlnaIsSetPlayedPolledAndStopped() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            OtherTv t = Dlna.describe(tv.location(), 3000);
            assertNotNull(t);
            String url = srv.share(bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(t);
            JSONObject w = l.hello(new JSONObject(), "x", null, null);
            assertEquals(Arrays.asList("image/jpeg", "image/png"), list(w.getJSONArray("image_types")));
            l.request(media(url, "video/mp4"), "media_ready", null);
            assertEquals(Arrays.asList("SetAVTransportURI", "Play"), new ArrayList<>(tv.log));
            assertEquals("object.item.videoItem", tv.lastClass);
            assertTrue(tv.fetchedOk(3000));
            JSONObject st = until(l, "media_state", 3000, null);
            assertEquals("playing", st.getString("state"));
            l.send(new JSONObject().put("t", "media_cmd").put("do", "seek").put("pos", 65));
            assertTrue(tv.saw("Seek", 2000));
            Thread.sleep(1500);   // a poll that sees it play
            // stopped with the TV's remote, not near the end: the show ends, by the receiver
            tv.state = "STOPPED";
            assertEquals("receiver", until(l, "stop", 4000, null).getString("reason"));
            l.close();
        }
    }

    @Test
    public void aSoundOnDlnaIsAMusicTrack() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer()) {
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            l.request(media("http://127.0.0.1:1/song.mp3", "audio/mpeg"), "media_ready", null);
            assertEquals("object.item.audioItem.musicTrack", tv.lastClass);
            l.send(new JSONObject().put("t", "stop"));
            assertTrue(tv.saw("Stop", 1000));
            l.close();
        }
    }

    @Test
    public void photosOnDlnaAreSetOneATurnAndAnotherSenderEndsTheShow() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            List<String> urls = new ArrayList<>();
            for (int i = 0; i < 2; i++) urls.add(srv.share(bytes("jpeg " + i), "image/jpeg", "p" + i + ".jpg", "127.0.0.1"));
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(urls, 0), "photo_ready", null);
            assertEquals("object.item.imageItem.photo", tv.lastClass);
            l.send(new JSONObject().put("t", "photo_index").put("index", 1));
            assertEquals(urls.get(1), tv.uri);
            // a picture's state says nothing; another link on the TV does
            tv.uri = "http://192.168.1.99/other.jpg";
            assertEquals("replaced_by_other", until(l, "stop", 4000, null).getString("reason"));
            l.close();
        }
    }

    /** A photo up for long says nothing: the show stays while the TV answers its polls, and ends when it goes. */
    @Test
    public void aQuietPhotoStaysUntilTheTvGoes() throws Exception {
        FakeTvs.Renderer tv = new FakeTvs.Renderer();
        try (ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("jpeg"), "image/jpeg", "p.jpg", "127.0.0.1");
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(Arrays.asList(url), 0), "photo_ready", null);
            assertEquals(0, until(l, "photo_index", 2000, null).getInt("index"));
            long t0 = System.currentTimeMillis();
            java.util.concurrent.Future<JSONObject> next = java.util.concurrent.Executors.newSingleThreadExecutor()
                    .submit(() -> l.next(1500));   // CastService's listen waits so (40 s there)
            Thread.sleep(3500);
            assertTrue("no timeout while the TV answers", !next.isDone());
            tv.close();   // the TV goes: its polls fail
            try {
                // gone after three failed polls, or quiet for longer than asked: either ends CastService's show
                JSONObject m = next.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals("stop", m.getString("t"));
                assertEquals("gone", m.getString("reason"));
            } catch (java.util.concurrent.ExecutionException e) {
                assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof SocketTimeoutException);
            }
            assertTrue(System.currentTimeMillis() - t0 > 3500);
            l.close();
        } finally {
            tv.close();
        }
    }

    @Test
    public void dlnaLevelsAreGetVolumeAndGetMute() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer()) {
            tv.volume = 23;
            tv.muted = true;
            String[] v = Dlna.volume(Dlna.describe(tv.location(), 3000), 1500);
            assertEquals("23", v[0]);
            assertEquals("1", v[1]);
            TvLevels levels = new TvLevels();
            levels.dlna(v[0], v[1]);
            assertEquals("🔇 23%", levels.text(true));
        }
    }

    @Test
    public void castLevelsAreItsReceiverStatus() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast()) {
            JSONObject status = CastV2.status(tv.tv(), 1500);
            TvLevels levels = new TvLevels();
            levels.cast(status);
            assertEquals("🔊 35%", levels.text(true));
            assertEquals(Arrays.asList("GET_STATUS"), filter(tv.log, "GET_STATUS", "LAUNCH"));
        }
    }

    @Test
    public void aVideoOnAnOldWayAirPlayTvGoesByPlayOnOneConnection() throws Exception {
        try (FakeTvs.AirPlay tv = new FakeTvs.AirPlay(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv("0x527FFFF7,0x1E"));
            JSONObject w = l.hello(new JSONObject(), "x", null, null);
            assertEquals(Arrays.asList("media"), list(w.getJSONArray("modes")));
            l.request(media(url, "video/mp4"), "media_ready", null);
            Map<String, Object> body = tv.playBody;
            assertEquals(url, body.get("Content-Location"));
            assertEquals(0.0, body.get("Start-Position-Seconds"));
            assertTrue(tv.fetchedOk(3000));
            // XGIMI says nothing in /playback-info: it is taken as playing
            assertEquals("playing", until(l, "media_state", 2000, null).getString("state"));
            assertTrue(tv.saw("GET /playback-info", 3000));
            l.send(new JSONObject().put("t", "media_cmd").put("do", "pause"));
            assertTrue(tv.saw("POST /rate", 2000));
            l.send(new JSONObject().put("t", "stop"));
            assertTrue(tv.saw("POST /stop", 2000));
            assertNotNull(tv.sessionId);
            l.close();
        }
    }

    @Test
    public void anAppleTv3TellsItsStateAndItsEnd() throws Exception {
        try (FakeTvs.AirPlay tv = new FakeTvs.AirPlay()) {
            tv.tells = true;
            OtherLink l = OtherLink.open(tv.tv("0x527FFFF7,0x1E"));
            l.hello(new JSONObject(), "x", null, null);
            l.request(media("http://127.0.0.1:1/film.mp4", "video/mp4"), "media_ready", null);
            until(l, "media_state", 2000, null);
            Thread.sleep(1200);   // a poll that says it plays
            tv.rate = 0;          // at its end, stopped
            assertEquals("ended", until(l, "stop", 4000, null).getString("reason"));
            l.close();
        }
    }

    @Test
    public void anAirPlayTvThatWantsPairingSaysSo() throws Exception {
        try (FakeTvs.AirPlay tv = new FakeTvs.AirPlay()) {
            tv.playAnswer = 403;
            OtherLink l = OtherLink.open(tv.tv("0x4A7FCFD5,0x38174FDE"));
            l.hello(new JSONObject(), "x", null, null);
            try {
                l.request(media("http://127.0.0.1:1/film.mp4", "video/mp4"), "media_ready", null);
                fail("refused");
            } catch (Link.Failure f) {
                assertEquals("not_allowed", f.code);
                assertTrue(f.getMessage(), f.getMessage().contains("paired"));
            }
            l.close();
        }
    }

    @Test
    public void whatTheWayCannotShowIsRefusedAsAReceiverWould() throws Exception {
        try (FakeTvs.AirPlay tv = new FakeTvs.AirPlay()) {
            OtherLink l = OtherLink.open(tv.tv("0x527FFFF7,0x1E"));
            JSONObject w = l.hello(new JSONObject(), "x", null, null);
            // SharePlan reads the welcome: photos and documents are not offered on this way
            SharePlan photosPlan = SharePlan.of(Arrays.asList(new SharePlan.Shared("image/jpeg", "a.jpg")), null);
            assertEquals(SharePlan.Problem.NO_MODE, photosPlan.check(w));
            SharePlan pdf = SharePlan.of(Arrays.asList(new SharePlan.Shared("application/pdf", "a.pdf")), null);
            assertEquals(SharePlan.Problem.NO_MODE, pdf.check(w));
            l.close();
        }
    }

    @Test
    public void aTvThatIsGoneIsRefusedAtHello() throws Exception {
        FakeTvs.Cast tv = new FakeTvs.Cast();
        OtherTv t = tv.tv();
        tv.close();
        try {
            OtherLink.open(t).hello(new JSONObject(), "x", null, null);
            fail("nobody there");
        } catch (java.net.ConnectException expected) {
            // the TV's doing: CastService says it could not reach it
        }
    }

    private static List<String> list(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    private static List<String> filter(List<String> log, String... keep) {
        List<String> out = new ArrayList<>();
        synchronized (log) {
            for (String s : log) if (Arrays.asList(keep).contains(s)) out.add(s);
        }
        return out;
    }
}
