// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AirPlay 2's pieces on the device's own runtime (from Android 5.0): the fixed pairing transcript of luch-parity's
 * spec/airplay_pairing.json through Hap, Srp and Tlv8 (SRP-6a 3072, X25519, Ed25519, ChaCha20-Poly1305 and HKDF from
 * the bundled BouncyCastle), and a photo as AirPlayPlay sends one: read from the phone's own ShareServer (not over HTTP), then
 * {@code PUT /photo} on a sealed connection to a TV here that opens it with the device's keys. The JVM tests
 * (AirPlayTranscriptTest, AirPlayPhotoTest) do the same on the computer's Java.
 */
@RunWith(AndroidJUnit4.class)
public class AirPlayOnDeviceTest {
    static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x & 0xFF));
        return s.toString();
    }

    private static String asset(String name) throws IOException {
        try (InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open(name)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @Test
    public void thePairingTranscriptByteForByte() throws Exception {
        JSONObject spec = new JSONObject(asset("airplay_pairing.json"));
        JSONObject in = spec.getJSONObject("inputs"), tv = spec.getJSONObject("tv");
        Map<String, String> got = new HashMap<>();
        byte[] a = unhex(in.getString("srp_a"));
        got.put("setup_m1", hex(Hap.setupM1(false)));
        Hap.Setup s = new Hap.Setup(unhex(tv.getString("setup_m2")), in.getString("code").getBytes(StandardCharsets.US_ASCII), a);
        got.put("setup_m3", hex(s.m3));
        got.put("srp_key", hex(s.m4(unhex(tv.getString("setup_m4")))));
        Hap.Identity us = new Hap.Identity(in.getString("controller_id"), unhex(in.getString("controller_seed")));
        got.put("setup_m5", hex(s.m5(us)));
        Hap.Pairing p = s.m6(unhex(tv.getString("setup_m6")), us);
        got.put("tv_pairing_id", hex(p.theirId));
        got.put("tv_pairing_key", hex(p.theirKey));
        got.put("controller_public", hex(Hap.seedPublic(us.seed)));
        Hap.Verify v = new Hap.Verify(unhex(in.getString("verify_x25519")));
        got.put("verify_m1", hex(v.m1));
        byte[][] m3 = v.m3(unhex(tv.getString("verify_m2")), p);
        Hap.Verify.m4(unhex(tv.getString("verify_m4")));
        got.put("verify_m3", hex(m3[0]));
        got.put("verify_shared", hex(m3[1]));
        Hap.Channel control = Hap.Channel.control(m3[1], false);
        got.put("control_request", hex(control.seal(in.getString("rtsp_request").getBytes(StandardCharsets.US_ASCII))));
        byte[] ans = unhex(tv.getString("control_answer"));
        got.put("control_answer_opened", hex(control.open(ans, 0, ans.length)));
        byte[] ev = unhex(tv.getString("events_message"));
        got.put("events_message_opened", hex(Hap.Channel.events(m3[1], false).open(ev, 0, ev.length)));
        got.put("transient_m1", hex(Hap.setupM1(true)));
        Hap.Setup t = new Hap.Setup(unhex(tv.getString("transient_m2")), Hap.TRANSIENT_CODE, a);
        got.put("transient_m3", hex(t.m3));
        got.put("transient_secret", hex(t.m4(unhex(tv.getString("transient_m4")))));
        Hap.Setup w = new Hap.Setup(unhex(tv.getString("setup_m2")),
                in.getString("wrong_code").getBytes(StandardCharsets.US_ASCII), a);
        got.put("wrong_code_m3", hex(w.m3));
        try {
            w.m4(unhex(tv.getString("wrong_m4")));
            got.put("wrong_code_refused", "accepted");
        } catch (Hap.Refusal r) {
            got.put("wrong_code_refused", r.getMessage());
        }
        JSONArray rows = spec.getJSONArray("rows");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            assertEquals(r.getString("id"), r.getString("want"), got.get(r.getString("id")));
        }
        assertEquals(rows.length(), got.size());
    }

    @Test
    public void aFreshPairingsKeysAreTheirOwn() throws Exception {
        // the device's SecureRandom and BouncyCastle's key making: two identities and two X25519 keys differ
        Hap.Verify one = new Hap.Verify(), two = new Hap.Verify();
        assertTrue(!hex(one.m1).equals(hex(two.m1)));
        assertEquals(32, Hap.seedPublic(Hap.random(32)).length);
    }

    /** One sealed request read by the TV: its first line, headers (lower case) and body. */
    static final class Seen {
        String line;
        final Map<String, String> headers = new HashMap<>();
        byte[] body;
    }

    @Test
    public void aPhotoGoesSealedByPutPhoto() throws Exception {
        byte[] secret = Hap.random(32);
        byte[] jpeg = new byte[300_000];
        for (int i = 0; i < jpeg.length; i++) jpeg[i] = (byte) (i * 31);
        jpeg[0] = (byte) 0xFF;
        jpeg[1] = (byte) 0xD8;
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        AtomicReference<Seen> seen = new AtomicReference<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        try (ServerSocket tvSocket = new ServerSocket(0, 1, lo);
             ShareServer srv = new ShareServer(lo, InetAddress.getByName("192.0.2.1"))) {   // the TV elsewhere
            String url = srv.share(new ShareServer.Source() {
                @Override
                public long length() {
                    return jpeg.length;
                }

                @Override
                public InputStream open(long from) {
                    return new ByteArrayInputStream(jpeg, (int) from, jpeg.length - (int) from);
                }
            }, "image/jpeg", "a.jpg", "127.0.0.1");
            Thread tvThread = new Thread(() -> {
                try (Socket s = tvSocket.accept()) {
                    Hap.Channel ch = Hap.Channel.control(secret, true);
                    seen.set(readSealed(s.getInputStream(), ch));
                    OutputStream o = s.getOutputStream();
                    o.write(ch.seal(("HTTP/1.1 200 OK\r\nCSeq: " + seen.get().headers.get("cseq")
                            + "\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1)));
                    o.flush();
                } catch (Throwable e) {
                    failed.set(e);
                }
            });
            tvThread.start();
            byte[] read = ShareServer.readOwn(url, AirPlayPlay.photoMax);
            assertArrayEquals(jpeg, read);
            assertTrue(AirPlayPlay.isJpeg(read));
            AirPlayConn c = AirPlayConn.open("127.0.0.1", tvSocket.getLocalPort());
            try {
                c.seal(secret);
                AirPlayPlay.putPhoto(c, read);
            } finally {
                c.close();
            }
            tvThread.join(10000);
            if (failed.get() != null) throw new AssertionError(failed.get());
            Seen r = seen.get();
            assertTrue(r.line, r.line.startsWith("PUT /photo HTTP/1.1"));
            assertEquals("image/jpeg", r.headers.get("content-type"));
            assertTrue(r.headers.toString(), r.headers.containsKey("x-apple-assetkey"));
            assertArrayEquals(jpeg, r.body);
        }
        try {
            ShareServer.readOwn("http://127.0.0.1:1/none.jpg", AirPlayPlay.photoMax);
            fail("nothing there");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("not a link of this phone's"));
        }
    }

    /** Opens blocks until one whole request (headers and Content-Length's body) is in. */
    static Seen readSealed(InputStream raw, Hap.Channel ch) throws IOException {
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        while (true) {
            byte[] p = plain.toByteArray();
            int end = indexOf(p, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            if (end >= 0) {
                Seen s = new Seen();
                String[] lines = new String(p, 0, end, StandardCharsets.ISO_8859_1).split("\r\n");
                s.line = lines[0];
                for (int i = 1; i < lines.length; i++) {
                    int k = lines[i].indexOf(':');
                    if (k > 0) s.headers.put(lines[i].substring(0, k).trim().toLowerCase(Locale.ROOT), lines[i].substring(k + 1).trim());
                }
                int n = Integer.parseInt(s.headers.containsKey("content-length") ? s.headers.get("content-length") : "0");
                if (p.length >= end + 4 + n) {
                    s.body = java.util.Arrays.copyOfRange(p, end + 4, end + 4 + n);
                    return s;
                }
            }
            int n = raw.read(buf);
            if (n < 0) throw new IOException("closed before a whole request");
            byte[] opened = ch.open(buf, 0, n);
            plain.write(opened, 0, opened.length);
        }
    }

    static int indexOf(byte[] a, byte[] b) {
        outer:
        for (int i = 0; i + b.length <= a.length; i++) {
            for (int j = 0; j < b.length; j++) if (a[i + j] != b[j]) continue outer;
            return i;
        }
        return -1;
    }
}
