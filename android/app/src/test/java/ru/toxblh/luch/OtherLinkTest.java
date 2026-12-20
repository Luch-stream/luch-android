// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

    static ShareServer.Source bytes(String s) {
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
            assertEquals(Arrays.asList("media", "photo", "doc"), list(w.getJSONArray("modes")));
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

    /**
     * The next picture's LOAD ends the one before (IDLE INTERRUPTED of the old media session, said unasked): ours, not
     * another sender's, so the show goes on, turn after turn.
     */
    @Test
    public void castPhotoTurnsDoNotEndTheShow() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            List<String> urls = new ArrayList<>();
            for (int i = 0; i < 3; i++) urls.add(srv.share(bytes("jpeg " + i), "image/jpeg", "p" + i + ".jpg", "127.0.0.1"));
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(urls, 0), "photo_ready", null);
            assertEquals(0, until(l, "photo_index", 2000, null).getInt("index"));
            List<JSONObject> seen = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                l.send(new JSONObject().put("t", "photo_index").put("index", i % 3));
                assertEquals(i % 3, until(l, "photo_index", 2000, seen).getInt("index"));
            }
            assertNoStop(l, 2500, seen);
            l.close();
        }
    }

    /** As for pictures, the gallery's next video on a Cast TV: the old media's INTERRUPTED does not end the show. */
    @Test
    public void castNextVideoDoesNotEndTheShow() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String a = srv.share(bytes("film a"), "video/mp4", "a.mp4", "127.0.0.1");
            String b = srv.share(bytes("film b"), "video/mp4", "b.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(media(a, "video/mp4"), "media_ready", null);
            List<JSONObject> seen = new ArrayList<>();
            until(l, "media_state", 2000, seen);
            l.send(media(b, "video/mp4"));
            until(l, "media_ready", 3000, seen);
            assertNoStop(l, 2500, seen);
            l.close();
        }
    }

    /** A Cast TV tells its position on changes only: the phone carries it on, and a skip goes from where it is now. */
    @Test
    public void castPositionIsCarriedOnAndSkipGoesFromIt() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            tv.posFrom = 100;   // as if it had played a while
            l.request(media(url, "video/mp4"), "media_ready", null);
            tv.posFrom = 120;
            tv.playingSince = System.currentTimeMillis();
            Thread.sleep(200);
            // the LOAD's answer said ~0 s: a seek makes the TV tell where it is (120 s)
            l.send(new JSONObject().put("t", "media_cmd").put("do", "seek").put("pos", 120));
            assertTrue(tv.saw("SEEK 120", 2000));
            Thread.sleep(6500);   // no news from the TV meanwhile: the phone's states go on from 120
            List<JSONObject> seen = new ArrayList<>();
            JSONObject st = until(l, "media_state", 2000, seen);
            while (true) {
                try {
                    JSONObject m = l.next(50);
                    if ("media_state".equals(m.optString("t"))) st = m;
                } catch (SocketTimeoutException drained) {
                    break;
                }
            }
            assertTrue("carried on past 123 s: " + st, st.getDouble("pos") > 123);
            l.send(new JSONObject().put("t", "media_cmd").put("do", "skip").put("by", 10));
            boolean near = false;
            for (int i = 0; i < 20 && !near; i++) {
                Thread.sleep(100);
                for (String e : new ArrayList<>(tv.log)) {
                    if (e.startsWith("SEEK ")) {
                        long to = Long.parseLong(e.substring(5));
                        near |= to >= 134 && to <= 140;
                    }
                }
            }
            assertTrue("a skip of 10 s from about 127 s: " + tv.log, near);
            l.close();
        }
    }

    /** The gallery's next thing refused by the TV is said as a receiver says it (error for media), not lost. */
    @Test
    public void aRefusedNextItemIsAnErrorMessage() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String a = srv.share(bytes("film a"), "video/mp4", "a.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(media(a, "video/mp4"), "media_ready", null);
            tv.failLoads = true;
            l.send(media("http://127.0.0.1:1/b.mkv", "video/x-matroska"));
            JSONObject e = until(l, "error", 3000, null);
            assertEquals("media", e.getString("for"));
            assertEquals("failed", e.getString("code"));
            l.close();
        }
    }

    /** A slow renderer: polls while the next picture's Play is on its way see the new link, and must not end the show. */
    @Test
    public void dlnaPhotoTurnOnASlowTvDoesNotEndTheShow() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            List<String> urls = new ArrayList<>();
            for (int i = 0; i < 2; i++) urls.add(srv.share(bytes("jpeg " + i), "image/jpeg", "p" + i + ".jpg", "127.0.0.1"));
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(urls, 0), "photo_ready", null);
            assertEquals(0, until(l, "photo_index", 2000, null).getInt("index"));
            tv.slowPlayMs = 2500;   // two polls or more while Play is on its way
            l.send(new JSONObject().put("t", "photo_index").put("index", 1));
            List<JSONObject> seen = new ArrayList<>();
            assertEquals(1, until(l, "photo_index", 1000, seen).getInt("index"));   // send() returned after Play
            tv.slowPlayMs = 0;
            assertNoStop(l, 2500, seen);
            l.close();
        }
    }

    /** A video started paused on a renderer still TRANSITIONING: its 701 to Pause is waited out, not a failure. */
    @Test
    public void dlnaPausedStartWaitsOutTransitioning() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            tv.transitioningMs = 1000;
            l.request(media(url, "video/mp4").put("paused", true), "media_ready", null);
            assertTrue(tv.log.contains("Pause refused"));
            assertEquals("PAUSED_PLAYBACK", tv.state);
            l.close();
        }
    }

    /**
     * A video moved to a DLNA TV (PROTOCOL.md 4p): the state told right after Play is assumed, not the TV's; the TV is
     * sought to start only once it says it plays, asked again while it answers 701.
     */
    @Test
    public void aMovedVideoOnDlnaSeeksOnceItPlays() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            tv.transitioningMs = 1500;
            l.request(media(url, "video/mp4").put("start", 42.0), "media_ready", null);
            JSONObject first = until(l, "media_state", 1000, null);
            assertTrue("the state after Play is assumed: " + first, first.optBoolean("assumed"));
            assertFalse(tv.log.toString(), tv.log.toString().contains("Seek 0:00:42"));
            List<JSONObject> seen = new ArrayList<>();
            JSONObject real = until(l, "media_state", 6000, seen);
            assertFalse(real.optBoolean("assumed"));
            long until = System.currentTimeMillis() + 6000;
            while (!tv.log.contains("Seek 0:00:42") && System.currentTimeMillis() < until) Thread.sleep(50);
            assertTrue(tv.log.toString(), tv.log.contains("Seek 0:00:42"));
            assertFalse("a seek is never asked while the TV starts", tv.log.contains("Seek refused"));
            l.close();
        }
    }

    private static void assertNoStop(TvLink l, long ms, List<JSONObject> seen) throws IOException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            try {
                JSONObject m = l.next(200);
                seen.add(m);
            } catch (SocketTimeoutException quiet) {
                // nothing new
            }
        }
        for (JSONObject m : seen) {
            assertTrue("the show ended: " + seen, !"stop".equals(m.optString("t")) && !"error".equals(m.optString("t")));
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

    /** The phone's volume keys on a show to a Cast TV (its media session's VolumeProvider): RECEIVER's SET_VOLUME. */
    @Test
    public void castVolumeIsSetVolume() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            assertEquals(35.0, until(l, "volume", 2000, null).getDouble("level"), 0.001);
            l.request(media(url, "video/mp4"), "media_ready", null);
            l.send(new JSONObject().put("t", "volume").put("level", 60));
            assertEquals(60.0, until(l, "volume", 3000, null).getDouble("level"), 0.001);
            assertEquals(0.6, tv.level, 0.001);
            l.send(new JSONObject().put("t", "volume").put("step", -1));   // 5 points from the last level heard
            assertEquals(55.0, until(l, "volume", 3000, null).getDouble("level"), 0.001);
            l.send(new JSONObject().put("t", "volume").put("muted", true));
            assertTrue(until(l, "volume", 3000, null).getBoolean("muted"));
            assertTrue(tv.muted);
            l.close();
        }
    }

    @Test
    public void dlnaVolumeIsSetVolumeAndSetMute() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer()) {
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            l.send(new JSONObject().put("t", "volume").put("level", 42));
            assertEquals(42.0, until(l, "volume", 3000, null).getDouble("level"), 0.001);
            assertEquals(42, tv.volume);
            l.send(new JSONObject().put("t", "volume").put("muted", true));
            until(l, "volume", 3000, null);
            assertTrue(tv.muted);
            l.close();
        }
    }

    @Test
    public void anAirPlayTvHasNoVolume() throws Exception {
        try (FakeTvs.AirPlay tv = new FakeTvs.AirPlay()) {
            OtherLink l = OtherLink.open(tv.tv("0x527FFFF7,0x1E"));
            l.hello(new JSONObject(), "x", null, null);
            l.send(new JSONObject().put("t", "volume").put("level", 42));
            JSONObject e = until(l, "error", 2000, null);
            assertEquals("no_volume", e.getString("code"));
            assertEquals("volume", e.getString("for"));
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
    public void anOldWayAirPlayTvThatRefusesSaysSo() throws Exception {
        try (FakeTvs.AirPlay tv = new FakeTvs.AirPlay()) {
            tv.playAnswer = 403;
            OtherLink l = OtherLink.open(tv.tv("0x527FFFF7,0x1E"));
            l.hello(new JSONObject(), "x", null, null);
            try {
                l.request(media("http://127.0.0.1:1/film.mp4", "video/mp4"), "media_ready", null);
                fail("refused");
            } catch (Link.Failure f) {
                assertEquals("not_allowed", f.code);
                assertTrue(f.getMessage(), f.getMessage().contains("allowance"));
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

    // ---- a show the TV took half (PROTOCOL.md 4p): stopped, as it is ours; one it refused outright is not ----

    /** A player whose show and pause do as told; what it was asked, in order. */
    private static final class Half implements OtherLink.Player {
        final List<String> did = new ArrayList<>();
        boolean showFails, pauseFails, mayHaveTaken;

        @Override
        public JSONObject connect() {
            return null;
        }

        @Override
        public void show(OtherLink.Item item) throws IOException {
            did.add("show");
            if (showFails) throw new IOException("no answer");
        }

        @Override
        public void command(String what, double pos) throws IOException {
            did.add(what);
            if (pauseFails && "pause".equals(what)) throw new IOException("pause refused");
        }

        @Override
        public OtherLink.Seen poll(long ms) {
            return new OtherLink.Seen();
        }

        @Override
        public void stop() {
            did.add("stop");
        }

        @Override
        public boolean mayHaveTaken() {
            return mayHaveTaken;
        }

        @Override
        public void close() {
        }
    }

    private static void refused(OtherLink l, JSONObject m) throws Exception {
        try {
            l.request(m, "media_ready", null);
            fail("the TV did not play it: a refusal");
        } catch (IOException expected) {
            // as asked
        }
    }

    @Test
    public void aVideoTakenWhosePauseFailsIsStopped() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer()) {
            Half p = new Half();
            p.pauseFails = true;
            OtherLink l = new OtherLink(Dlna.describe(tv.location(), 3000), p);
            refused(l, media("http://127.0.0.1:1/film", "video/mp4").put("paused", true));
            assertEquals(Arrays.asList("show", "pause", "stop"), p.did);
            l.close();
        }
    }

    @Test
    public void aVideoTheTvMayBeLoadingIsStoppedOneItRefusedIsNot() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer()) {
            Half loading = new Half();
            loading.showFails = true;
            loading.mayHaveTaken = true;
            OtherLink l = new OtherLink(Dlna.describe(tv.location(), 3000), loading);
            refused(l, media("http://127.0.0.1:1/film", "video/mp4"));
            assertEquals(Arrays.asList("show", "stop"), loading.did);
            l.close();
            Half no = new Half();
            no.showFails = true;
            OtherLink l2 = new OtherLink(Dlna.describe(tv.location(), 3000), no);
            refused(l2, media("http://127.0.0.1:1/film", "video/mp4"));
            assertEquals(Arrays.asList("show"), no.did);
            l2.close();
        }
    }

    @Test
    public void aDlnaTvThatTookTheLinkButWillNotPlayItIsStopped() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer()) {
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            tv.failPlay = true;
            refused(l, media("http://127.0.0.1:1/film", "video/mp4"));
            List<String> log = new ArrayList<>(tv.log);
            assertEquals(log.toString(), Arrays.asList("SetAVTransportURI", "Play refused", "Stop"), log);
            l.close();
        }
    }

    @Test
    public void aCastLoadNotAnsweredInTimeIsStoppedOneRefusedIsNot() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast()) {
            CastV2.Player p = new CastV2.Player(tv.tv());
            p.loadMs = 500;
            OtherLink l = new OtherLink(tv.tv(), p);
            l.hello(new JSONObject(), "x", null, null);
            tv.silentLoads = true;
            refused(l, media("http://127.0.0.1:1/film", "video/mp4"));
            assertTrue("the half-loaded app stopped: " + tv.log, tv.saw("STOP", 2000));
            l.close();
        }
        try (FakeTvs.Cast tv = new FakeTvs.Cast()) {
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            tv.failLoads = true;
            refused(l, media("http://127.0.0.1:1/film", "video/mp4"));
            Thread.sleep(300);
            assertFalse("a LOAD refused outright is not stopped: " + tv.log, tv.log.contains("STOP"));
            l.close();
        }
    }
    /** Photos as the phone sends them to DLNA: made to fit, so the DIDL names their JPEG profile. */
    private static JSONObject fittedPhotos(List<String> urls) throws Exception {
        JSONObject m = photos(urls, 0);
        for (int i = 0; i < urls.size(); i++) m.getJSONArray("items").getJSONObject(i).put("fitted", true);
        return m;
    }

    /** What the link noticed about a picture: its log lines and the problems it would report. */
    private static final class Notes implements OtherLink.Diag {
        final ShareServer srv;
        final List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> problems = java.util.Collections.synchronizedList(new ArrayList<>());

        Notes(ShareServer srv) {
            this.srv = srv;
        }

        @Override
        public ShareServer.Fetched fetched(String url) {
            return srv.fetched(url);
        }

        @Override
        public void restart(String url) {
            srv.restart(url);
        }

        @Override
        public void say(String line) {
            lines.add(line);
        }

        @Override
        public void problem(String what, String detail) {
            problems.add(what + ": " + detail);
        }

        boolean problem(String what, long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                synchronized (problems) {
                    for (String p : problems) if (p.startsWith(what + ":")) return true;
                }
                Thread.sleep(50);
            }
            return false;
        }
    }

    /** LG's renderer: a JPEG made to fit is named JPEG_LRG in the DIDL, as the HTTP answer names it. */
    @Test
    public void aFittedPhotoNamesItsJpegProfile() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("jpeg"), "image/jpeg", "p.jpg", "127.0.0.1", PhotoFit.features("JPEG_LRG"));
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            l.request(fittedPhotos(Arrays.asList(url)), "photo_ready", null);
            assertTrue(tv.lastMeta, tv.lastMeta.contains("http-get:*:image/jpeg:" + PhotoFit.features("JPEG_LRG")));
            assertTrue(tv.lastMeta, tv.lastMeta.contains("object.item.imageItem.photo"));
            l.close();
        }
    }

    /** A TV still taking the link answers Play with 701: asked again, not a failed show. */
    @Test
    public void playRefusedWhileTheTvTakesTheLinkIsAskedAgain() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("jpeg"), "image/jpeg", "p.jpg", "127.0.0.1");
            tv.play701Ms = 800;
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(Arrays.asList(url), 0), "photo_ready", null);
            assertTrue(tv.saw("Play refused 701", 100));
            assertTrue(tv.saw("Play", 100));
            l.close();
        }
    }

    /** A black picture: the TV took the link and never fetched it. Said in the log and reported, no names. */
    @Test
    public void aPhotoTheTvNeverFetchedIsReported() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("jpeg"), "image/jpeg", "Secret_name.jpg", "127.0.0.1");
            tv.fetches = false;
            tv.photoState = "TRANSITIONING";
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            Notes n = new Notes(srv);
            l.diag(n, 1500);
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(Arrays.asList(url), 0), "photo_ready", null);
            assertTrue(n.problems.toString(), n.problem("photo_not_fetched", 5000));
            for (String s : n.problems) assertFalse(s, s.contains("Secret") || s.contains("127.0.0.1"));
            for (String s : n.lines) assertFalse(s, s.contains("Secret") || s.contains("127.0.0.1"));
            l.close();
        }
    }

    /** Fetched whole, but the TV stays TRANSITIONING: it could not show what it got. */
    @Test
    public void aPhotoTheTvFetchedButNeverShowedIsReported() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("jpeg"), "image/jpeg", "p.jpg", "127.0.0.1");
            tv.photoState = "TRANSITIONING";
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            Notes n = new Notes(srv);
            l.diag(n, 1500);
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(Arrays.asList(url), 0), "photo_ready", null);
            assertTrue(n.problems.toString(), n.problem("photo_not_shown", 5000));
            l.close();
        }
    }

    /** A picture that went well: one line saying so, nothing reported. */
    @Test
    public void aShownPhotoIsLoggedAndNotReported() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(bytes("jpeg"), "image/jpeg", "p.jpg", "127.0.0.1");
            OtherLink l = OtherLink.open(Dlna.describe(tv.location(), 3000));
            Notes n = new Notes(srv);
            l.diag(n, 1500);
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(Arrays.asList(url), 0), "photo_ready", null);
            Thread.sleep(3000);
            assertTrue(n.problems.toString(), n.problems.isEmpty());
            boolean shown = false;
            synchronized (n.lines) {
                for (String s : n.lines) shown |= s.startsWith("photo 1/1 on dlna (") && s.contains("): fetched");
            }
            assertTrue(n.lines.toString(), shown);
            l.close();
        }
    }

    /** Records what a TV is asked to show; refuses the next show when asked to. */
    private static final class Shows implements OtherLink.Player {
        final List<String> shown = new ArrayList<>();
        volatile boolean refuseNext;

        @Override
        public JSONObject connect() {
            return null;
        }

        @Override
        public void show(OtherLink.Item item) throws IOException {
            if (refuseNext) {
                refuseNext = false;
                throw new IOException("refused");
            }
            shown.add(item.url.substring(item.url.lastIndexOf('/') + 1) + (item.photo ? "" : " not a photo")
                    + (item.fitted ? "" : " not fitted"));
        }

        @Override
        public void command(String what, double pos) {
        }

        @Override
        public OtherLink.Seen poll(long ms) throws IOException {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return new OtherLink.Seen();
        }

        @Override
        public void stop() {
        }

        @Override
        public void close() {
        }
    }

    /** luchd's album/deck on a DLNA TV: each page a JPEG made on the phone, shown as a photo; blank as black. */
    @Test
    public void aPresentationIsItsPagesAsPhotosTurnedAndBlanked() throws Exception {
        try (FakeTvs.Renderer tv = new FakeTvs.Renderer()) {
            Shows p = new Shows();
            OtherTv t = Dlna.describe(tv.location(), 3000);
            assertTrue(t.can().contains("doc"));
            OtherLink l = new OtherLink(t, p);
            JSONArray pages = new JSONArray();
            for (int i = 1; i <= 4; i++) {
                pages.put(new JSONObject().put("url", "http://127.0.0.1:1/x/" + i + ".jpg").put("mime", "image/jpeg")
                        .put("fitted", true));
            }
            JSONObject ready = l.request(new JSONObject().put("t", "doc").put("url", "http://127.0.0.1:1/x/talk.pdf")
                    .put("page", 1).put("pages", pages)
                    .put("blank", new JSONObject().put("url", "http://127.0.0.1:1/x/black.jpg")), "doc_ready", null);
            assertEquals("doc_ready", ready.getString("t"));
            assertEquals(4, ready.getInt("pages"));
            assertEquals(1, until(l, "doc_page", 2000, null).getInt("page"));
            l.send(new JSONObject().put("t", "doc_page").put("page", 3));
            assertEquals(3, until(l, "doc_page", 2000, null).getInt("page"));
            p.refuseNext = true;
            l.send(new JSONObject().put("t", "doc_page").put("page", 0));
            assertEquals("a refused turn leaves the page up, said back", 3, until(l, "doc_page", 2000, null).getInt("page"));
            l.send(new JSONObject().put("t", "blank").put("on", true));
            assertTrue(until(l, "blank", 2000, null).getBoolean("on"));
            l.send(new JSONObject().put("t", "blank").put("on", false));
            assertFalse(until(l, "blank", 2000, null).getBoolean("on"));
            assertEquals(Arrays.asList("2.jpg", "4.jpg", "black.jpg", "4.jpg"), p.shown);
            // photos are no presentation: a page turn is unknown there, as on an older receiver
            l.request(new JSONObject().put("t", "photo").put("index", 0).put("items", new JSONArray()
                    .put(new JSONObject().put("url", "http://127.0.0.1:1/x/a.jpg").put("mime", "image/jpeg"))), "photo_ready", null);
            l.send(new JSONObject().put("t", "doc_page").put("page", 1));
            JSONObject e = until(l, "error", 2000, null);
            assertEquals("unknown", e.getString("code"));
            l.close();
        }
    }
}
