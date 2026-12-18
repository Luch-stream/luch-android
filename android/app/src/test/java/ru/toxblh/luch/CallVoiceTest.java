// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The experimental voice's transport (PROTOCOL.md 4r, call_voice) over loopback, with a fake call's sound: PCM frames
 * arrive whole both ways, sealed with the two keys; a wrong key, a stranger's address and a repeat are dropped; the
 * streams end with the call. Not here: a real call's sound (shell access) and Opus (no encoder on the JVM, and none
 * wired on the phone yet).
 */
public class CallVoiceTest {
    /** A call whose far end says the frames queued in {@link #far}, and hears what is written. */
    private static final class FakePort implements CallVoice.Port {
        final BlockingQueue<byte[]> far = new LinkedBlockingQueue<>();
        final BlockingQueue<byte[]> heard = new LinkedBlockingQueue<>();
        volatile boolean closed;
        private static final byte[] END = new byte[0];

        @Override
        public byte[] read() throws IOException {
            try {
                byte[] f = far.take();
                return f == END ? null : f;
            } catch (InterruptedException e) {
                throw new IOException("closed");
            }
        }

        @Override
        public void write(byte[] pcm, int off, int len) {
            heard.add(java.util.Arrays.copyOfRange(pcm, off, off + len));
        }

        @Override
        public void close() {
            closed = true;
        }

        void end() {
            far.add(END);
        }
    }

    private static byte[] frame(int n, int bytes) {
        byte[] f = new byte[bytes];
        for (int i = 0; i < bytes; i++) f[i] = (byte) (n * 31 + i);
        return f;
    }

    @Test
    public void onlyStreamsThatFitADatagram() {
        assertTrue(CallVoice.fits(16000, 20));
        assertTrue(CallVoice.fits(16000, 10));
        assertTrue(CallVoice.fits(48000, 10));
        assertFalse("1920 bytes: more than a shard", CallVoice.fits(48000, 20));
        assertFalse(CallVoice.fits(8000, 20));
        assertFalse(CallVoice.fits(16000, 5));
        assertEquals(640, CallVoice.frameBytes(16000, 20));
    }

    @Test
    public void aPacketIsASoundPacketOfSection4() throws Exception {
        MediaCrypt c = new MediaCrypt(new byte[16]);
        byte[] f = frame(1, 640);
        byte[] p = CallVoice.packet(c, 7, 140_000, f);
        assertEquals(24 + 640 + 16, p.length);
        assertEquals("kind 2", 2, p[0]);
        assertEquals("no flags", 0, p[1]);
        assertEquals("one data shard", 1, p[5]);
        assertEquals("the sequence", 7, p[11]);
        assertEquals("the frame's length counts the tag", 656, ((p[18] & 0xff) << 8) | (p[19] & 0xff));
        assertEquals("playout delay 0: at once", 0, p[22] | p[23]);
        byte[] copy = p.clone();
        assertEquals(640, CallVoice.open(new MediaCrypt(new byte[16]), copy, copy.length));
        assertArrayEquals(f, java.util.Arrays.copyOfRange(copy, 24, 24 + 640));
        // Another key, a changed header, a cut packet: not a frame.
        byte[] other = new byte[16];
        other[0] = 1;
        assertEquals(-1, CallVoice.open(new MediaCrypt(other), p.clone(), p.length));
        byte[] forged = p.clone();
        forged[12] ^= 1;
        assertEquals(-1, CallVoice.open(c, forged, forged.length));
        assertEquals(-1, CallVoice.open(c, p.clone(), p.length - 1));
        byte[] video = p.clone();
        video[0] = 1;
        assertEquals(-1, CallVoice.open(c, video, video.length));
    }

