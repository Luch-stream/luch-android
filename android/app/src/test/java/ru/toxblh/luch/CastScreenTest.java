// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CastScreen driven as ScreenCapture drives a ScreenSink (open, the encoder's access units and PCM, close), against a
 * fake Chromecast mirroring receiver (FakeCastMirror) that decrypts and checks every frame.
 */
public class CastScreenTest {
    private final List<AutoCloseable> open = new ArrayList<>();

    @After
    public void closeAll() throws Exception {
        for (AutoCloseable c : open) c.close();
    }

    /** PCM in, the same bytes out as "encoded" frames of 5 ms with their pts: what the fake receiver checks. */
    static final class FakeSound implements CastSound.Factory {
        final Set<String> has;
        String opened;

        FakeSound(String... has) {
            this.has = new LinkedHashSet<>(Arrays.asList(has));
        }

        @Override
        public boolean has(String mime) {
            return has.contains(mime);
        }

        @Override
        public CastSound open(String mime, int rate, int channels, int bps) {
            opened = mime + " " + rate + " " + channels + " " + bps;
            return new CastSound() {
                @Override
                public List<Frame> push(byte[] pcm, int length, long ptsUs) {
                    List<Frame> out = new ArrayList<>();
                    for (int at = 0; at < length; at += 960) {
                        out.add(new Frame(Arrays.copyOfRange(pcm, at, Math.min(length, at + 960)), ptsUs + at * 1000L / 192));
                    }
                    return out;
                }

                @Override
                public void close() {
                }
            };
        }
    }

    private FakeCastMirror tv() throws Exception {
        FakeCastMirror tv = new FakeCastMirror();
        open.add(tv);
        return tv;
    }

    private CastScreen screen(FakeCastMirror tv, CastSound.Factory sound) {
        CastScreen s = new CastScreen("127.0.0.1", tv.port(), "Living room TV", sound);
        open.add(s::close);
        return s;
    }

    private static Set<String> mimes(String... m) {
        return new LinkedHashSet<>(Arrays.asList(m));
    }

    private static void waitFor(String what, long ms, Check c) throws Exception {
        long until = System.currentTimeMillis() + ms;
        while (!c.ok()) {
            if (System.currentTimeMillis() > until) fail(what);
            Thread.sleep(10);
        }
    }

    interface Check {
        boolean ok() throws Exception;
    }

    private static byte[] nal(int type, int size, int seed) {
        byte[] b = new byte[size];
        b[3] = 1;
        b[4] = (byte) type;
        for (int i = 5; i < size; i++) b[i] = (byte) (i * 31 + seed);
        return b;
    }

    /** A tablet's 3:2 screen went as 1920x1248, more than a Chromecast decodes (LUCH-EN's twin). */
    @Test
    public void thePictureIsNeverMoreThanFullHd() {
        assertEquals("[1664, 1088]", Arrays.toString(CastScreen.size(2560, 1664)));
        assertEquals("[1088, 1664]", Arrays.toString(CastScreen.size(1664, 2560)));
        assertEquals("[864, 1920]", Arrays.toString(CastScreen.size(1080, 2400)));
        assertEquals("[1920, 1072]", Arrays.toString(CastScreen.size(1920, 1080)));
        assertEquals("[1280, 720]", Arrays.toString(CastScreen.size(1280, 720)));
    }

