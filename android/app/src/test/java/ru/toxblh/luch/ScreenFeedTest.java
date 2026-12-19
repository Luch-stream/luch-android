// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class ScreenFeedTest {
    /** A sink that keeps what it was given. */
    static final class Kept implements ScreenSink {
        final List<byte[]> units = new ArrayList<>(), configs = new ArrayList<>();
        final List<Long> times = new ArrayList<>(), soundTimes = new ArrayList<>();
        final List<Boolean> keys = new ArrayList<>();
        int soundBytes;

        @Override
        public Format open(int screenW, int screenH, Set<String> mimes, boolean sound) {
            return new Format("video/avc", screenW, screenH, 30, 1, 0);
        }

        @Override
        public void video(byte[] annexB, long captureNanos, boolean key, byte[] config) {
            units.add(annexB);
            times.add(captureNanos);
            keys.add(key);
            configs.add(config);
        }

        @Override
        public void audio(byte[] pcm, int length, long captureNanos) {
            soundBytes += length;
            soundTimes.add(captureNanos);
        }

        @Override
        public void onKeyFrameWanted(Runnable ask) {
        }

        @Override
        public void onEnded(Ended why) {
        }

        @Override
        public void close() {
        }
    }

    private static final byte[] CONFIG = {0, 0, 0, 1, 0x67, 0x42, 0, 0x1f, 0, 0, 0, 1, 0x68, (byte) 0xce};
    private static final byte[] IDR = {0, 0, 0, 1, 0x65, (byte) 0x88};
    private static final byte[] P = {0, 0, 0, 1, 0x41, (byte) 0x9a};

    @Test
    public void keyFramesCarryTheParameterSetsAndTheTimesNeverGoBack() throws Exception {
        Kept k = new Kept();
        ScreenFeed f = new ScreenFeed(k, "video/avc");
        f.encoded(CONFIG, true, false, 0);
        assertTrue("the config buffer alone is no picture", k.units.isEmpty());
        f.encoded(IDR, false, true, 1000);
        f.encoded(P, false, false, 1000);   // the same pts again
        assertEquals(2, k.units.size());
        byte[] withConfig = new byte[CONFIG.length + IDR.length];
        System.arraycopy(CONFIG, 0, withConfig, 0, CONFIG.length);
        System.arraycopy(IDR, 0, withConfig, CONFIG.length, IDR.length);
        assertArrayEquals(withConfig, k.units.get(0));
        assertArrayEquals(CONFIG, k.configs.get(0));
        assertArrayEquals(P, k.units.get(1));
        assertNull(k.configs.get(1));
        assertEquals(1_000_000L, (long) k.times.get(0));
        assertEquals(1_000_001L, (long) k.times.get(1));
        assertEquals(1, f.keys());
    }

    @Test
    public void keyFrameRequestsAreTakenOnce() {
        ScreenFeed f = new ScreenFeed(new Kept(), "video/avc");
        assertFalse(f.takeKeyRequest());
        f.wantKey();
        f.wantKey();
        assertTrue(f.takeKeyRequest());
        assertFalse(f.takeKeyRequest());
        f.newEncoder();
        assertTrue("a new encoder starts with a key frame", f.takeKeyRequest());
    }

    @Test
    public void soundIsStampedWithItsFirstSample() throws Exception {
        Kept k = new Kept();
        ScreenFeed f = new ScreenFeed(k, "video/avc");
        // 441 frames at 44.1 kHz: 10 ms
        f.sound(new byte[1764], 1764, 44100, 50_000_000L);
        assertEquals(40_000_000L, (long) k.soundTimes.get(0));
        assertEquals(1764, k.soundBytes);
        assertEquals(10_000_000L, ScreenFeed.chunkNanos(1920, 48000));
    }
}
