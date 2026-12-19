// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** The phone's screen and sound on a fake AirPlay TV, the AirPlay 2 way and the old way with FairPlay. */
public class AirPlayScreenTest {
    private static final byte[] SPS = {0x67, 0x42, (byte) 0xc0, 0x1f, (byte) 0xda, 0x01};
    private static final byte[] PPS = {0x68, (byte) 0xce, 0x3c, (byte) 0x80};

    private static byte[] idr() {
        return Hap.concat(new byte[] {0, 0, 0, 1}, SPS, new byte[] {0, 0, 0, 1}, PPS,
                new byte[] {0, 0, 0, 1, 0x65, (byte) 0x88, (byte) 0x84, 0x21});
    }

    private static final byte[] P = {0, 0, 0, 1, 0x41, (byte) 0x9a, 0x3b};

    /** Two packets' worth of little-endian stereo PCM: a ramp. */
    private static byte[] pcm() {
        byte[] b = new byte[AirPlayMirror.PAYLOAD * 2];
        for (int i = 0; i < b.length / 2; i++) {
            b[2 * i] = (byte) i;
            b[2 * i + 1] = (byte) (i >> 8);
        }
        return b;
    }

    private void showsTheScreenAndTheSound(boolean legacy) throws Exception {
        try (FakeMirrorTv tv = new FakeMirrorTv(legacy)) {
            AirPlayScreen s = new AirPlayScreen(tv.tv(), null);
            AtomicInteger keys = new AtomicInteger();
            AtomicReference<String> ended = new AtomicReference<>();
            CountDownLatch end = new CountDownLatch(1);
            s.onKeyFrameWanted(keys::incrementAndGet);
            s.onEnded(why -> {
                ended.set(why);
                end.countDown();
            });
            ScreenSink.Format f = s.open(1080, 2400, Collections.singleton("video/avc"), true);
            // a portrait phone into the TV's 1920x1080, the picture as it is
            assertEquals("video/avc", f.mime);
            assertEquals(486, f.width);
            assertEquals(1080, f.height);
            assertEquals(44100, f.sampleRate);
            assertEquals(Boolean.TRUE, tv.sessionSetup.get("isScreenMirroringSession"));
            assertEquals("NTP", tv.sessionSetup.get("timingProtocol"));
            assertEquals(100L, tv.pictureSetup.get("latencyMs"));
            assertEquals(2L, tv.soundSetup.get("ct"));
            if (legacy) {
                assertEquals(72, ((byte[]) tv.sessionSetup.get("ekey")).length);
                assertEquals(32L, tv.sessionSetup.get("et"));
                assertNull("no sound key of its own the old way", tv.shk);
                assertArrayEquals((byte[]) tv.sessionSetup.get("eiv"), (byte[]) tv.pictureSetup.get("shiv"));
            } else {
                assertEquals(32, tv.shk.length);
                assertTrue(tv.log.contains("RECORD"));
            }
            long now = System.nanoTime();
            s.video(idr(), now, true, null);
            s.video(P, now + 16_000_000L, false, null);
            assertTrue(tv.packets(3, 3000));
            assertNull(tv.openFailure);
            Object[] codec = tv.packets.get(0), first = tv.packets.get(1), second = tv.packets.get(2);
            assertEquals(1, codec[0]);
            assertArrayEquals(AirPlayMirror.avcc(SPS, PPS), (byte[]) codec[2]);
            assertEquals(0, first[0]);
            assertEquals("the IDR's flag", 0x10, ((byte[]) first[1])[5]);
            assertArrayEquals(new byte[] {0, 0, 0, 4, 0x65, (byte) 0x88, (byte) 0x84, 0x21}, (byte[]) first[2]);
            assertArrayEquals(new byte[] {0, 0, 0, 3, 0x41, (byte) 0x9a, 0x3b}, (byte[]) second[2]);
            assertTrue("the times go forward", AirPlayMirrorTest.le64(Arrays.copyOfRange((byte[]) second[1], 8, 16))
                    > AirPlayMirrorTest.le64(Arrays.copyOfRange((byte[]) first[1], 8, 16)));
            // the sound: verbatim ALAC of the big-endian samples, sealed (or CBC the old way), a sync first
            byte[] le = pcm();
            s.audio(le, le.length, System.nanoTime());
            long until = System.currentTimeMillis() + 3000;
            while (tv.soundOpen.size() < 2 && System.currentTimeMillis() < until) Thread.sleep(10);
            assertNull(tv.openFailure);
            assertEquals(2, tv.soundOpen.size());
            byte[] be = AirPlayMirror.bigEndian(le, 0, AirPlayMirror.PAYLOAD);
            byte[] alac = AirPlayMirror.alacVerbatim(be);
            byte[] got = tv.soundOpen.get(0);
            if (legacy) {
                // whole blocks were under CBC, the rest as it was
                assertArrayEquals(alac, got);
            } else {
                assertArrayEquals(alac, got);
            }
            assertEquals(0x60, tv.soundRaw.get(0)[1]);
            assertEquals(1, ((tv.soundRaw.get(0)[2] & 0xFF) << 8) | (tv.soundRaw.get(0)[3] & 0xFF));
            until = System.currentTimeMillis() + 3000;
            while (tv.syncs.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(10);
            assertEquals((byte) 0x90, tv.syncs.get(0)[0]);
            assertEquals((byte) 0xd4, tv.syncs.get(0)[1]);
            // the TV's key-frame request reaches the encoder
            tv.forceKeyFrame();
            until = System.currentTimeMillis() + 3000;
            while (keys.get() == 0 && System.currentTimeMillis() < until) Thread.sleep(10);
            assertEquals(1, keys.get());
            // a heartbeat each second, /feedback every 2 s
            until = System.currentTimeMillis() + 4000;
            boolean beat = false;
            while (!(beat && tv.feedbacks > 0) && System.currentTimeMillis() < until) {
                synchronized (tv.packets) {
                    for (Object[] p : tv.packets) beat |= (Integer) p[0] == 2;
                }
                Thread.sleep(20);
            }
            assertTrue(beat);
            assertTrue(tv.feedbacks > 0);
            // the person ends it on the TV
            tv.endOnRemote();
            assertTrue(end.await(3, TimeUnit.SECONDS));
            assertTrue(ended.get(), ended.get().contains("the TV ended the mirroring"));
            s.close();
        }
    }

    @Test
    public void anAirPlay2TvShowsTheScreenAndTheSound() throws Exception {
        showsTheScreenAndTheSound(false);
    }

    @Test
    public void aTvOfTheOldWayShowsThemWithFairPlay() throws Exception {
        showsTheScreenAndTheSound(true);
    }

    @Test
    public void stoppingEndsTheSessionWithATeardown() throws Exception {
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            AirPlayScreen s = new AirPlayScreen(tv.tv(), null);
            s.open(1920, 1080, Collections.singleton("video/avc"), false);
            assertNotNull(tv.pictureSetup);
            s.video(idr(), System.nanoTime(), true, null);
            assertTrue(tv.packets(2, 3000));
            s.close();
            s.close();   // twice is fine
            assertTrue(tv.saw("TEARDOWN", 3000));
            assertTrue("no sound without it", tv.soundRaw.isEmpty());
        }
    }

