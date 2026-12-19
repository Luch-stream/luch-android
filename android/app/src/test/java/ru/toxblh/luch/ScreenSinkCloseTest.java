// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** A Stop ends the capture whatever the sink's close does: it is closed aside, waited for a while only. */
public class ScreenSinkCloseTest {
    /** A sink whose close hangs until let go, as a TV that never answers its Stop. */
    static final class HangingSink implements ScreenSink {
        final CountDownLatch closing = new CountDownLatch(1), letGo = new CountDownLatch(1);

        @Override
        public Format open(int screenW, int screenH, Set<String> mimes, boolean sound) {
            return new Format("video/avc", 1280, 720, 30, 4_000_000, 0);
        }

        @Override
        public void video(byte[] annexB, long captureNanos, boolean key, byte[] config) {
        }

        @Override
        public void audio(byte[] pcm, int length, long captureNanos) {
        }

        @Override
        public void onKeyFrameWanted(Runnable ask) {
        }

        @Override
        public void onEnded(Ended why) {
        }

        @Override
        public void close() {
            closing.countDown();
            try {
                letGo.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // let go
            }
        }
    }

    @Test
    public void aCloseThatHangsIsLeftBehindAfterItsWait() throws Exception {
        HangingSink s = new HangingSink();
        long t0 = System.nanoTime();
        ScreenSinks.Closing c = ScreenSinks.closeAside(s);
        assertTrue("closing began at once", s.closing.await(1, TimeUnit.SECONDS));
        assertFalse("not done within its wait", c.await(200));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("waited " + ms + " ms", ms < 1000);
        s.letGo.countDown();
        assertTrue("done once the TV let go", c.await(1000));
    }
}
