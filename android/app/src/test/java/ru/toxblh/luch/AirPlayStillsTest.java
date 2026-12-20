// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Photos as stills over a mirroring session on a fake AirPlay TV without PUT /photo. */
public class AirPlayStillsTest {
    @After
    public void restore() {
        AirPlayStills.coder = null;
        AirPlayStills.againMs = 10_000;
    }

    private static List<byte[]> frames(FakeMirrorTv tv) {
        List<byte[]> out = new ArrayList<>();
        synchronized (tv.packets) {
            for (Object[] p : tv.packets) if ((Integer) p[0] == 0) out.add((byte[]) p[2]);
        }
        return out;
    }

    @Test
    public void aPhotoGoesAsTwoIdrsTakingTurnsAgainOnAKeyFrameRequestAndInTime() throws Exception {
        List<String> sizes = new ArrayList<>();
        AirPlayStills.coder = (jpeg, w, h) -> {
            sizes.add(w + "x" + h);
            return AirPlayStill.pcmIdr(AirPlayStill.I420.filled(64, 64, 80, 128, 128), 0);
        };
        AirPlayStills.againMs = 400;
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            OtherTv t = tv.tv();
            assertTrue("a TV that mirrors takes photos as stills", t.can().contains("photo"));
            AirPlayStills s = new AirPlayStills(t, null);
            s.show(new byte[] {(byte) 0xff, (byte) 0xd8});
            assertEquals("1920x1080", sizes.get(0));
            assertTrue(tv.packets(1 + AirPlayStills.BURST, 3000));
            assertNull(tv.openFailure);
            List<byte[]> f = frames(tv);
            assertEquals(AirPlayStills.BURST, f.size());
            assertFalse("two IDRs in a row never share an id", Arrays.equals(f.get(0), f.get(1)));
            assertTrue(Arrays.equals(f.get(0), f.get(2)));
            assertTrue("no sound for photos", tv.soundRaw.isEmpty());
            tv.forceKeyFrame();
            long until = System.currentTimeMillis() + 3000;
            while (frames(tv).size() < AirPlayStills.BURST + 2 && System.currentTimeMillis() < until) Thread.sleep(20);
            assertTrue("again on the request, and once more in time", frames(tv).size() >= AirPlayStills.BURST + 2);
            s.close();
            assertTrue(tv.saw("TEARDOWN", 3000));
        }
    }

    @Test
    public void withoutAnEncoderNoStills() throws Exception {
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            assertFalse(tv.tv().can().contains("photo"));
        }
    }

    @Test
    public void stopDuringThePairingDoesNotWaitForIt() throws Exception {
        AirPlayStills.coder = (jpeg, w, h) -> AirPlayStill.pcmIdr(AirPlayStill.I420.filled(64, 64, 80, 128, 128), 0);
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            CountDownLatch held = new CountDownLatch(1), go = new CountDownLatch(1);
            tv.before = what -> {
                if (what.equals("POST /pair-setup") && held.getCount() > 0) {
                    held.countDown();
                    go.await(10, TimeUnit.SECONDS);
                }
            };
            AirPlayStills s = new AirPlayStills(tv.tv(), null);
            AtomicReference<Throwable> failed = new AtomicReference<>();
            Thread show = new Thread(() -> {
                try {
                    s.show(new byte[] {(byte) 0xff, (byte) 0xd8});
                } catch (Throwable e) {
                    failed.set(e);
                }
            });
            show.start();
            assertTrue(held.await(3, TimeUnit.SECONDS));
            Thread stop = new Thread(s::close);
            stop.start();
            stop.join(1000);
            boolean waited = stop.isAlive();
            go.countDown();
            stop.join(5000);
            show.join(5000);
            assertFalse("Stop waited for the pairing", waited);
            assertTrue("the photo does not go after the Stop", failed.get() != null);
            long until = System.currentTimeMillis() + 3000;
            while (!tv.open.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20);
            assertTrue("nothing left open", tv.open.isEmpty());
        }
    }

    @Test
    public void aTvThatAnnouncesPhotosAndRefusesThemGetsThemAsStills() throws Exception {
        AirPlayStills.coder = (jpeg, w, h) -> AirPlayStill.pcmIdr(AirPlayStill.I420.filled(64, 64, 80, 128, 128), 0);
        byte[] jpeg = AirPlayPhotoTest.jpeg(3);
        try (FakeMirrorTv tv = new FakeMirrorTv(false);
                ShareServer srv = new ShareServer(java.net.InetAddress.getLoopbackAddress(),
                        java.net.InetAddress.getLoopbackAddress())) {
            tv.features |= 1L << OtherTv.F_PHOTO;   // feature 1, and PUT /photo answered 404 (luchd's fake does so)
            String a = srv.share(AirPlayPhotoTest.source(jpeg), "image/jpeg", "a.jpg", "127.0.0.1");
            String b = srv.share(AirPlayPhotoTest.source(jpeg), "image/jpeg", "b.jpg", "127.0.0.1");
            org.json.JSONArray items = new org.json.JSONArray()
                    .put(new org.json.JSONObject().put("url", a).put("mime", "image/jpeg").put("name", "a.jpg"))
                    .put(new org.json.JSONObject().put("url", b).put("mime", "image/jpeg").put("name", "b.jpg"));
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new org.json.JSONObject(), "x", null, null);
            l.request(new org.json.JSONObject().put("t", "photo").put("index", 0).put("items", items), "photo_ready",
                    null);
            assertTrue("refused once", tv.saw("PUT /photo", 3000));
            assertTrue("mirrored as a still", tv.packets(1 + AirPlayStills.BURST, 5000));
            int puts = java.util.Collections.frequency(new ArrayList<>(tv.log), "PUT /photo");
            l.request(new org.json.JSONObject().put("t", "photo").put("index", 1).put("items", items), "photo_ready",
                    null);
            assertEquals("the next photo is not offered by link again", puts,
                    java.util.Collections.frequency(new ArrayList<>(tv.log), "PUT /photo"));
            l.close();
        }
    }
}
