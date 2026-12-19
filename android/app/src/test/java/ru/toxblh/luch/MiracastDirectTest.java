// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;

/**
 * Miracast over Wi-Fi Direct with the radio faked on loopback: the ladder's order and codes as a phone's Android
 * answers them (both announcing ways refused, the TV as owner timing out, the phone as owner taken), then a whole
 * session with the strict fake sink connecting to our RTSP port as luchd's sinks over a group do.
 */
public class MiracastDirectTest {
    static final class Radio implements MiracastDirect.Radio {
        String[] groupAnswers = {DirectWays.TIMEOUT, DirectWays.OK, DirectWays.OK};
        int tries;
        volatile boolean up, removed;
        InetAddress peer;

        @Override public String unavailable() { return null; }
        @Override public int sdk() { return 34; }
        @Override public boolean find(long ms) { return true; }
        @Override public boolean tvOwnsAGroup() { return false; }

        @Override
        public String announce(String way, byte[] ie) {
            return way.equals(DirectWays.VENDOR_IE) ? DirectWays.DENIED : DirectWays.HIDDEN;
        }

        @Override
        public String group(DirectWays.Group how, long waitMs) {
            String out = groupAnswers[tries++];
            up = DirectWays.OK.equals(out);
            return out;
        }

        @Override public InetAddress local() { return InetAddress.getLoopbackAddress(); }
        @Override public InetAddress peer() { return peer; }
        @Override public boolean up() { return up; }

        @Override
        public void remove() {
            up = false;
            removed = true;
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    public void theLadderClimbsToAGroupAndTheTvConnects() throws Exception {
        Radio radio = new Radio();
        int port = freePort();
        try (FakeWfdSink sink = FakeWfdSink.direct(new FakeWfdSink.Profile("SEC-WDH/ME29", WfdProtoTest.SAMSUNG), port)) {
            MiracastDirect d = new MiracastDirect(new MiracastDirect.Air(radio, "Living room TV", port), MiracastMiceTest.quick());
            int[] ups = {0};
            d.onGroupUp(() -> ups[0]++);
            FakeCapture cap = new FakeCapture(d);
            ScreenSink.Format f = cap.open(true);
            assertEquals("told once the group is up (the notification then checks the phone's Wi-Fi)", 1, ups[0]);
            assertEquals(1080, f.height);
            assertEquals("vendor_ie:denied wfd_info:hidden find:ok tv_go:timeout we_go:ok", d.report());
            sink.until("Playing");
            cap.play(10, 60);
            d.close();
            sink.until("TeardownTrigger");
            assertTrue(radio.removed);
            sink.ts.finish();
            assertTrue(sink.ts.errors.toString(), sink.ts.errors.isEmpty());
            assertTrue(sink.ts.video.size() >= 9);
        }
    }

    @Test
    public void noGroupSaysSoInCodes() throws Exception {
        Radio radio = new Radio();
        radio.groupAnswers = new String[] {DirectWays.TIMEOUT, DirectWays.BUSY, DirectWays.FAILED};
        MiracastDirect d = new MiracastDirect(new MiracastDirect.Air(radio, "Living room TV", freePort()), MiracastMiceTest.quick());
        int[] ups = {0};
        d.onGroupUp(() -> ups[0]++);
        try {
            new FakeCapture(d).open(true);
            fail("no group, opened");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(MiracastDirect.NO_GROUP));
            assertTrue(e.getMessage(), e.getMessage().contains("tv_go:timeout we_go:busy auto:failed"));
        }
        assertTrue(radio.removed);
        assertEquals("no group: not told", 0, ups[0]);
    }

    @Test
    public void theGroupLostEndsTheShow() throws Exception {
        Radio radio = new Radio();
        int port = freePort();
        try (FakeWfdSink sink = FakeWfdSink.direct(new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU), port)) {
            MiracastDirect d = new MiracastDirect(new MiracastDirect.Air(radio, "Living room TV", port), MiracastMiceTest.quick());
            FakeCapture cap = new FakeCapture(d);
            cap.open(false);
            sink.until("Playing");
            radio.up = false;
            long until = System.currentTimeMillis() + 5000;
            while (cap.ended == null && System.currentTimeMillis() < until) Thread.sleep(20);
            assertEquals(MiracastDirect.GROUP_ENDED, cap.ended);
        }
    }
}
