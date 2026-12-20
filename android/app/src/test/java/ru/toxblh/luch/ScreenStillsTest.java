// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** Stills over any open ScreenSink (a Miracast sink here), its key-frame requests and its pause between pictures. */
public class ScreenStillsTest {
    /** A sink that keeps what it is given. */
    static final class FakeSink implements ScreenSink {
        final List<byte[]> video = new ArrayList<>();
        final List<Boolean> keys = new ArrayList<>();
        final List<Integer> audio = new ArrayList<>();
        Runnable keyAsk;
        Ended ended;
        boolean closed;
        Format format = new Format("video/avc", 1280, 720, 30, 8_000_000, 48000);

        @Override
        public Format open(int screenW, int screenH, Set<String> mimes, boolean sound) {
            return format;
        }

        @Override
        public synchronized void video(byte[] annexB, long captureNanos, boolean key, byte[] config) {
            video.add(annexB);
            keys.add(key);
        }

        @Override
        public synchronized void audio(byte[] pcm, int length, long captureNanos) {
            audio.add(length);
        }

        @Override
        public void onKeyFrameWanted(Runnable ask) {
            keyAsk = ask;
        }

        @Override
        public void onEnded(Ended why) {
            ended = why;
        }

        @Override
        public void close() {
            closed = true;
        }

        synchronized int frames() {
            return video.size();
        }

        synchronized byte[] frame(int i) {
            return video.get(i);
        }
    }

    @After
    public void restore() {
        AirPlayStills.coder = null;
    }

    private static byte[] still(int luma) {
        return AirPlayStill.pcmIdr(AirPlayStill.I420.filled(64, 64, luma, 128, 128), 0);
    }

    @Test
    public void aPictureGoesInABurstOfTwoIdsAtTheSinksSizeAndAgainInTime() throws Exception {
        List<String> sizes = new ArrayList<>();
        AirPlayStills.coder = (jpeg, w, h) -> {
            sizes.add(w + "x" + h);
            return still(jpeg[0]);
        };
        FakeSink sink = new FakeSink();
        ScreenStills s = new ScreenStills(sink, sink.format, 3, 150);
        s.show(new byte[] {80});
        assertEquals(Arrays.asList("1280x720"), sizes);
        assertEquals(3, sink.frames());
        assertFalse("two IDRs in a row never share an id", Arrays.equals(sink.frame(0), sink.frame(1)));
        assertArrayEquals(sink.frame(0), sink.frame(2));
        assertTrue(sink.keys.get(0));
        long until = System.currentTimeMillis() + 3000;
        while (sink.frames() < 5 && System.currentTimeMillis() < until) Thread.sleep(10);
        assertTrue("kept up while nothing else goes", sink.frames() >= 5);
        // a new picture: its own IDRs, the turns go on
        s.show(new byte[] {16});
        int at = sink.frames() - 3;
        assertFalse(Arrays.equals(sink.frame(at), sink.frame(1)));
        s.close();
        int was = sink.frames();
        Thread.sleep(400);
        assertEquals("nothing after close", was, sink.frames());
        assertFalse("the sink is the owner's", sink.closed);
        try {
            s.show(new byte[] {80});
            fail("closed");
        } catch (IOException expected) {
            // closed
        }
    }

    @Test
    public void aKeyFrameRequestSendsThePictureAtOnce() throws Exception {
        AirPlayStills.coder = (jpeg, w, h) -> still(80);
        FakeSink sink = new FakeSink();
        ScreenStills s = new ScreenStills(sink, sink.format, 1, 60_000);
        s.show(new byte[] {1});
        assertEquals(1, sink.frames());
        s.keyWanted();
        long until = System.currentTimeMillis() + 3000;
        while (sink.frames() < 2 && System.currentTimeMillis() < until) Thread.sleep(10);
        assertEquals(2, sink.frames());
        s.close();
    }

    @Test
    public void withoutAnEncoderItSaysPhotosCannotGo() {
        AirPlayStills.coder = null;
        assertFalse(ScreenStills.possible());
        FakeSink sink = new FakeSink();
        try {
            new ScreenStills(sink, sink.format, 1, 1000).show(new byte[] {1});
            fail("no coder");
        } catch (IOException expected) {
            assertTrue(expected instanceof Link.Failure);
        }
    }
}
