// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;

/**
 * Whole sessions over MS-MICE against the strict fake sink on localhost, driven as ScreenCapture drives a sink
 * (FakeCapture): luchd's wfd/tests.rs sessions, the same sinks' answers.
 */
public class MiracastMiceTest {
    static WfdSession.Wish quick() {
        WfdSession.Wish w = new WfdSession.Wish();
        w.pace = false;
        w.connectWaitMs = 5000;
        return w;
    }

    private static MiracastMice source(FakeWfdSink sink, WfdSession.Wish w) {
        return new MiracastMice(sink.miceAddress(), "Living room TV", "Pixel 9", w);
    }

    @Test
    public void aSamsungOverMicePlaysAsksForAKeyFrameAndIsTornDown() throws Exception {
        FakeWfdSink.Profile p = new FakeWfdSink.Profile(WfdProtoTest.SAMSUNG_AGENT, WfdProtoTest.SAMSUNG);
        p.samsung = true;
        try (FakeWfdSink sink = FakeWfdSink.mice(p)) {
            MiracastMice m = source(sink, quick());
            FakeCapture cap = new FakeCapture(m);
            ScreenSink.Format f = cap.open(true);
            assertEquals("video/avc", f.mime);
            assertEquals(1920, f.width);
            assertEquals(1080, f.height);
            assertEquals(60, f.fps);
            assertEquals(48_000, f.sampleRate);
            assertEquals("constrained_baseline", m.avcProfile());
            assertTrue(sink.until("SourceReady").startsWith("SourceReady Pixel 9 "));
            sink.until("M4");
            assertEquals("00 00 01 10 00000100 00000000 00000000 00 0000 0000 00 none none", sink.m4.get("wfd_video_formats"));
            assertEquals(WfdProto.LPCM_48K, sink.m4.get("wfd_audio_codecs"));
            assertEquals("low", sink.m4.get("microsoft_latency_management_capability"));
            sink.until("Playing");
            cap.play(30, 60);
            sink.todo.add("idr");
            // Samsung's low latency mode at once (its agent), its Multi View asked for the full screen
            String a = sink.until("Set"), b = sink.until("Set");
            assertTrue(a + " / " + b, (a + b).contains("wfd_sec_low_latency_mode: on") && (a + b).contains("wfd_sec_view_mode: full"));
            long until = System.currentTimeMillis() + 3000;
            while (cap.keyAsks == 0 && System.currentTimeMillis() < until) Thread.sleep(20);
            assertEquals(1, cap.keyAsks);
            cap.play(10, 60);
            m.close();
            sink.until("TeardownTrigger");
            sink.until("StopProjection");
            Thread.sleep(200);
            sink.ts.finish();
            assertTrue(sink.ts.errors.toString(), sink.ts.errors.isEmpty());
            assertTrue(sink.ts.video.size() >= 38);
            assertEquals(Arrays.asList(9, 7, 8, 5), sink.ts.video.get(0).nals());
            assertTrue(sink.ts.audio.size() > 20);
            assertEquals(1, sink.ts.ssrcs.size());
            assertNull("we ended it: no ended callback", cap.ended);
        }
    }

    @Test
    public void aSinkThatTearsDownEndsTheShow() throws Exception {
        try (FakeWfdSink sink = FakeWfdSink.mice(new FakeWfdSink.Profile("LGE-WFD/1.0", WfdProtoTest.LG_C2))) {
            MiracastMice m = source(sink, quick());
            FakeCapture cap = new FakeCapture(m);
            cap.open(true);
            sink.until("Playing");
            cap.play(5, 60);
            sink.todo.add("teardown");
            long until = System.currentTimeMillis() + 5000;
            while (cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
            assertEquals(WfdSession.SINK_ENDED, cap.ended);
            sink.until("StopProjection");
            m.close();   // safe after the TV's end, and twice
            m.close();
        }
    }

    @Test
    public void anLgGetsItsR2FormatsInBaselineAndASinkGiven1080p30Is30Fps() throws Exception {
        try (FakeWfdSink sink = FakeWfdSink.mice(new FakeWfdSink.Profile("LGE-WFD/1.0", WfdProtoTest.LG_C2))) {
            MiracastMice m = source(sink, quick());
            ScreenSink.Format f = new FakeCapture(m).open(true);
            assertEquals(60, f.fps);
            sink.until("M4");
            assertEquals("00 01 01 0010 000000000100 000000000000 000000000000 00 0000 0000 00 00",
                    sink.m4.get("wfd2_video_formats"));
            m.close();
        }
        try (FakeWfdSink sink = FakeWfdSink.mice(new FakeWfdSink.Profile("XGIMI", WfdProtoTest.XGIMI_MOGO4))) {
            MiracastMice m = source(sink, quick());
            ScreenSink.Format f = new FakeCapture(m).open(true);
            assertEquals(30, f.fps);
            assertEquals(1080, f.height);
            assertEquals("no sound named: none played", 0, f.sampleRate);
            sink.until("M4");
            assertEquals(WfdProto.NO_SOUND, sink.m4.get("wfd_audio_codecs"));
            m.close();
        }
    }

    @Test
    public void aStopProjectionFromTheSinkEndsTheShow() throws Exception {
        try (FakeWfdSink sink = FakeWfdSink.mice(new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU))) {
            MiracastMice m = source(sink, quick());
            FakeCapture cap = new FakeCapture(m);
            cap.open(false);
            sink.until("Playing");
            sink.todo.add("stop_projection");
            long until = System.currentTimeMillis() + 5000;
            while (cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
            assertEquals(WfdSession.SINK_STOPPED, cap.ended);
        }
    }

    @Test
    public void anR1SinkThatRefusesR2NamesIsAskedAgain() throws Exception {
        FakeWfdSink.Profile p = new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU);
        p.refusesUnknown = true;
        try (FakeWfdSink sink = FakeWfdSink.mice(p)) {
            MiracastMice m = source(sink, quick());
            new FakeCapture(m).open(true);
            assertTrue(sink.until("M3Asked").contains("wfd2_video_formats"));
            String second = sink.until("M3Asked");
            assertTrue(second, !second.contains("wfd2_video_formats") && second.contains("wfd_display_edid"));
            sink.until("Playing");
            m.close();
        }
    }

