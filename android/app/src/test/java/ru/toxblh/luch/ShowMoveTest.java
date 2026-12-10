// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * A video's move to another TV (PROTOCOL.md 4p) as CastService runs it: ShowMove against a receiver played here over
 * a plain connection, and against the fake Chromecast through OtherLink. What the old show and the person are told is
 * kept by a recorder.
 */
public class ShowMoveTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    /** What the move did: "stop_old", "stop_new" and each "say:" line, in order. */
    private static final class Did implements ShowMove.Actions {
        final List<String> did = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void stopOld() {
            did.add("stop_old");
        }

        @Override
        public void stopNew() {
            did.add("stop_new");
        }

        @Override
        public void say(String text) {
            did.add("say:" + text);
        }
    }

    /** As CastService's: the new TV told {@code stop} over its own link; recorded too. */
    private static final class Wired implements ShowMove.Actions {
        final Did did = new Did();
        volatile Link link;

        @Override
        public void stopOld() {
            did.stopOld();
        }

        @Override
        public void stopNew() {
            did.stopNew();
            try {
                link.send(new JSONObject().put("t", "stop"));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public void say(String text) {
            did.say(text);
        }
    }

    /** Lines the TV reads until the phone closes the connection. */
    private static void readAll(BufferedReader in, List<JSONObject> into) throws Exception {
        String line;
        while ((line = in.readLine()) != null) into.add(new JSONObject(line));
    }

    private static boolean stopIn(List<JSONObject> got) {
        synchronized (got) {
            for (JSONObject m : got) if ("stop".equals(m.optString("t"))) return true;
        }
        return false;
    }

    private interface Script {
        void play(BufferedReader in, OutputStream out) throws Exception;
    }

    private static void send(OutputStream o, JSONObject m) throws Exception {
        o.write((m + "\n").getBytes(StandardCharsets.UTF_8));
        o.flush();
    }

    private static JSONObject read(BufferedReader in) throws Exception {
        String l = in.readLine();
        if (l == null) throw new AssertionError("the phone closed the connection");
        return new JSONObject(l);
    }

    /** The new TV: a receiver on a port of its own running {@code script}; the phone's link to it. */
    private static Link tv(Script script, AtomicReference<Throwable> failed) throws Exception {
        ServerSocket srv = new ServerSocket(0, 1, LOOPBACK);
        Thread t = new Thread(() -> {
            try (ServerSocket ss = srv; Socket s = ss.accept()) {
                script.play(new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)),
                        s.getOutputStream());
            } catch (Throwable e) {
                failed.set(e);
            }
        });
        t.setDaemon(true);
        t.start();
        byte[] fp = new byte[32];
        return new Link(new Socket(LOOPBACK, srv.getLocalPort()), fp, fp);
    }

    private static final Link.Ui UI = new Link.Ui() {
        @Override
        public void allowOnTv() {
        }

        @Override
        public String code() {
            return null;
        }
    };

    /** The old TV's last media_state: playing at 100 s, double speed, German sound and English subtitles. */
    private static JSONObject oldState() throws Exception {
        return new JSONObject("{\"t\":\"media_state\",\"state\":\"playing\",\"pos\":100,\"dur\":3600,\"rate\":2,"
                + "\"tracks\":{\"audio\":[{\"id\":\"x0\",\"lang\":\"en\"},{\"id\":\"x1\",\"lang\":\"de-DE\",\"label\":\"Deutsch\"}],"
                + "\"sub\":[{\"id\":\"y0\",\"lang\":\"en\",\"label\":\"English\"}]},\"sel\":{\"audio\":\"x1\",\"sub\":\"y0\"}}");
    }

    private static JSONObject newTracks(String state, String audioSel) throws Exception {
        return new JSONObject("{\"t\":\"media_state\",\"state\":\"" + state + "\",\"pos\":110,\"dur\":3600,"
                + "\"tracks\":{\"audio\":[{\"id\":\"a0\",\"lang\":\"en\"},{\"id\":\"a1\",\"lang\":\"de\",\"label\":\"Deutsch\"}],"
                + "\"sub\":[{\"id\":\"s0\",\"lang\":\"fr\"},{\"id\":\"s1\",\"lang\":\"EN\",\"label\":\"English\"}]},"
                + "\"sel\":{\"audio\":\"" + audioSel + "\",\"sub\":null}}");
    }

    private static JSONObject video() throws Exception {
        return SharePlan.of(Collections.singletonList(new SharePlan.Shared("video/mp4", "Film.mp4")), null)
                .moved(110, 2, false).message(Collections.singletonList("http://127.0.0.1:1/film"));
    }

    @Test
    public void theNewTvFirstTheOldStoppedOnceItPlaysTracksAskedOnce() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<JSONObject> got = Collections.synchronizedList(new ArrayList<>());
        Link l = tv((in, out) -> {
            JSONObject m = read(in);
            got.add(m);
            send(out, new JSONObject().put("t", "media_ready"));
            send(out, newTracks("loading", "a0"));
            got.add(read(in));
            got.add(read(in));
            // the receiver did as asked: the same tracks listed again, Deutsch selected
            send(out, newTracks("playing", "a1"));
            Thread.sleep(200);
        }, failed);
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        Handover.Plan plan = Handover.plan(oldState(), "luch", 5);
        assertEquals(110, plan.start, 0.0001);
        List<JSONObject> heard = new ArrayList<>();
        JSONObject last = move.media(l, video(), plan, heard::add, UI);
        assertEquals("playing", last.getString("state"));
        assertTrue(move.taken());
        assertEquals(java.util.Arrays.asList("stop_old", "say:Moved to Bedroom TV"), did.did);
        assertEquals(2, heard.size());
        JSONObject media = got.get(0);
        assertEquals(110, media.getDouble("start"), 0.0001);
        assertEquals(2, media.getDouble("rate"), 0.0001);
        assertFalse(media.has("paused"));
        assertEquals("{\"t\":\"media_cmd\",\"do\":\"audio\",\"id\":\"a1\"}", got.get(1).toString());
        assertEquals("{\"t\":\"media_cmd\",\"do\":\"sub\",\"id\":\"s1\"}", got.get(2).toString());
        assertNull(failed.get());
        l.close();
    }

    /**
     * The new TV refused the request itself, before it took it: it is not told to stop (the stop would end whatever it
     * shows for someone else), the words are said and the old show stays (4p).
     */
    @Test
    public void aRefusedRequestLeavesBothTvsAsTheyWere() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<JSONObject> after = Collections.synchronizedList(new ArrayList<>());
        Link l = tv((in, out) -> {
            read(in);
            send(out, new JSONObject().put("t", "error").put("code", "media_failed").put("for", "media")
                    .put("detail", "this TV cannot decode VP9 2160p.").put("why", "cannot_decode"));
            readAll(in, after);
        }, failed);
        Wired w = new Wired();
        w.link = l;
        ShowMove move = new ShowMove("Living room", "Bedroom TV", w);
        assertNull(move.media(l, video(), Handover.plan(oldState(), "luch", 0), null, UI));
        assertFalse(move.taken());
        assertTrue(move.over());
        assertEquals(Collections.singletonList(
                "say:Could not move to Bedroom TV: this TV cannot decode VP9 2160p. Still on Living room."), w.did.did);
        l.close();
        Thread.sleep(200);
        assertFalse("no stop on the wire: " + after, stopIn(after));
    }

    @Test
    public void aTvThatCannotDecodeItGetsItOnceMoreConverted() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<JSONObject> asked = Collections.synchronizedList(new ArrayList<>());
        Link l = tv((in, out) -> {
            asked.add(read(in));
            send(out, new JSONObject().put("t", "error").put("code", "media_failed").put("for", "media")
                    .put("detail", "this TV cannot decode VP9 2160p").put("why", "cannot_decode")
                    .put("format", new JSONObject().put("codec", "video/x-vnd.on2.vp9").put("w", 3840).put("h", 2160)));
            asked.add(read(in));
            send(out, new JSONObject().put("t", "media_ready"));
            send(out, new JSONObject().put("t", "media_state").put("state", "playing").put("pos", 30.5).put("rate", 1));
            readAll(in, asked);
        }, failed);
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        List<String> codecs = new ArrayList<>();
        JSONObject last = move.media(l, video(), Handover.plan(oldState(), "luch", 0), null, UI, (sent, codec, at) -> {
            codecs.add(codec);
            try {
                return new JSONObject(sent.toString()).put("src", new JSONArray().put(new JSONObject()
                        .put("url", "http://phone/index.m3u8").put("mime", Convert.HLS)));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        assertEquals("playing", last.getString("state"));
        assertTrue(move.taken());
        assertEquals(Collections.singletonList("video/x-vnd.on2.vp9"), codecs);
        assertEquals(Convert.HLS, asked.get(1).getJSONArray("src").getJSONObject(0).getString("mime"));
        l.close();
    }

    @Test
    public void aRequestThatNeverReachedTheTvStopsNothing() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Link l = tv((in, out) -> read(in), failed);   // the TV goes before it answers
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        assertNull(move.media(l, video(), Handover.plan(oldState(), "luch", 0), null, UI));
        assertFalse(move.taken());
        assertEquals(Collections.singletonList(
                "say:Could not move to Bedroom TV: it did not start. Still on Living room."), did.did);
        l.close();
    }

    @Test
    public void aRefusalAfterTheTvTookTheRequestStopsTheNewOne() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<JSONObject> after = Collections.synchronizedList(new ArrayList<>());
        Link l = tv((in, out) -> {
            read(in);
            send(out, new JSONObject().put("t", "media_ready"));
            send(out, new JSONObject().put("t", "error").put("code", "media_failed").put("for", "media")
                    .put("detail", "this TV cannot decode VP9 2160p.").put("why", "cannot_decode"));
            readAll(in, after);
        }, failed);
        Wired w = new Wired();
        w.link = l;
        ShowMove move = new ShowMove("Living room", "Bedroom TV", w);
        assertNull(move.media(l, video(), Handover.plan(oldState(), "luch", 0), null, UI));
        assertFalse(move.taken());
        assertEquals(java.util.Arrays.asList("stop_new",
                "say:Could not move to Bedroom TV: this TV cannot decode VP9 2160p. Still on Living room."), w.did.did);
        l.close();
        Thread.sleep(200);
        assertTrue("the stop on the wire: " + after, stopIn(after));
    }

    /** As the mirror runs it (Sender): the new TV is told to stop only once {@link ShowMove#ready} ran. */
    @Test
    public void stopNewOnlyOnceTheRequestWasTaken() {
        Did refused = new Did();
        ShowMove before = new ShowMove("Living room", "Bedroom TV", refused);
        assertFalse(before.requestTaken());
        before.failed("busy");
        before.timeout();
        assertFalse(before.taken());
        assertEquals(Collections.singletonList("say:Could not move to Bedroom TV: busy. Still on Living room."),
                refused.did);
        Did late = new Did();
        ShowMove after = new ShowMove("Living room", "Bedroom TV", late);
        after.ready();
        assertTrue(after.requestTaken());
        after.failed("busy");
        assertFalse(after.taken());
        assertEquals(java.util.Arrays.asList("stop_new", "say:Could not move to Bedroom TV: busy. Still on Living room."),
                late.did);
        Did timedOut = new Did();
        ShowMove slow = new ShowMove("Living room", "Bedroom TV", timedOut);
        slow.ready();
        slow.timeout();
        assertEquals("stop_new", timedOut.did.get(0));
    }

    @Test
    public void anErrorStateBeforePlayingIsARefusal() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Link l = tv((in, out) -> {
            read(in);
            send(out, new JSONObject().put("t", "media_ready"));
            send(out, new JSONObject().put("t", "media_state").put("state", "error").put("detail", "Source error!"));
            Thread.sleep(200);
        }, failed);
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        assertNull(move.media(l, video(), Handover.plan(oldState(), "luch", 0), null, UI));
        assertEquals("say:Could not move to Bedroom TV: Source error. Still on Living room.", did.did.get(1));
        l.close();
    }

    @Test
    public void notPlayingInItsTimeGivesUpCountedFromReady() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Link l = tv((in, out) -> {
            read(in);
            Thread.sleep(500);   // a question on the TV: this does not count
            send(out, new JSONObject().put("t", "media_ready"));
            send(out, new JSONObject().put("t", "media_state").put("state", "loading"));
            Thread.sleep(1500);
        }, failed);
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did, 300);
        long t0 = System.nanoTime();
        assertNull(move.media(l, video(), Handover.plan(oldState(), "luch", 0), null, UI));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("counted from media_ready: " + ms, ms >= 750);
        assertEquals(java.util.Arrays.asList("stop_new",
                "say:Could not move to Bedroom TV: it did not start within 30 s. Still on Living room."), did.did);
        l.close();
    }

    @Test
    public void aLostConnectionIsARefusal() throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Link l = tv((in, out) -> {
            read(in);
            send(out, new JSONObject().put("t", "media_ready"));
        }, failed);
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        assertNull(move.media(l, video(), Handover.plan(oldState(), "luch", 0), null, UI));
        assertEquals("say:Could not move to Bedroom TV: it did not start. Still on Living room.", did.did.get(1));
        l.close();
    }

    /**
     * The mirror (Sender): the new TV accepted the start, so the move is taken as asked before the old session hands
     * its capture over; a hand-over that fails then stops the new TV.
     */
    @Test
    public void aMirrorsAcceptedStartIsTakenBeforeTheHandOver() throws Exception {
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        try {
            move.accepted(() -> {
                assertTrue("taken before the hand-over", move.requestTaken());
                throw new java.io.IOException("the old show ended meanwhile");
            });
            throw new AssertionError("the hand-over's failure goes on");
        } catch (java.io.IOException expected) {
            move.failed(null);
        }
        assertEquals("stop_new", did.did.get(0));
        assertEquals("x", new ShowMove("A", "B", new Did()).accepted(() -> "x"));
    }

    /** Sender's goodbye: stop for its own show and a move the new TV took; none for a start it refused. */
    @Test
    public void aSessionsGoodbyeStopsOnlyWhatTheTvTook() {
        assertTrue(ShowMove.stopOnEnd(null));
        ShowMove refused = new ShowMove("A", "B", new Did());
        refused.failed("busy");
        assertFalse(ShowMove.stopOnEnd(refused));
        ShowMove took = new ShowMove("A", "B", new Did());
        took.ready();
        assertTrue(ShowMove.stopOnEnd(took));
    }

    /** CastService's Stop by the person during a move: a TV that never took the request is not told to stop. */
    @Test
    public void thePersonsStopTellsOnlyATvThatTookIt() {
        assertFalse(ShowMove.stopOnStop(false, null));
        assertTrue(ShowMove.stopOnStop(true, null));
        ShowMove asked = new ShowMove("A", "B", new Did());
        assertFalse(ShowMove.stopOnStop(false, asked));
        asked.ready();
        assertTrue(ShowMove.stopOnStop(false, asked));
    }

    @Test
    public void theOldShowEndedMeanwhile() throws Exception {
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        move.oldGone();
        move.playing();
        assertEquals(Collections.singletonList("say:Moved to Bedroom TV"), did.did);
        Did did2 = new Did();
        ShowMove failing = new ShowMove("Living room", "Bedroom TV", did2);
        failing.ready();
        failing.oldGone();
        failing.failed(null);
        failing.timeout();   // once over, nothing more
        assertEquals(java.util.Arrays.asList("stop_new", "say:Could not move to Bedroom TV: it did not start."), did2.did);
    }

    @Test
    public void anAssumedStateIsNotTheTvPlaying() throws Exception {
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        Handover.Plan plan = Handover.plan(oldState(), "dlna", 0);
        move.state(new JSONObject("{\"t\":\"media_state\",\"state\":\"playing\",\"assumed\":true}"), plan);
        assertFalse(move.over());
        move.state(new JSONObject("{\"t\":\"media_state\",\"state\":\"playing\",\"pos\":3}"), plan);
        assertTrue(move.taken());
        assertEquals(java.util.Arrays.asList("stop_old", "say:Moved to Bedroom TV"), did.did);
    }

    @Test
    public void tracksWaitForAListWithATrackAndFollowAfterTheMoveToo() throws Exception {
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        Handover.Plan plan = Handover.plan(oldState(), "luch", 0);
        // a receiver lists empty tracks while it loads: none yet
        assertTrue(move.state(new JSONObject("{\"t\":\"media_state\",\"state\":\"loading\","
                + "\"tracks\":{\"audio\":[],\"sub\":[]}}"), plan).isEmpty());
        // it plays before it lists any: the move is taken, the tracks still to come
        assertTrue(move.state(new JSONObject("{\"t\":\"media_state\",\"state\":\"playing\"}"), plan).isEmpty());
        assertTrue(move.taken());
        List<JSONObject> cmds = move.state(newTracks("playing", "a0"), plan);
        assertEquals(2, cmds.size());
        assertEquals("a1", cmds.get(0).getString("id"));
        // once: the person's own choice there stays
        assertTrue(move.state(newTracks("playing", "a0"), plan).isEmpty());
    }

    @Test
    public void aMoveCancelledByTheEndOfTheShowSaysNothing() throws Exception {
        Did did = new Did();
        ShowMove move = new ShowMove("Living room", "Bedroom TV", did);
        move.cancel();
        move.failed("gone");
        move.timeout();
        assertTrue(move.over());
        assertFalse(move.taken());
        assertTrue(did.did.isEmpty());
    }

    @Test
    public void beforeAnyStateTheSentVideoIsLoadingAtItsStart() throws Exception {
        // what CastService keeps of a video sent and not heard of yet (4p): loading at its start, no time gone by
        JSONObject sent = new JSONObject().put("t", "media_state").put("state", "loading").put("pos", 110).put("rate", 2);
        Handover.Plan p = Handover.plan(sent, "luch", 50);
        assertEquals(110, p.start, 0.0001);
        assertEquals(2, p.rate, 0.0001);
        assertFalse(p.paused);
    }

    @Test
    public void theWordsInThePersonsLanguage() {
        assertEquals(java.util.Arrays.asList("done", null, "false"),
                java.util.Arrays.asList(MoveWords.parse("Moved to Bedroom TV", "Bedroom TV", "Living room")));
        assertEquals(java.util.Arrays.asList("failed", "Kitchen: no: really", "true"), java.util.Arrays.asList(
                MoveWords.parse("Could not move to A: B: Kitchen: no: really. Still on Living room.", "A: B", "Living room")));
        assertEquals(java.util.Arrays.asList("failed", MoveWords.NOT_STARTED, "false"), java.util.Arrays.asList(
                MoveWords.parse("Could not move to TV: it did not start.", "", "Living room")));
        assertEquals(java.util.Arrays.asList("failed", MoveWords.TIMEOUT, "true"), java.util.Arrays.asList(
                MoveWords.parse("Could not move to Den: it did not start within 30 s. Still on TV.", "Den", "  ")));
        assertNull(MoveWords.parse("something else", "Den", "TV"));
    }

    @Test
    public void toCastThroughOtherLinkTheTvSeeksToWhereItWas() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            byte[] d = "not really a film".getBytes(StandardCharsets.UTF_8);
            String url = srv.share(new ShareServer.Source() {
                @Override
                public long length() {
                    return d.length;
                }

                @Override
                public InputStream open(long from) {
                    return new ByteArrayInputStream(d, (int) from, d.length - (int) from);
                }
            }, "video/mp4", "Film.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            Did did = new Did();
            ShowMove move = new ShowMove("Living room", "Kitchen", did);
            Handover.Plan plan = Handover.plan(oldState(), "cast", 1);
            JSONObject media = new JSONObject().put("t", "media").put("via", "sender").put("title", "Film")
                    .put("start", plan.start)
                    .put("src", new JSONArray().put(new JSONObject().put("url", url).put("mime", "video/mp4")));
            JSONObject last = move.media(l, media, plan, null, null);
            assertEquals("playing", last.getString("state"));
            assertTrue("seeks to where the old TV was", tv.saw("SEEK 102", 2000));
            assertEquals(java.util.Arrays.asList("stop_old", "say:Moved to Kitchen"), did.did);
            l.close();
        }
    }

    /**
     * Cast keeps the speed and the tracks (4p): the speed goes with the media and is set once it plays
     * (SET_PLAYBACK_RATE), the tracks are matched by language and label among those the Chromecast lists and turned on
     * (EDIT_TRACKS_INFO), read by the show as CastService reads its states.
     */
    @Test
    public void toCastTheSpeedAndTheTracksFollow() throws Exception {
        try (FakeTvs.Cast tv = new FakeTvs.Cast(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            tv.tracks = new JSONArray("[{\"trackId\":1,\"type\":\"AUDIO\",\"language\":\"en\"},"
                    + "{\"trackId\":2,\"type\":\"AUDIO\",\"language\":\"de\",\"name\":\"Deutsch\"},"
                    + "{\"trackId\":3,\"type\":\"TEXT\",\"language\":\"fr\"},"
                    + "{\"trackId\":4,\"type\":\"TEXT\",\"language\":\"en-GB\",\"name\":\"English\"},"
                    + "{\"trackId\":5,\"type\":\"VIDEO\"}]");
            tv.active = new JSONArray("[1,5]");
            byte[] d = "not really a film".getBytes(StandardCharsets.UTF_8);
            String url = srv.share(new ShareServer.Source() {
                @Override
                public long length() {
                    return d.length;
                }

                @Override
                public InputStream open(long from) {
                    return new ByteArrayInputStream(d, (int) from, d.length - (int) from);
                }
            }, "video/mp4", "Film.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            Did did = new Did();
            ShowMove move = new ShowMove("Living room", "Kitchen", did);
            Handover.Plan plan = Handover.plan(oldState(), "cast", 0);
            assertEquals(2, plan.rate, 0.0001);
            JSONObject media = new JSONObject().put("t", "media").put("via", "sender").put("title", "Film")
                    .put("start", plan.start).put("rate", plan.rate)
                    .put("src", new JSONArray().put(new JSONObject().put("url", url).put("mime", "video/mp4")));
            JSONObject last = move.media(l, media, plan, null, null);
            assertTrue(move.taken());
            // the show reads on, as CastService's listen does: the tracks on the first state that lists one
            List<JSONObject> states = new ArrayList<>();
            states.add(last);
            long until = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < until && !tv.log.toString().contains("TRACKS")) {
                for (JSONObject c : move.state(states.remove(states.size() - 1), plan)) l.send(c);
                JSONObject m;
                do {
                    try {
                        m = l.next(300);
                    } catch (java.net.SocketTimeoutException quiet) {
                        m = null;
                    }
                } while (m != null && !"media_state".equals(m.optString("t")));
                states.add(m == null ? new JSONObject().put("t", "media_state").put("state", "playing") : m);
            }
            assertTrue(tv.log.toString(), tv.saw("RATE 2.0", 2000));
            assertTrue(tv.log.toString(), tv.saw("TRACKS [2,4,5]", 2000));
            assertEquals(2, tv.rate, 0.0001);
            l.close();
        }
    }
}