    @Test
    public void theMirroringReceiverIsLaunchedAndOfferedAsLuchdOffersIt() throws Exception {
        FakeCastMirror tv = tv();
        CastScreen s = screen(tv, new FakeSound(CastOffer.OPUS, CastOffer.AAC));
        ScreenSink.Format f = s.open(1080, 2400, mimes("video/hevc", "video/avc"), true);
        JSONObject launch = tv.launches.get(0);
        assertEquals("0F5096E8", launch.getString("appId"));
        assertEquals("WEB", launch.getJSONArray("supportedAppTypes").getString(0));
        JSONArray st = tv.offer.getJSONObject("offer").getJSONArray("supportedStreams");
        List<String> codecs = new ArrayList<>();
        for (int i = 0; i < st.length(); i++) {
            JSONObject x = st.getJSONObject(i);
            codecs.add(x.getString("codecName"));
            assertEquals(i, x.getInt("index"));
            assertTrue("31-bit SSRCs", x.getLong("ssrc") >= 0 && x.getLong("ssrc") < 1L << 31);
            assertEquals(32, x.getString("aesKey").length());
            assertEquals(32, x.getString("aesIvMask").length());
            assertEquals(100, x.getInt("targetDelay"));
        }
        assertEquals("H.264 first, then HEVC, Opus, AAC", Arrays.asList("h264", "hevc", "opus", "aac"), codecs);
        // the phone's 1080x2400 cut to 1920 on its long side, in sixteens; then fitted inside the TV's 1280x720
        assertEquals(864, st.getJSONObject(0).getJSONArray("resolutions").getJSONObject(0).getInt("width"));
        assertEquals(1920, st.getJSONObject(0).getJSONArray("resolutions").getJSONObject(0).getInt("height"));
        assertEquals(20_000_000, st.getJSONObject(0).getLong("maxBitRate"));
        assertEquals("video/avc", f.mime);
        assertEquals(324, f.width);
        assertEquals(720, f.height);
        assertEquals(60, f.fps);
        assertEquals("capped by the ANSWER's maxBitRate", 5_000_000, f.bitrate);
        assertEquals(48_000, f.sampleRate);
    }