    @Test
    public void aSpeakerIsNoScreen() throws Exception {
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            tv.features &= ~(1L << 7);
            AirPlayScreen s = new AirPlayScreen(tv.tv(), null);
            try {
                s.open(1920, 1080, Collections.singleton("video/avc"), false);
                throw new AssertionError("opened");
            } catch (Link.Failure f) {
                assertTrue(f.detail, f.detail.contains("no screen mirroring"));
            }
        }
    }

    @Test
    public void aSealedFrameIsNeverDroppedWhileHeartbeatsFillTheQueue() throws Exception {
        long stall = AirPlayScreen.writeStallMs;
        AirPlayScreen.writeStallMs = 30_000;
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            tv.readHold = new CountDownLatch(1);   // the TV takes nothing for now: the writer blocks in the big frame
            AirPlayScreen s = new AirPlayScreen(tv.tv(), null);
            s.open(1920, 1080, Collections.singleton("video/avc"), false);
            Field sf = AirPlayScreen.class.getDeclaredField("sealer");
            sf.setAccessible(true);
            Field of = AirPlayScreen.class.getDeclaredField("out");
            of.setAccessible(true);
            AirPlayMirror.Sealer real = (AirPlayMirror.Sealer) sf.get(s);
            @SuppressWarnings("unchecked")
            Queue<Object> out = (Queue<Object>) of.get(s);
            AtomicInteger seals = new AtomicInteger();
            AtomicInteger armed = new AtomicInteger();
            // the ticks thread's heartbeats taking every free place in the queue right after a frame is sealed
            sf.set(s, (AirPlayMirror.Sealer) (idr, time, plain) -> {
                byte[] b = real.frame(idr, time, plain);
                seals.incrementAndGet();
                if (armed.compareAndSet(1, 2)) {
                    while (out.offer(AirPlayMirror.heartbeat())) {
                        // full now
                    }
                }
                return b;
            });
            byte[] big = new byte[16 << 20];
            Arrays.fill(big, (byte) 0x11);
            s.video(Hap.concat(idr(), big), System.nanoTime(), true, null);
            Thread.sleep(300);   // the writer is in the big frame's write
            armed.set(1);
            s.video(P, System.nanoTime() + 16_000_000L, false, null);
            tv.readHold.countDown();
            tv.readHold = null;
            long until = System.currentTimeMillis() + 5000;
            while (out.size() > 0 && System.currentTimeMillis() < until) Thread.sleep(10);
            Thread.sleep(100);
            s.video(P, System.nanoTime() + 32_000_000L, false, null);
            until = System.currentTimeMillis() + 5000;
            int got = 0;
            while (System.currentTimeMillis() < until) {
                got = 0;
                synchronized (tv.packets) {
                    for (Object[] p : tv.packets) if ((Integer) p[0] == 0) got++;
                }
                if (seals.get() >= 3 && got >= seals.get()) break;
                Thread.sleep(10);
            }
            assertNull("every frame the TV got opens: " + tv.openFailure, tv.openFailure);
            assertEquals("every sealed frame reached the TV", seals.get(), got);
            s.close();
        } finally {
            AirPlayScreen.writeStallMs = stall;
        }
    }

    @Test
    public void stopDuringThePairingLeavesNoConnectionOpen() throws Exception {
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            CountDownLatch held = new CountDownLatch(1), go = new CountDownLatch(1);
            tv.before = what -> {
                if (what.equals("POST /pair-setup") && held.getCount() > 0) {
                    held.countDown();
                    go.await(5, TimeUnit.SECONDS);
                }
            };
            AirPlayScreen s = new AirPlayScreen(tv.tv(), null);
            AtomicReference<Throwable> failed = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try {
                    s.open(1920, 1080, Collections.singleton("video/avc"), false);
                } catch (Throwable e) {
                    failed.set(e);
                }
            });
            t.start();
            assertTrue(held.await(3, TimeUnit.SECONDS));
            s.close();
            go.countDown();
            t.join(5000);
            assertNotNull("the open ends with the stop", failed.get());
            long until = System.currentTimeMillis() + 3000;
            while (!tv.open.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20);
            assertTrue("the connection made after the stop is closed too", tv.open.isEmpty());
            assertFalse("no session set up after the stop", tv.log.contains("SETUP session"));
        }
    }

    @Test
    public void theTvsReasonIsToldBeforeTheFramesAreRefused() throws Exception {
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            AirPlayScreen s = new AirPlayScreen(tv.tv(), null);
            AtomicReference<String> refused = new AtomicReference<>();
            CountDownLatch end = new CountDownLatch(1);
            s.onEnded(why -> {
                // the capture's thread at this moment: its frame must not fail before the reason is told
                try {
                    s.video(P, System.nanoTime(), false, null);
                } catch (Exception e) {
                    refused.set(e.getMessage());
                }
                end.countDown();
            });
            s.open(1920, 1080, Collections.singleton("video/avc"), false);
            s.video(idr(), System.nanoTime(), true, null);
            assertTrue(tv.packets(2, 3000));
            tv.endOnRemote();
            assertTrue(end.await(3, TimeUnit.SECONDS));
            assertNull("a frame refused before the TV's reason was told", refused.get());
            s.close();
            Thread.sleep(200);
            assertFalse("no TEARDOWN to a TV that ended it", tv.log.contains("TEARDOWN"));
        }
    }
}
