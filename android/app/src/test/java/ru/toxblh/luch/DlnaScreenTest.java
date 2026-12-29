// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The DLNA live screen: luchd's live_ts.rs tests, then a whole show against a fake renderer fetching the link. */
public class DlnaScreenTest {
    private static final byte[] ADTS = {(byte) 0xff, (byte) 0xf1, 0x4c, (byte) 0x80, 0x00, (byte) 0xff, (byte) 0xfc};
    private final int[] asked = {0};

    private DlnaLive live(boolean aac) {
        return new DlnaLive(aac, () -> asked[0]++);
    }

    private static void pic(DlnaLive l, boolean key, long us) {
        byte[] au = MpegTsTest.au(key, 400);
        l.picture(au, 0, au.length, key, us);
    }

    private static byte[] drain(DlnaLive.Client c) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b;
        while ((b = c.queue.poll()) != null) o.write(b, 0, b.length);
        return o.toByteArray();
    }

    private static int pid(byte[] b, int packet) {
        return ((b[packet * 188 + 1] & 0x1f) << 8) | (b[packet * 188 + 2] & 0xff);
    }

    private static TsCheck check(byte[] b) {
        TsCheck t = new TsCheck();
        t.ts(b, 0, b.length);
        t.finish();
        return t;
    }

    @Test
    public void anAdtsHeaderIsLuchdsForAnEmptyFrame() {
        assertArrayEquals(ADTS, DlnaLive.adtsHeader(0));
        byte[] h = DlnaLive.adtsHeader(371);
        assertEquals(378, ((h[3] & 3) << 11) | ((h[4] & 0xff) << 3) | ((h[5] & 0xff) >> 5));
    }

    @Test
    public void aConnectionStartsAtTablesAndAKeyFrame() {
        DlnaLive l = live(true);
        pic(l, true, 5_000_000);
        pic(l, false, 5_033_333);
        DlnaLive.Client c = l.join();
        assertEquals("a key frame is asked for", 1, asked[0]);
        pic(l, false, 5_066_666);
        l.adts(ADTS, 0, 7, 5_050_000);
        assertEquals("nothing before the key frame", 0, drain(c).length);
        pic(l, true, 5_100_000);
        l.adts(ADTS, 0, 7, 5_090_000);
        pic(l, false, 5_133_333);
        byte[] got = drain(c);
        assertEquals(MpegTs.PAT_PID, pid(got, 0));
        assertEquals(MpegTs.PMT_PID, pid(got, 1));
        assertEquals(MpegTs.PCR_PID, pid(got, 2));
        assertArrayEquals(new byte[] {0x47, 0x40, 0x00}, new byte[] {got[0], got[1], got[2]});
        TsCheck t = check(got);
        assertTrue(t.video.size() >= 1);
        List<Integer> first = t.video.get(0).nals();
        assertTrue(first.toString(), first.contains(7) && first.contains(8) && first.contains(5));
        assertEquals(1, t.audio.size());
        StringBuilder pmtHex = new StringBuilder();
        for (int i = 188; i < 376; i++) pmtHex.append(String.format("%02x", got[i]));
        String pmt = pmtHex.toString();
        assertTrue(pmt, pmt.contains("1bf011") && pmt.contains("0ff100"));
    }

    @Test
    public void ptsFollowTheCaptureAndThePcrNeverGoesBack() {
        DlnaLive l = live(true);
        DlnaLive.Client c = l.join();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (int n = 0; n < 30; n++) {
            long at = 7_000_000 + n * 33_333L;
            pic(l, n == 0, at);
            if (n >= 2) l.adts(ADTS, 0, 7, at - 45_000);
            byte[] b = drain(c);
            all.write(b, 0, b.length);
        }
        TsCheck t = check(all.toByteArray());
        for (int i = 1; i < t.pcrs.size(); i++) assertTrue(t.pcrs.get(i) >= t.pcrs.get(i - 1));
        assertTrue(t.video.size() >= 29);
        long first = t.video.get(0).pts;
        assertEquals((DlnaLive.START_US + DlnaLive.LEAD_US) * 9 / 100, first);
        long d = t.video.get(3).pts - first;
        assertTrue("100 ms later: " + d, d >= 8_999 && d <= 9_000);
        for (TsCheck.Pes p : t.video) assertTrue(p.pts * 300 > p.pcr);
        assertTrue(t.audio.size() >= 27);
    }

    @Test
    public void aConnectionThatFallsBehindStartsAgainAtAKeyFrame() {
        DlnaLive l = live(false);
        DlnaLive.Client c = l.join();
        for (int n = 0; n < DlnaLive.QUEUE + 10; n++) pic(l, n == 0, n * 33_333L);
        assertTrue(asked[0] >= 2);
        assertTrue(l.behind.get() >= 1);
        drain(c);
        pic(l, false, 20_000_000);
        assertEquals("nothing until the key frame", 0, drain(c).length);
        pic(l, true, 20_033_333);
        byte[] got = drain(c);
        assertEquals(MpegTs.PAT_PID, pid(got, 0));
        c.gone = true;
        pic(l, false, 20_066_666);
        assertEquals(0, l.clients());
        DlnaLive.Client again = l.join();
        l.end();
        assertNull(again.queue.poll());
        assertNull(l.join());
        assertTrue(l.fetched());
    }

    @Test
    public void theHeadSaysALiveStreamAndTheFailuresSayWhatTheTvDid() {
        String h = DlnaLive.head(true);
        assertTrue(h.startsWith("HTTP/1.1 200 OK\r\n"));
        assertTrue(h.contains("Content-Type: video/mp2t\r\n"));
        assertFalse(h.toLowerCase(java.util.Locale.ROOT).contains("content-length"));
        assertTrue(h.contains("Accept-Ranges: none\r\n"));
        assertTrue(h.contains("contentFeatures.dlna.org: " + DlnaLive.DLNA_LIVE + "\r\n"));
        assertTrue(h.contains("transferMode.dlna.org: Streaming\r\n"));
        assertFalse(DlnaLive.head(false).contains("contentFeatures"));
        assertEquals(DlnaLive.LIVE_UNFETCHED, DlnaLive.failure(false));
        assertEquals(DlnaLive.LIVE_FAILED, DlnaLive.failure(true));
        String didl = DlnaLive.didl("http://192.168.1.10:8080/a&b/screen.ts", "");
        assertTrue(didl.contains("<item id=\"luch-screen\""));
        assertTrue(didl.contains("<upnp:class>object.item.videoItem</upnp:class>"));
        assertTrue(didl.contains("protocolInfo=\"http-get:*:video/mp2t:" + DlnaLive.DLNA_LIVE + "\""));
        assertTrue(didl.contains("a&amp;b") && didl.contains("<dc:title>Luch</dc:title>"));
    }

    @Test
    public void sizeKeepsTheScreensShape() {
        assertArrayEquals(new int[] {1920, 1080}, DlnaScreen.size(2560, 1440));
        assertArrayEquals(new int[] {486, 1080}, DlnaScreen.size(1080, 2400));
        assertArrayEquals(new int[] {1280, 720}, DlnaScreen.size(1280, 720));
    }

    /** A renderer: takes the link, fetches it, reads the stream; then stops by itself when told. */
    static class FakeRenderer implements DlnaScreen.Control {
        volatile String url, didl, state = "STOPPED";
        final ByteArrayOutputStream got = new ByteArrayOutputStream();
        volatile String head;
        volatile boolean stopped;

        @Override
        public void show(String url, String didl) {
            this.url = url;
            this.didl = didl;
            state = "TRANSITIONING";
            Thread t = new Thread(() -> {
                try {
                    URL u = new URL(url);
                    try (Socket s = new Socket(u.getHost(), u.getPort())) {
                        OutputStream o = s.getOutputStream();
                        o.write(("GET " + u.getPath() + " HTTP/1.1\r\nHost: x\r\ngetcontentFeatures.dlna.org: 1\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                        InputStream in = s.getInputStream();
                        byte[] b = new byte[8192];
                        int n;
                        state = "PLAYING";
                        while ((n = in.read(b)) > 0) {
                            synchronized (got) {
                                got.write(b, 0, n);
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // ended
                }
            });
            t.setDaemon(true);
            t.start();
        }

        @Override
        public String state() {
            return state;
        }

        @Override
        public void stop() {
            stopped = true;
        }

        byte[] bytes() {
            synchronized (got) {
                return got.toByteArray();
            }
        }
    }

    @Test
    public void aWholeShowOnAFakeRenderer() throws Exception {
        FakeRenderer tv = new FakeRenderer();
        DlnaScreen s = new DlnaScreen(InetAddress.getLoopbackAddress(), tv, "Pixel 9", null);
        s.pollMs = 100;
        FakeCapture cap = new FakeCapture(s);
        ScreenSink.Format f = cap.open(true);
        assertEquals(30, f.fps);
        assertEquals(1080, f.height);
        assertEquals(486, f.width);
        assertEquals("no AAC encoder given: no sound", 0, f.sampleRate);
        assertEquals("high", s.avcProfile());
        assertNull("the link goes to the TV once the capture runs", tv.url);
        cap.play(40, 30);
        assertTrue(tv.url, tv.url.endsWith("/screen.ts") && tv.url.startsWith("http://127.0.0.1:"));
        assertTrue(tv.didl.contains("Pixel 9"));
        byte[] head = tv.bytes();
        String text = new String(head, 0, Math.min(400, head.length), StandardCharsets.ISO_8859_1);
        assertTrue(text, text.startsWith("HTTP/1.1 200 OK") && text.contains("contentFeatures.dlna.org"));
        int body = text.indexOf("\r\n\r\n") + 4;
        byte[] ts = java.util.Arrays.copyOfRange(head, body, head.length);
        TsCheck t = check(ts);
        assertTrue(t.errors.toString(), t.errors.isEmpty());
        assertTrue(t.video.size() > 20);
        assertEquals(java.util.Arrays.asList(9, 7, 8, 5), t.video.get(0).nals());
        assertTrue("asked for a key frame on join and every second", cap.keyAsks >= 2);
        // a wrong path is refused
        URL u = new URL(tv.url);
        try (Socket x = new Socket(u.getHost(), u.getPort())) {
            x.getOutputStream().write("GET /screen.ts HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            byte[] b = new byte[64];
            int n = x.getInputStream().read(b);
            assertTrue(new String(b, 0, n, StandardCharsets.US_ASCII).startsWith("HTTP/1.1 404"));
        }
        // the TV stops: the show ends
        tv.state = "STOPPED";
        long until = System.currentTimeMillis() + 5000;
        while (cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(DlnaScreen.TV_STOPPED, cap.ended);
        s.close();
        assertFalse("ended by the TV: not stopped again", tv.stopped);
    }

    /**
     * A TV probes the link before it answers SetAVTransportURI (luchd's fake_dlna: the first 32 KiB or 3 s, then lets
     * go): the probe must get the tables and a key frame, so the link is given only once the capture runs, as luchd's
     * live_ts does ("the TV fetches the link only once the capture runs").
     */
    @Test
    public void theTvsProbeBeforeItAnswersGetsTablesAndAKeyFrame() throws Exception {
        ByteArrayOutputStream probe = new ByteArrayOutputStream();
        String[] state = {"STOPPED"};
        DlnaScreen.Control probing = new DlnaScreen.Control() {
            @Override
            public void show(String url, String didl) throws IOException {
                URL u = new URL(url);
                try (Socket s = new Socket(u.getHost(), u.getPort())) {
                    s.setSoTimeout(3000);
                    s.getOutputStream().write(("GET " + u.getPath() + " HTTP/1.1\r\nHost: x\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    InputStream in = s.getInputStream();
                    byte[] b = new byte[8192];
                    long until = System.currentTimeMillis() + 3000;
                    while (probe.size() < 32 * 1024 && System.currentTimeMillis() < until) {
                        int n;
                        try {
                            n = in.read(b);
                        } catch (java.net.SocketTimeoutException e) {
                            break;
                        }
                        if (n < 0) break;
                        synchronized (probe) {
                            probe.write(b, 0, n);
                        }
                    }
                }
                state[0] = "PLAYING";
            }

            @Override
            public String state() {
                return state[0];
            }

            @Override
            public void stop() {
            }
        };
        DlnaScreen s = new DlnaScreen(InetAddress.getLoopbackAddress(), probing, "", null);
        FakeCapture cap = new FakeCapture(s);
        Thread opening = new Thread(() -> {
            try {
                cap.open(false);
                cap.play(90, 30);
            } catch (IOException e) {
                cap.ended = "open failed: " + e.getMessage();
            }
        });
        opening.start();
        opening.join(10_000);
        s.close();
        byte[] got;
        synchronized (probe) {
            got = probe.toByteArray();
        }
        String text = new String(got, 0, Math.min(400, got.length), StandardCharsets.ISO_8859_1);
        int body = text.indexOf("\r\n\r\n") + 4;
        assertTrue("the probe got " + got.length + " bytes", body > 3 && got.length > body + 3 * 188);
        assertEquals("PAT first", 0x47, got[body] & 0xff);
        assertEquals(0x40, got[body + 1] & 0xff);
        assertEquals(0x00, got[body + 2] & 0xff);
        TsCheck t = check(java.util.Arrays.copyOfRange(got, body, body + (got.length - body) / 188 * 188));
        assertFalse("a key frame in the probe", t.video.isEmpty());
        assertEquals(java.util.Arrays.asList(9, 7, 8, 5), t.video.get(0).nals());
    }

    @Test
    public void aTvThatRefusesTheLinkSaysSo() throws Exception {
        DlnaScreen.Control no = new DlnaScreen.Control() {
            @Override
            public void show(String url, String didl) throws IOException {
                throw new IOException("SetAVTransportURI: UPnP error 714");
            }

            @Override
            public String state() {
                return "STOPPED";
            }

            @Override
            public void stop() {
            }
        };
        // the link goes to the TV once the capture runs: its refusal ends the show, in the words of the TV's answer
        FakeCapture cap = new FakeCapture(new DlnaScreen(InetAddress.getLoopbackAddress(), no, "", null));
        cap.open(false);
        cap.play(3, 30);
        long until = System.currentTimeMillis() + 5000;
        while (cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
        assertTrue(cap.ended, cap.ended != null && cap.ended.contains(DlnaLive.LIVE_REFUSED) && cap.ended.contains("714"));
    }

    /**
     * The report of 29 December (LUCH-E6): an LG fetched the screen, showed its first picture and answered Play only
     * once it had buffered enough; the show was given up on after 5 s without that answer.
     */
    @Test
    public void aTvThatAnswersPlayLateButFetchesKeepsTheShow() throws Exception {
        java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
        boolean[] asked = {false};
        FakeRenderer lg = new FakeRenderer() {
            @Override
            public void show(String url, String didl) {
                super.show(url, didl);
                try {
                    never.await();
                } catch (InterruptedException ignored) {
                    // the test is over
                }
            }

            @Override
            public String state() {
                asked[0] = true;
                return super.state();
            }
        };
        DlnaScreen s = new DlnaScreen(InetAddress.getLoopbackAddress(), lg, "", null);
        s.fetchingMs = 200;
        s.pollMs = 100;
        FakeCapture cap = new FakeCapture(s);
        cap.open(false);
        cap.play(3, 30);
        long until = System.currentTimeMillis() + 5000;
        while (!asked[0] && cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
        assertNull(cap.ended);
        assertTrue("its state is asked while Play has no answer", asked[0]);
        s.close();
        never.countDown();
    }

    @Test
    public void aLinkNeverFetchedEndsTheShow() throws Exception {
        List<String> shown = new ArrayList<>();
        DlnaScreen.Control lazy = new DlnaScreen.Control() {
            @Override
            public void show(String url, String didl) {
                shown.add(url);
            }

            @Override
            public String state() {
                return "TRANSITIONING";
            }

            @Override
            public void stop() {
            }
        };
        DlnaScreen s = new DlnaScreen(InetAddress.getLoopbackAddress(), lazy, "", null);
        s.fetchWithinMs = 500;
        FakeCapture cap = new FakeCapture(s);
        cap.open(false);
        long until = System.currentTimeMillis() + 5000;
        while (cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(DlnaLive.LIVE_UNFETCHED, cap.ended);
        assertEquals(1, shown.size());
    }

    @Test
    public void stopWhileTheTvTakesTheLinkStopsItAfterAndFreesEverything() throws Exception {
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1),
                go = new java.util.concurrent.CountDownLatch(1);
        List<String> said = java.util.Collections.synchronizedList(new ArrayList<String>());
        String[] link = {null};
        DlnaScreen.Control slow = new DlnaScreen.Control() {
            @Override
            public void show(String url, String didl) {
                link[0] = url;
                held.countDown();
                try {
                    go.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // on
                }
                said.add("shown");
            }

            @Override
            public String state() {
                return "PLAYING";
            }

            @Override
            public void stop() {
                said.add("stop");
            }
        };
        boolean[] aacClosed = {false};
        DlnaScreen.AacMaker aac = () -> new DlnaScreen.Aac() {
            @Override
            public void push(byte[] pcm, int len, long ptsUs, Frames out) {
            }

            @Override
            public void close() {
                aacClosed[0] = true;
            }
        };
        DlnaScreen s = new DlnaScreen(InetAddress.getLoopbackAddress(), slow, "", aac);
        Throwable[] failed = {null};
        Thread t = new Thread(() -> {
            try {
                s.open(1920, 1080, null, true);
                s.video(FakeCapture.au(true, 100), 1_000_000_000L, true, FakeCapture.CONFIG);
            } catch (Throwable e) {
                failed[0] = e;
            }
        });
        t.start();
        assertTrue(held.await(3, java.util.concurrent.TimeUnit.SECONDS));
        s.close();
        go.countDown();
        t.join(5000);
        assertNull("the open itself went well", failed[0]);
        // the TV answers on a thread of its own: its stop comes right after it took the link
        long until = System.currentTimeMillis() + 3000;
        while (!(said.contains("shown") && "stop".equals(said.get(said.size() - 1)))
                && System.currentTimeMillis() < until) Thread.sleep(10);
        assertTrue(said.toString(), said.contains("shown"));
        assertEquals("the TV stopped after it took the link", "stop", said.get(said.size() - 1));
        assertTrue("the sound's encoder closed", aacClosed[0]);
        URL u = new URL(link[0]);
        try (Socket c = new Socket(u.getHost(), u.getPort())) {
            fail("the link is still served");
        } catch (IOException refused) {
            // closed
        }
    }

    /** FakeRenderer whose answers a test changes: a Stop that hangs, a TV that is gone, one that says ERROR. */
    static final class OddRenderer extends FakeRenderer {
        final java.util.concurrent.CountDownLatch stopCalled = new java.util.concurrent.CountDownLatch(1),
                letStopGo = new java.util.concurrent.CountDownLatch(1);
        volatile boolean hangOnStop, gone;
        volatile String sayState;

        @Override
        public String state() {
            if (gone) throw new java.io.UncheckedIOException(new IOException("connect timed out"));
            return sayState != null ? sayState : super.state();
        }

        @Override
        public void stop() {
            stopCalled.countDown();
            if (hangOnStop) {
                try {
                    letStopGo.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // let go
                }
            }
            super.stop();
        }
    }

    /** A DlnaScreen whose Control.state() throws IOException as the SOAP call does, from OddRenderer's flag. */
    private static DlnaScreen.Control throwing(OddRenderer r) {
        return new DlnaScreen.Control() {
            @Override
            public void show(String url, String didl) {
                r.show(url, didl);
            }

            @Override
            public String state() throws IOException {
                try {
                    return r.state();
                } catch (java.io.UncheckedIOException e) {
                    throw e.getCause();
                }
            }

            @Override
            public void stop() {
                r.stop();
            }
        };
    }

    private static void playing(FakeCapture cap, FakeRenderer tv) throws Exception {
        cap.open(false);
        cap.play(40, 30);
        long until = System.currentTimeMillis() + 5000;
        while (!"PLAYING".equals(tv.state) && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals("PLAYING", tv.state);
    }

    @Test
    public void aStopTheTvNeverAnswersStillEndsTheShowAtOnce() throws Exception {
        OddRenderer tv = new OddRenderer();
        tv.hangOnStop = true;
        DlnaScreen s = new DlnaScreen(InetAddress.getLoopbackAddress(), throwing(tv), "", null);
        FakeCapture cap = new FakeCapture(s);
        playing(cap, tv);
        URL u = new URL(tv.url);
        long t0 = System.currentTimeMillis();
        s.close();
        long took = System.currentTimeMillis() - t0;
        assertTrue("close took " + took + " ms", took < 500);
        assertTrue("the TV is still told to stop", tv.stopCalled.await(3, java.util.concurrent.TimeUnit.SECONDS));
        try (Socket c = new Socket(u.getHost(), u.getPort())) {
            fail("the link is still served");
        } catch (IOException refused) {
            // closed
        }
        tv.letStopGo.countDown();
    }

    @Test
    public void aTvThatIsGoneEndsTheShowAfterThreeFailedAsks() throws Exception {
        OddRenderer tv = new OddRenderer();
        DlnaScreen s = new DlnaScreen(InetAddress.getLoopbackAddress(), throwing(tv), "", null);
        s.pollMs = 100;
        FakeCapture cap = new FakeCapture(s);
        playing(cap, tv);
        Thread.sleep(1500);
        assertNull("answers come: on", cap.ended);
        tv.gone = true;
        long until = System.currentTimeMillis() + 8000;
        while (cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(DlnaScreen.TV_GONE, cap.ended);
        assertFalse("not told to stop: it is gone", tv.stopped);
    }

    @Test
    public void aTvThatSaysErrorEndsTheShowAsAFailureToPlay() throws Exception {
        OddRenderer tv = new OddRenderer();
        DlnaScreen s = new DlnaScreen(InetAddress.getLoopbackAddress(), throwing(tv), "", null);
        s.pollMs = 100;
        FakeCapture cap = new FakeCapture(s);
        playing(cap, tv);
        tv.sayState = "ERROR";
        long until = System.currentTimeMillis() + 8000;
        while (cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
        assertEquals(DlnaLive.LIVE_FAILED, cap.ended);
    }
}