    @Test
    public void framesArriveWholeBothWaysAndStrangersAreDropped() throws Exception {
        InetAddress me = InetAddress.getLoopbackAddress();
        FakePort port = new FakePort();
        List<String> ended = new ArrayList<>();
        try (DatagramSocket computer = new DatagramSocket(0, me)) {
            computer.setSoTimeout(5000);
            CallVoice v = new CallVoice(me, computer.getLocalPort(), port, 16000, 20, () -> ended.add("ended"));
            int phonePort = v.start();
            try {
                // Down: the far end's voice reaches the computer, in order, each frame as it was.
                MediaCrypt down = new MediaCrypt(v.key);
                byte[] buf = new byte[1500];
                for (int n = 0; n < 5; n++) port.far.add(frame(n, 640));
                for (int n = 0; n < 5; n++) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    computer.receive(p);
                    assertEquals("frame " + n + " under the down key", 640, CallVoice.open(down, buf, p.getLength()));
                    assertArrayEquals(frame(n, 640), java.util.Arrays.copyOfRange(buf, 24, 24 + 640));
                    assertEquals("the sequence counts from 0", n, buf[11]);
                    int pts = ((buf[12] & 0xff) << 24) | ((buf[13] & 0xff) << 16) | ((buf[14] & 0xff) << 8) | (buf[15] & 0xff);
                    assertEquals("pts: 20 ms a frame", n * 20_000, pts);
                    assertEquals("not openable with the up key", -1,
                            CallVoice.open(new MediaCrypt(v.keyUp), buf.clone(), p.getLength()));
                }

                // Up: the computer's microphone reaches the call.
                MediaCrypt up = new MediaCrypt(v.keyUp);
                for (int n = 0; n < 3; n++) {
                    byte[] p = CallVoice.packet(up, n, n * 20_000L, frame(100 + n, 640));
                    computer.send(new DatagramPacket(p, p.length, me, phonePort));
                    assertArrayEquals(frame(100 + n, 640), port.heard.poll(5, TimeUnit.SECONDS));
                }
                // Sealed with the wrong key (the down one), a repeat of an old frame, and rubbish: dropped.
                byte[] wrong = CallVoice.packet(down, 3, 60_000, frame(103, 640));
                computer.send(new DatagramPacket(wrong, wrong.length, me, phonePort));
                byte[] repeat = CallVoice.packet(up, 1, 20_000, frame(101, 640));
                computer.send(new DatagramPacket(repeat, repeat.length, me, phonePort));
                computer.send(new DatagramPacket(new byte[40], 40, me, phonePort));
                // From another address than the control connection's: dropped before any work, even when well sealed.
                InetAddress other = otherLocalAddress();
                if (other != null) {
                    try (DatagramSocket stranger = new DatagramSocket(0, other)) {
                        byte[] p = CallVoice.packet(up, 3, 60_000, frame(666, 640));
                        stranger.send(new DatagramPacket(p, p.length, me, phonePort));
                    } catch (IOException noRoute) {
                        other = null;
                    }
                }
                byte[] good = CallVoice.packet(up, 4, 80_000, frame(104, 640));
                computer.send(new DatagramPacket(good, good.length, me, phonePort));
                assertArrayEquals("the next good frame is the next one heard", frame(104, 640),
                        port.heard.poll(5, TimeUnit.SECONDS));
                assertNull(port.heard.poll(200, TimeUnit.MILLISECONDS));
                assertEquals(other == null ? 3 : 4, v.dropped);
                assertEquals(4, v.played);

                // The call's sound ends: the streams end with it, once.
                port.end();
                long until = System.currentTimeMillis() + 5000;
                while (ended.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(10);
                assertEquals(1, ended.size());
                assertFalse(v.running());
                assertTrue(port.closed);
            } finally {
                v.stop();
            }
        }
    }

    /** A second address of this machine (127.0.0.2 answers on Linux; not everywhere), to play the stranger from. */
    private static InetAddress otherLocalAddress() {
        try {
            InetAddress a = InetAddress.getByName("127.0.0.2");
            try (DatagramSocket s = new DatagramSocket(0, a)) {
                return a;
            }
        } catch (IOException e) {
            return null;
        }
    }

    /** Through the hub: start answers ready with the port and both keys, the call's end stops the streams. */
    @Test
    public void theHubStartsItForACallAndEndsItWithTheCall() throws Exception {
        CallsFakes.Rig r = new CallsFakes.Rig().on("aa11");
        r.consent.setVoice(true);
        r.voiceUnavailable = null;
        FakePort port = new FakePort();
        r.port = port;
        CallsFakes.Computer pc = new CallsFakes.Computer();
        r.hub.joined(pc, "aa11", true, pc);
        r.hub.phone(CallTracker.Phone.OFFHOOK);
        JSONObject start = new JSONObject("{\"t\":\"call_voice\",\"do\":\"start\",\"id\":\"1\",\"port\":50210,"
                + "\"audio\":{\"codec\":\"audio/pcm\",\"rate\":16000,\"channels\":1,\"frame_ms\":20}}");
        assertEquals(java.util.Collections.emptyList(), ProtocolSchema.errors("call_voice", start.toString()));
        JSONObject ready = r.hub.voice(pc, "aa11", true, InetAddress.getLoopbackAddress(), start);
        assertEquals(ready.toString(), "ready", ready.optString("state"));
        assertEquals(java.util.Collections.emptyList(), ProtocolSchema.errors("call_voice", ready.toString()));
        CallVoice v = r.hub.voiceSession();
        assertNotNull(v);
        assertEquals(CallsWire.base64(v.key), ready.getString("key"));
        assertFalse("two keys: each stream counts from 0", ready.getString("key").equals(ready.getString("key_up")));
        // Another computer meanwhile: busy.
        r.on("bb22");
        CallsFakes.Computer other = new CallsFakes.Computer();
        r.hub.joined(other, "bb22", true, other);
        assertEquals("busy", r.hub.voice(other, "bb22", true, InetAddress.getLoopbackAddress(), start).getString("code"));
        // The call ends: the streams stop and their computer is told why.
        r.hub.phone(CallTracker.Phone.IDLE);
        assertFalse(v.running());
        assertNull(r.hub.voiceSession());
        assertTrue(CallsFakes.same(pc.last(), CallsFakes.example("call_voice", "stopped")));
        assertTrue(port.closed);
    }
}