    @Test
    public void framesArriveEncryptedAndDecryptToWhatWasSent() throws Exception {
        FakeCastMirror tv = tv();
        tv.dropOne = true;
        CastScreen s = screen(tv, new FakeSound(CastOffer.OPUS));
        AtomicInteger keys = new AtomicInteger();
        s.onKeyFrameWanted(keys::incrementAndGet);
        s.open(1920, 1080, mimes("video/avc"), true);
        byte[] config = new byte[]{0, 0, 0, 1, 0x67, 1, 2, 3, 0, 0, 0, 1, 0x68, 4};
        byte[] idr = nal(0x65, CastRtp.MAX_PAYLOAD * 3 + 100, 1);
        long t0 = System.nanoTime();
        s.video(idr, t0, true, config);
        List<byte[]> deltas = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            byte[] d = nal(0x41, 300 + i, i);
            deltas.add(d);
            Thread.sleep(16);   // as an encoder gives them: a burst of five would be more than 81 ms in flight
            s.video(d, t0 + i * 16_666_667L, false, null);
        }
        waitFor("six frames", 3000, () -> tv.of("h264").size() == 6);
        List<FakeCastMirror.Got> got = tv.of("h264");
        byte[] first = new byte[config.length + idr.length];
        System.arraycopy(config, 0, first, 0, config.length);
        System.arraycopy(idr, 0, first, config.length, idr.length);
        assertTrue(got.get(0).key);
        assertArrayEquals("the parameter sets in front of the key frame", first, got.get(0).data);
        for (int i = 1; i <= 5; i++) {
            assertFalse(got.get(i).key);
            assertEquals(i, got.get(i).id);
            assertArrayEquals(deltas.get(i - 1), got.get(i).data);
            // 16.67 ms at 90 kHz
            int step = got.get(i).rtpTimestamp - got.get(i - 1).rtpTimestamp;
            assertTrue(step + "", step >= 1499 && step <= 1501);
        }
        // the packet lost on the way was NACKed and sent again; on a slow machine a late ACK may add a kickstart or two
        long resent = s.videoStream().counts.retransmits;
        assertTrue("resent " + resent, resent >= 1 && resent <= 3);
        assertTrue(tv.senderReports > 0);
        // a key frame that already carries its parameter sets is not given them twice
        s.video(first, t0 + 6 * 16_666_667L, true, config);
        waitFor("the seventh", 3000, () -> tv.of("h264").size() == 7);
        assertArrayEquals(first, tv.of("h264").get(6).data);
        // the TV lost a picture: the encoder is asked for a key frame (none is on its way after 500 ms)
        Thread.sleep(550);
        tv.pictureLoss();
        waitFor("a key frame asked for", 3000, () -> keys.get() >= 1);
    }

    /** Two seconds of picture (30 fps) and sound (20 ms at a time) against a receiver whose answers take {@code ms}. */
    private static int duplicatesAfterTwoSeconds(FakeCastMirror tv, CastScreen s) throws Exception {
        s.open(1920, 1080, mimes("video/avc"), true);
        byte[] config = new byte[]{0, 0, 0, 1, 0x67, 1, 2, 3, 0, 0, 0, 1, 0x68, 4};
        byte[] pcm = new byte[960 * 4];
        long t0 = System.nanoTime();
        int sent = 0;
        for (int i = 0; i < 100; i++) {
            long at = t0 + i * 20_000_000L;
            while (System.nanoTime() < at) Thread.sleep(1);
            if (i % 2 == 0 || i % 3 == 0) {
                boolean key = sent % 30 == 0;
                s.video(nal(key ? 0x65 : 0x41, key ? CastRtp.MAX_PAYLOAD * 20 : CastRtp.MAX_PAYLOAD * 3, i), at, key, config);
                sent++;
            }
            s.audio(pcm, pcm.length, at);
        }
        Thread.sleep(300);
        return tv.duplicates;
    }

    @Test
    public void framesTheReceiverAckedAreNotSentAgain() throws Exception {
        FakeCastMirror tv = tv();
        CastScreen s = screen(tv, new FakeSound(CastOffer.OPUS));
        int d = duplicatesAfterTwoSeconds(tv, s);
        assertTrue("duplicates " + d + ", kickstarts " + s.videoStream().counts.kickstarts + "/"
                + s.audioStream().counts.kickstarts + ", resent " + s.videoStream().counts.retransmits + "/"
                + s.audioStream().counts.retransmits, d <= 2);
    }

    @Test
    public void aSlowWayBackDoesNotSendAckedFramesAgain() throws Exception {
        FakeCastMirror tv = tv();
        tv.replyDelayMs = 15;
        CastScreen s = screen(tv, new FakeSound(CastOffer.OPUS));
        int d = duplicatesAfterTwoSeconds(tv, s);
        assertTrue("duplicates " + d + ", kickstarts " + s.videoStream().counts.kickstarts + "/"
                + s.audioStream().counts.kickstarts + ", resent " + s.videoStream().counts.retransmits + "/"
                + s.audioStream().counts.retransmits + ", rtt " + s.videoStream().rttUs(), d <= 10);
    }

    @Test
    public void theSoundGoesAsItsOwnStream() throws Exception {
        FakeCastMirror tv = tv();
        FakeSound sound = new FakeSound(CastOffer.OPUS, CastOffer.AAC);
        CastScreen s = screen(tv, sound);
        s.open(1920, 1080, mimes("video/avc"), true);
        assertEquals("audio/opus 48000 2 128000", sound.opened);
        byte[] pcm = new byte[960 * 4];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (byte) (i * 7);
        long t0 = System.nanoTime();
        s.audio(pcm, pcm.length, t0);
        waitFor("four sound frames", 3000, () -> tv.of("opus").size() == 4);
        List<FakeCastMirror.Got> got = tv.of("opus");
        for (int i = 0; i < 4; i++) {
            assertTrue("every sound frame is a key frame", got.get(i).key);
            assertArrayEquals(Arrays.copyOfRange(pcm, i * 960, i * 960 + 960), got.get(i).data);
            if (i > 0) assertEquals("5 ms at 48 kHz", 240, got.get(i).rtpTimestamp - got.get(i - 1).rtpTimestamp);
        }
    }

    @Test
    public void aTvWithoutOpusGetsAac() throws Exception {
        FakeCastMirror tv = tv();
        tv.takes = Arrays.asList("h264", "aac");
        FakeSound sound = new FakeSound(CastOffer.OPUS, CastOffer.AAC);
        ScreenSink.Format f = screen(tv, sound).open(1920, 1080, mimes("video/avc"), true);
        assertEquals("audio/aac 48000 2 128000", sound.opened);
        assertEquals(48_000, f.sampleRate);
        FakeCastMirror tv2 = tv();
        tv2.takes = Arrays.asList("h264");
        ScreenSink.Format g = screen(tv2, new FakeSound(CastOffer.OPUS)).open(1920, 1080, mimes("video/avc"), true);
        assertEquals("the TV took no sound: the picture goes on", 0, g.sampleRate);
        FakeCastMirror tv3 = tv();
        ScreenSink.Format h = screen(tv3, new FakeSound(CastOffer.OPUS)).open(1920, 1080, mimes("video/avc"), false);
        assertEquals(0, h.sampleRate);
        assertEquals(1, tv3.offer.getJSONObject("offer").getJSONArray("supportedStreams").length());
    }

    @Test
    public void soundAloneLaunchesTheAudioReceiverOrTheMirroringOneWhereItLacks() throws Exception {
        FakeCastMirror tv = tv();
        ScreenSink.Format f = screen(tv, new FakeSound(CastOffer.OPUS)).open(1920, 1080, mimes(), true);
        assertEquals("85CDB22F", tv.launches.get(0).getString("appId"));
        assertNull(f.mime);
        assertEquals(48_000, f.sampleRate);
        FakeCastMirror xgimi = tv();
        xgimi.noAudioApp = true;
        screen(xgimi, new FakeSound(CastOffer.OPUS)).open(1920, 1080, mimes(), true);
        assertEquals("0F5096E8", xgimi.launches.get(1).getString("appId"));
        assertEquals("0F5096E8", xgimi.app());
    }

    @Test
    public void aTvThatTakesNoneOfThePicturesIsAnError() throws Exception {
        FakeCastMirror tv = tv();
        tv.takes = Arrays.asList("vp8");
        try {
            screen(tv, CastSound.NONE).open(1920, 1080, mimes("video/avc"), false);
            fail();
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("took none of the pictures"));
        }
        waitFor("the app closed again", 3000, () -> tv.app() == null);
    }

    @Test
    public void theTvClosingTheAppEndsTheShowAndCloseStopsIt() throws Exception {
        FakeCastMirror tv = tv();
        CastScreen s = screen(tv, CastSound.NONE);
        AtomicReference<String> why = new AtomicReference<>();
        s.onEnded(why::set);
        s.open(1920, 1080, mimes("video/avc"), false);
        tv.closeOnTv();
        waitFor("told", 3000, () -> why.get() != null);
        assertEquals("screen_closed", why.get());
        s.video(new byte[]{0, 0, 0, 1, 0x65}, System.nanoTime(), true, null);   // after the end: nothing, no error

        FakeCastMirror tv2 = tv();
        CastScreen s2 = screen(tv2, CastSound.NONE);
        AtomicReference<String> why2 = new AtomicReference<>();
        s2.onEnded(why2::set);
        s2.open(1920, 1080, mimes("video/avc"), false);
        s2.close();
        s2.close();
        assertTrue(tv2.saw("STOP", 3000));
        assertNull(tv2.app());
        assertNull("the phone's own end is not told back", why2.get());
    }

    @Test
    public void stopWhileTheReceiverLaunchesClosesItAndOffersNothing() throws Exception {
        FakeCastMirror tv = tv();
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1),
                go = new java.util.concurrent.CountDownLatch(1);
        tv.before = type -> {
            if ("LAUNCH".equals(type) && held.getCount() > 0) {
                held.countDown();
                go.await(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        };
        CastScreen s = screen(tv, new FakeSound(CastOffer.OPUS));
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                s.open(1920, 1080, mimes("video/avc"), true);
            } catch (Throwable e) {
                failed.set(e);
            }
        });
        t.start();
        assertTrue(held.await(3, java.util.concurrent.TimeUnit.SECONDS));
        s.close();
        go.countDown();
        t.join(10_000);
        assertTrue("the open ends with the stop", failed.get() != null);
        assertNull("no offer after the stop", tv.offer);
        waitFor("the mirroring app closed on the TV", 3000, () -> tv.app() == null);
        waitFor("the connection closed", 3000, tv.open::isEmpty);
    }
}
