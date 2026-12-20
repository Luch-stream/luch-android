// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/**
 * Files on a Miracast TV (a fake sink): photos and a presentation's pages as stills, a video played on the phone into
 * the stream, all through OtherLink as CastService speaks to it.
 */
public class ScreenPlayTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    @After
    public void restore() {
        AirPlayStills.coder = null;
        ScreenPlay.media = null;
        ScreenPlay.againMs = 1000;
    }

    /** A video "playing" on a hand-set clock. */
    static final class FakeRun implements ScreenPlay.Run {
        final List<String> did = new ArrayList<>();
        volatile String state = "playing";
        volatile double pos;
        boolean stopped;

        @Override
        public void play() {
            did.add("play");
            state = "playing";
        }

        @Override
        public void pause() {
            did.add("pause");
            state = "paused";
        }

        @Override
        public void seek(double s) {
            did.add("seek " + s);
            pos = s;
        }

        @Override
        public String state() {
            return state;
        }

        @Override
        public String detail() {
            return null;
        }

        @Override
        public double pos() {
            return pos;
        }

        @Override
        public double dur() {
            return 60;
        }

        @Override
        public void keyWanted() {
            did.add("key");
        }

        @Override
        public void stop() {
            stopped = true;
        }
    }

    private static OtherTv mice() {
        HashMap<String, String> txt = new HashMap<>();
        return OtherTv.mice(txt, "Den TV", "127.0.0.1", 7250);
    }

    private static JSONObject next(OtherLink l, String type) throws Exception {
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until) {
            JSONObject m = l.next(5000);
            if (type.equals(m.optString("t"))) return m;
        }
        throw new AssertionError("no " + type);
    }

    @Test
    public void aMiracastTvTakesFilesOnlyWhenThePhoneCanMakeThem() {
        assertEquals(Arrays.asList("mirror"), mice().can());
        AirPlayStills.coder = (jpeg, w, h) -> AirPlayStill.pcmIdr(AirPlayStill.I420.filled(64, 64, 80, 128, 128), 0);
        assertEquals(Arrays.asList("mirror", "photo", "doc"), mice().can());
        ScreenPlay.media = (src, mime, sink, f, start, paused) -> new FakeRun();
        assertEquals(Arrays.asList("mirror", "media", "photo", "doc"), mice().can());
        assertEquals(Arrays.asList("image/jpeg"), mice().imageTypes());
    }

    @Test
    public void photosAndPagesGoAsStillsAndTurnAndBlank() throws Exception {
        List<Integer> lumas = new ArrayList<>();
        AirPlayStills.coder = (jpeg, w, h) -> {
            lumas.add((int) jpeg[0]);
            return AirPlayStill.pcmIdr(AirPlayStill.I420.filled(64, 64, 16 + jpeg[0], 128, 128), 0);
        };
        ScreenStillsTest.FakeSink sink = new ScreenStillsTest.FakeSink();
        OtherTv tv = mice();
        try (ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            JSONArray pages = new JSONArray();
            for (int i = 0; i < 3; i++) {
                pages.put(new JSONObject().put("url", srv.share(AirPlayPhotoTest.source(new byte[] {(byte) (i + 1)}),
                        "image/jpeg", (i + 1) + ".jpg", "127.0.0.1")).put("mime", "image/jpeg").put("fitted", true));
            }
            String black = srv.share(AirPlayPhotoTest.source(new byte[] {0}), "image/jpeg", "blank.jpg", "127.0.0.1");
            OtherLink l = new OtherLink(tv, new ScreenPlay(tv, (t, ui) -> sink));
            JSONObject w = l.hello(new JSONObject(), tv.id, null, null);
            assertTrue(w.getJSONArray("modes").toString().contains("doc"));
            JSONObject ready = l.request(new JSONObject().put("t", "doc").put("url", "http://x/talk.pdf")
                    .put("page", 0).put("pages", pages).put("blank", new JSONObject().put("url", black)), "doc_ready", null);
            assertEquals(3, ready.getInt("pages"));
            assertEquals(0, next(l, "doc_page").getInt("page"));
            assertEquals(Arrays.asList(1), lumas);
            assertEquals("a burst of two", 2, sink.frames());
            l.send(new JSONObject().put("t", "doc_page").put("page", 2));
            assertEquals(2, next(l, "doc_page").getInt("page"));
            l.send(new JSONObject().put("t", "blank").put("on", true));
            assertTrue(next(l, "blank").getBoolean("on"));
            l.send(new JSONObject().put("t", "doc_page").put("page", 1));
            assertEquals(1, next(l, "doc_page").getInt("page"));
            assertFalse("a turn shows the page again", next(l, "blank").getBoolean("on"));
            assertEquals(Arrays.asList(1, 3, 0, 2), lumas);
            l.close();
        }
    }

    @Test
    public void aVideoPlaysOnThePhoneIntoTheStreamWithItsCommandsAndPosition() throws Exception {
        FakeRun run = new FakeRun();
        List<String> started = new ArrayList<>();
        ScreenPlay.media = (src, mime, s, f, start, paused) -> {
            started.add(mime + " " + f.width + "x" + f.height + " " + f.sampleRate + " Hz" + (paused ? " paused" : ""));
            return run;
        };
        ScreenStillsTest.FakeSink sink = new ScreenStillsTest.FakeSink();
        OtherTv tv = mice();
        try (ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(AirPlayPhotoTest.source(new byte[16]), "video/mp4", "film.mp4", "127.0.0.1");
            OtherLink l = new OtherLink(tv, new ScreenPlay(tv, (t, ui) -> sink));
            l.hello(new JSONObject(), tv.id, null, null);
            l.request(new JSONObject().put("t", "media").put("title", "film")
                    .put("src", new JSONArray().put(new JSONObject().put("url", url).put("mime", "video/mp4"))), "media_ready", null);
            assertEquals(Arrays.asList("video/mp4 1280x720 48000 Hz"), started);
            l.send(new JSONObject().put("t", "media_cmd").put("do", "pause"));
            l.send(new JSONObject().put("t", "media_cmd").put("do", "seek").put("pos", 12.5));
            JSONObject st;
            do {
                st = next(l, "media_state");
            } while (!"paused".equals(st.optString("state")) || st.optDouble("pos") != 12.5);
            assertEquals(60, st.getDouble("dur"), 0);
            assertTrue(run.did.containsAll(Arrays.asList("pause", "seek 12.5")));
            sink.keyAsk.run();
            assertTrue("the TV's key-frame request reaches the encoder", run.did.contains("key"));
            // the TV ends the show
            sink.ended.ended("the TV left");
            JSONObject stop = next(l, "stop");
            assertEquals("receiver", stop.getString("reason"));
            l.close();
            assertTrue(run.stopped);
        }
    }
}