    @Test
    public void keepAlivesCarryTheSessionAndItsTimeoutAndStopWhenRefused() throws Exception {
        FakeWfdSink.Profile p = new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU);
        p.refusesKeepalive = true;
        WfdSession.Wish w = quick();
        w.keepaliveMs = 150;
        try (FakeWfdSink sink = FakeWfdSink.mice(p)) {
            MiracastMice m = source(sink, w);
            new FakeCapture(m).open(false);
            String k = sink.until("KeepAlive");
            assertTrue(k, k.contains(";timeout=30"));
            Thread.sleep(800);
            sink.seen.clear();
            Thread.sleep(500);
            for (String s : sink.seen) assertTrue("a keep-alive after the refusal: " + s, !s.startsWith("KeepAlive"));
            m.close();
        }
    }

    @Test
    public void aSinkThatNeverConnectsIsToldInWords() throws Exception {
        FakeWfdSink.Profile p = new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU);
        p.denies = true;
        try (FakeWfdSink sink = FakeWfdSink.mice(p)) {
            try {
                new FakeCapture(source(sink, quick())).open(true);
                fail("a refused invitation opened");
            } catch (IOException e) {
                assertTrue(e.getMessage(), e.getMessage().contains(MiracastMice.REFUSED));
            }
        }
        // nothing on 7250 at all: another way may be tried
        java.net.ServerSocket free = new java.net.ServerSocket(0);
        int port = free.getLocalPort();
        free.close();
        try {
            new FakeCapture(new MiracastMice(new java.net.InetSocketAddress("127.0.0.1", port), "Living room TV", "Pixel 9",
                    quick())).open(true);
            fail("nobody there, opened");
        } catch (IOException e) {
            assertTrue(e.getMessage(), MiracastMice.worthAnotherWay(e.getMessage()));
        }
    }

    @Test
    public void theSinkPausesAndPlaysAgainFromAKeyFrame() throws Exception {
        try (FakeWfdSink sink = FakeWfdSink.mice(new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU))) {
            MiracastMice m = source(sink, quick());
            FakeCapture cap = new FakeCapture(m);
            cap.open(false);
            sink.until("Playing");
            cap.play(5, 60);
            sink.todo.add("pause");
            Thread.sleep(300);
            int before = sink.ts.rtpSeqs.size();
            cap.play(5, 60);
            Thread.sleep(100);
            assertEquals("nothing while paused", before, sink.ts.rtpSeqs.size());
            sink.todo.add("play");
            long until = System.currentTimeMillis() + 3000;
            while (cap.keyAsks == 0 && System.currentTimeMillis() < until) Thread.sleep(20);
            assertEquals(1, cap.keyAsks);
            cap.play(5, 60);
            Thread.sleep(200);
            assertTrue(sink.ts.rtpSeqs.size() > before);
            m.close();
        }
    }

    @Test
    public void aSinkThatAsksForAPinRefusesThePlainWay() throws Exception {
        FakeWfdSink.Profile p = new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU);
        p.pin = "12345678";
        try (FakeWfdSink sink = FakeWfdSink.mice(p)) {
            try {
                new FakeCapture(source(sink, quick())).open(true);
                fail("a plain SOURCE_READY to a PIN sink opened");
            } catch (IOException e) {
                assertTrue(e.getMessage(), e.getMessage().contains(MiracastMice.REFUSED));
            }
            assertEquals("RefusedPlain", sink.next());
        }
    }

    @Test
    public void thePinOpensASealedSession() throws Exception {
        for (boolean askCert : new boolean[] {false, true}) {
            FakeWfdSink.Profile p = new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU);
            p.pin = "12345678";
            p.askCert = askCert;
            try (FakeWfdSink sink = FakeWfdSink.mice(p)) {
                MiracastMice m = source(sink, quick());
                m.secure();
                assertEquals("SecureHandshake", sink.next());
                m.pin("1234 5678");
                assertEquals("PinChecked true", sink.next());
                FakeCapture cap = new FakeCapture(m);
                cap.open(true);
                assertTrue(sink.until("SourceReady").startsWith("SourceReady Pixel 9"));
                sink.until("Playing");
                cap.play(5, 60);
                m.close();
                sink.until("TeardownTrigger");
                sink.until("StopProjection");
            }
        }
    }

    @Test
    public void aWrongPinIsRefusedAndSaysSo() throws Exception {
        FakeWfdSink.Profile p = new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU);
        p.pin = "12345678";
        try (FakeWfdSink sink = FakeWfdSink.mice(p)) {
            MiracastMice m = source(sink, quick());
            m.secure();
            sink.next();
            try {
                m.pin("87654321");
                fail("a wrong PIN taken");
            } catch (IOException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("wrong PIN"));
            }
            assertEquals("PinChecked false", sink.next());
        }
    }
}
