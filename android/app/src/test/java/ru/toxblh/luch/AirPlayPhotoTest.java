// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Photos on an AirPlay 2 TV from the phone, as luchd's airplay/play.rs shows them: {@code PUT /photo} with the JPEG's
 * bytes on the paired, sealed connection, where the TV says it shows photos (feature 1). A TV without it is not
 * offered photos (mirroring a photo as a still, what luchd does then, needs the screen stream: not on the phone).
 */
public class AirPlayPhotoTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    /** A TV that shows photos: the fake's bits and feature 1. */
    private static final long PHOTOS = 1L | 1L << 1 | 1L << 9 | 1L << 38 | 1L << 46 | 1L << 48 | 1L << 49 | 1L << 51;

    @Before
    public void freshPairings() {
        AirPlayPlay.pairings = AirPlayPairings.memory();
    }

    @After
    public void noPairings() {
        AirPlayPlay.pairings = AirPlayPairings.memory();
    }

    static byte[] jpeg(int n) {
        byte[] b = new byte[1000 + n];
        for (int i = 0; i < b.length; i++) b[i] = (byte) (i * 7 + n);
        b[0] = (byte) 0xFF;
        b[1] = (byte) 0xD8;
        b[b.length - 2] = (byte) 0xFF;
        b[b.length - 1] = (byte) 0xD9;
        return b;
    }

    static ShareServer.Source source(byte[] d) {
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

    private static JSONObject photos(List<String> urls, String mime, int index) throws Exception {
        JSONArray items = new JSONArray();
        for (String u : urls) items.put(new JSONObject().put("url", u).put("mime", mime).put("name", "p.jpg"));
        return new JSONObject().put("t", "photo").put("index", index).put("items", items);
    }

    private static JSONObject until(OtherLink l, String t, long ms) throws IOException {
        long end = System.currentTimeMillis() + ms;
        List<String> seen = new ArrayList<>();
        while (System.currentTimeMillis() < end) {
            JSONObject m;
            try {
                m = l.next(200);
            } catch (SocketTimeoutException quiet) {
                continue;
            }
            seen.add(m.toString());
            if (t.equals(m.optString("t"))) return m;
        }
        throw new AssertionError("no " + t + " within " + ms + " ms; seen " + seen);
    }

    /** A TV that lets anyone play (a transient pairing) and shows photos. */
    private static FakeTvs.AirPlay2 photoTv() throws IOException {
        FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2();
        tv.flags = 0;
        tv.features = PHOTOS;
        return tv;
    }

    /** A TV at another address than this phone's, as on a network: the share server lets only it fetch. */
    static InetAddress elsewhere() throws IOException {
        return InetAddress.getByName("192.0.2.1");
    }

    @Test
    public void photosGoAsTheirJpegByPutPhotoOnTheSealedConnectionAndTurn() throws Exception {
        byte[] a = jpeg(1), b = jpeg(2);
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, elsewhere())) {
            List<String> urls = Arrays.asList(srv.share(source(a), "image/jpeg", "a.jpg", "127.0.0.1"),
                    srv.share(source(b), "image/jpeg", "b.jpg", "127.0.0.1"));
            OtherLink l = OtherLink.open(tv.tv());
            JSONObject w = l.hello(new JSONObject(), "x", null, null);
            assertTrue(w.toString(), w.getJSONArray("modes").toString().contains("\"photo\""));
            // a photo the TV shows itself: only a JPEG, so another kind is made one on the phone
            assertEquals("[\"image/jpeg\"]", w.getJSONArray("image_types").toString());
            l.request(photos(urls, "image/jpeg", 0), "photo_ready", null);
            assertEquals(0, until(l, "photo_index", 2000).getInt("index"));
            assertTrue(tv.saw("PUT /photo", 2000));
            assertTrue("sealed, as everything after the pairing", tv.photoSealed);
            assertEquals("image/jpeg", tv.photoType);
            assertTrue(tv.assetKey, tv.assetKey.matches("[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}"));
            assertEquals("Dissolve", tv.photoTransition);
            assertArrayEquals(a, tv.photos.get(0));
            String first = tv.assetKey;

            l.send(new JSONObject().put("t", "photo_index").put("index", 1));
            assertEquals(1, until(l, "photo_index", 2000).getInt("index"));
            assertEquals(2, tv.photos.size());
            assertArrayEquals(b, tv.photos.get(1));
            assertFalse("each photo its own asset", first.equals(tv.assetKey));
            // nothing of the play queue for a photo
            assertFalse(tv.log.toString(), tv.log.contains("SETUP session"));

            l.send(new JSONObject().put("t", "stop"));
            assertTrue(tv.saw("POST /stop", 2000));
            l.close();
        }
    }

    @Test
    public void aTvWithoutPhotosIsNotOfferedThem() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            tv.flags = 0;   // the fake's own bits: videos, no feature 1
            assertFalse(tv.tv().can().contains("photo"));
            OtherLink l = OtherLink.open(tv.tv());
            JSONObject w = l.hello(new JSONObject(), "x", null, null);
            assertFalse(w.toString(), w.getJSONArray("modes").toString().contains("photo"));
            try {
                l.request(photos(Arrays.asList("http://127.0.0.1:1/a.jpg"), "image/jpeg", 0), "photo_ready", null);
                fail("refused");
            } catch (Link.Failure f) {
                assertEquals("unsupported", f.code);
            }
            assertFalse(tv.log.contains("PUT /photo"));
            l.close();
        }
    }

    @Test
    public void anOldWayTvIsNotOfferedPhotosEvenWithFeatureOne() {
        java.util.Map<String, String> txt = new java.util.HashMap<>();
        txt.put("features", "0x527FFFF7,0x1E");   // XGIMI's: feature 1, no HomeKit pairing
        txt.put("deviceid", "AA:BB:CC:00:11:22");
        txt.put("model", "AppleTV3,2");
        OtherTv tv = OtherTv.airplay(txt, "Projector", "127.0.0.1", 7000);
        assertFalse(tv.can().contains("photo"));
    }

    @Test
    public void whatIsNoJpegIsNotSent() throws Exception {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0};
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(source(png), "image/png", "a.png", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            try {
                l.request(photos(Arrays.asList(url), "image/png", 0), "photo_ready", null);
                fail("refused");
            } catch (Link.Failure f) {
                assertEquals("unsupported", f.code);
            }
            assertFalse(tv.log.contains("PUT /photo"));
            l.close();
        }
    }

    @Test
    public void aPhotoTheTvRefusesIsSaid() throws Exception {
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            tv.photoAnswer = 415;
            String url = srv.share(source(jpeg(3)), "image/jpeg", "a.jpg", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            try {
                l.request(photos(Arrays.asList(url), "image/jpeg", 0), "photo_ready", null);
                fail("refused");
            } catch (Link.Failure f) {
                assertEquals("unsupported", f.code);
                assertTrue(f.getMessage(), f.getMessage().contains("photo"));
            }
            l.close();
        }
    }

    @Test
    public void aPhotoAfterAVideoEndsThePlayQueueFirst() throws Exception {
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String film = srv.share(OtherLinkTest.bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            String photo = srv.share(source(jpeg(4)), "image/jpeg", "a.jpg", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(new JSONObject().put("t", "media").put("title", "Holiday")
                    .put("src", new JSONArray().put(new JSONObject().put("url", film).put("mime", "video/mp4"))),
                    "media_ready", null);
            assertTrue(tv.saw("command insertPlayQueueItem", 2000));
            l.send(photos(Arrays.asList(photo), "image/jpeg", 0));
            assertTrue(tv.saw("PUT /photo", 3000));
            List<String> log = new ArrayList<>(tv.log);
            int stop = log.indexOf("command stop"), put = log.indexOf("PUT /photo");
            assertTrue(log.toString(), stop >= 0 && stop < put);
            int down = log.indexOf("TEARDOWN");
            assertTrue(log.toString(), down >= 0 && down < put);
            l.close();
        }
    }

    @Test
    public void aPhotoOfSomeMegabytesGoesWhole() throws Exception {
        byte[] big = jpeg(5);
        big = java.util.Arrays.copyOf(big, 3 << 20);
        for (int i = 2000; i < big.length; i++) big[i] = (byte) (i * 31 + (i >>> 11));
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, elsewhere())) {
            String url = srv.share(source(big), "image/jpeg", "big.jpg", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(Arrays.asList(url), "image/jpeg", 0), "photo_ready", null);
            assertTrue(tv.saw("PUT /photo", 3000));
            assertArrayEquals(big, tv.photos.get(0));
            l.close();
        }
    }

    @Test
    public void aPhotoTooBigIsSaidSoAndNotSent() throws Exception {
        int was = AirPlayPlay.photoMax;
        AirPlayPlay.photoMax = 1500;
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, elsewhere())) {
            String url = srv.share(source(jpeg(1000)), "image/jpeg", "a.jpg", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            try {
                l.request(photos(Arrays.asList(url), "image/jpeg", 0), "photo_ready", null);
                fail("refused");
            } catch (Link.Failure f) {
                assertEquals("unsupported", f.code);
                assertTrue(f.getMessage(), f.getMessage().contains("too big"));
            }
            assertFalse(tv.log.contains("PUT /photo"));
            l.close();
        } finally {
            AirPlayPlay.photoMax = was;
        }
    }

    @Test
    public void aLinkNotOfThisPhoneIsNotFetched() throws Exception {
        try (FakeTvs.AirPlay2 tv = photoTv()) {
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            try {
                l.request(photos(Arrays.asList("http://127.0.0.1:1/abc/0/a.jpg"), "image/jpeg", 0), "photo_ready", null);
                fail("refused");
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("not a link of this phone's"));
            }
            assertFalse(tv.log.contains("PUT /photo"));
            l.close();
        }
    }

    @Test
    public void aRefusedTurnKeepsThePhotoThatIsUp() throws Exception {
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, elsewhere())) {
            List<String> urls = Arrays.asList(srv.share(source(jpeg(1)), "image/jpeg", "a.jpg", "127.0.0.1"),
                    srv.share(source(jpeg(2)), "image/jpeg", "b.jpg", "127.0.0.1"));
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(urls, "image/jpeg", 0), "photo_ready", null);
            assertEquals(0, until(l, "photo_index", 2000).getInt("index"));
            tv.photoAnswer = 500;
            l.send(new JSONObject().put("t", "photo_index").put("index", 1));
            // the turn is refused: the phone is told the photo up is still the first
            assertEquals(0, until(l, "photo_index", 2000).getInt("index"));
            l.close();
        }
    }

    @Test
    public void aVideoAfterAPhotoSetsUpThePlayQueue() throws Exception {
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String photo = srv.share(source(jpeg(4)), "image/jpeg", "a.jpg", "127.0.0.1");
            String film = srv.share(OtherLinkTest.bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(Arrays.asList(photo), "image/jpeg", 0), "photo_ready", null);
            assertTrue(tv.saw("PUT /photo", 2000));
            l.send(new JSONObject().put("t", "media").put("title", "Holiday")
                    .put("src", new JSONArray().put(new JSONObject().put("url", film).put("mime", "video/mp4"))));
            assertTrue(tv.log.toString(), tv.saw("command insertPlayQueueItem", 3000));
            assertEquals(film, tv.contentLocation);
            l.close();
        }
    }

    @Test
    public void sealingAsItGoesMakesTheSameBlocks() throws Exception {
        byte[] secret = Hap.random(32), head = new byte[700], body = new byte[5000];
        for (int i = 0; i < body.length; i++) body[i] = (byte) i;
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        Hap.Channel.control(secret, false).sealTo(o, head, body);
        assertArrayEquals(Hap.Channel.control(secret, false).seal(Hap.concat(head, body)), o.toByteArray());
    }

    /** The phone carries the bytes: no fetch to check, so no photo_not_fetched report for a photo shown. */
    @Test
    public void aPhotoShownIsNotReportedAsNeverFetched() throws Exception {
        try (FakeTvs.AirPlay2 tv = photoTv(); ShareServer srv = new ShareServer(LOOPBACK, elsewhere())) {
            String url = srv.share(source(jpeg(1)), "image/jpeg", "a.jpg", "127.0.0.1");
            OtherLink l = OtherLink.open(tv.tv());
            List<String> problems = java.util.Collections.synchronizedList(new ArrayList<>());
            l.diag(new OtherLink.Diag() {
                @Override
                public ShareServer.Fetched fetched(String u) {
                    return srv.fetched(u);
                }

                @Override
                public void say(String line) {
                }

                @Override
                public void problem(String what, String detail) {
                    problems.add(what + ": " + detail);
                }
            }, 300);
            l.hello(new JSONObject(), "x", null, null);
            l.request(photos(Arrays.asList(url), "image/jpeg", 0), "photo_ready", null);
            assertTrue(tv.saw("PUT /photo", 2000));
            Thread.sleep(2500);   // the check's time and the watcher's polls after it
            assertTrue(problems.toString(), problems.isEmpty());
            l.close();
        }
    }
}
