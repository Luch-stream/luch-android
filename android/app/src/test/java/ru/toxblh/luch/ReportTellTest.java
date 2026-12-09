// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;

/** A TV telling a paired computer that a report started there (PROTOCOL.md 6d), against a sender on loopback. */
public class ReportTellTest {
    private static final String TV_ID = "6f1c2a9e-4b7d-4e3a-9c21-0d5e8f7a6b13";
    private static final String REPORT = "0123456789abcdef0123456789abcdef";

    private static KeyStore store(String name, String pass) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = ReportTellTest.class.getResourceAsStream(name)) {
            ks.load(in, pass.toCharArray());
        }
        return ks;
    }

    private static KeyManager keys(String name, String pass) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store(name, pass), pass.toCharArray());
        return kmf.getKeyManagers()[0];
    }

    private static byte[] fp(String name, String pass) throws Exception {
        KeyStore ks = store(name, pass);
        return Identity.fingerprint((X509Certificate) ks.getCertificate(ks.aliases().nextElement()));
    }

    /** The sender's ask port: reads one line and closes, as 6d says. */
    private static final class Sender implements AutoCloseable {
        final SSLServerSocket server;
        final List<String> heard = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);

        Sender() throws Exception {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(new KeyManager[]{keys("/fake-cast.p12", "fakecast")},
                    new TrustManager[]{new Identity.AnyCertificate()}, null);
            server = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0, 4,
                    InetAddress.getLoopbackAddress());
            server.setNeedClientAuth(true);
            new Thread(() -> {
                try (SSLSocket s = (SSLSocket) server.accept()) {
                    s.startHandshake();
                    String line = new BufferedReader(new InputStreamReader(s.getInputStream(),
                            StandardCharsets.UTF_8)).readLine();
                    if (line != null) heard.add(line);
                } catch (Exception e) {
                    // the TV went away without a word
                } finally {
                    done.countDown();
                }
            }).start();
        }

        InetSocketAddress at() {
            return new InetSocketAddress("127.0.0.1", server.getLocalPort());
        }

        @Override
        public void close() throws Exception {
            server.close();
        }
    }

    @Test
    public void thePairedComputerHearsTheReport() throws Exception {
        try (Sender s = new Sender()) {
            JSONObject m = ReportTell.message(TV_ID, "Living room TV", REPORT, "luch-android/test");
            assertTrue(ReportTell.tell(new Socket(), s.at(), keys("/fake-tv.p12", "faketv"),
                    Arrays.asList(new byte[32], fp("/fake-cast.p12", "fakecast")), m));
            assertTrue(s.done.await(5, TimeUnit.SECONDS));
            assertEquals(Collections.singletonList(m.toString()), s.heard);
            assertEquals(Collections.emptyList(), ProtocolSchema.errors("report_started", s.heard.get(0)));
        }
    }

    @Test
    public void anotherComputerHearsNothing() throws Exception {
        try (Sender s = new Sender()) {
            assertFalse(ReportTell.tell(new Socket(), s.at(), keys("/fake-tv.p12", "faketv"),
                    Collections.singletonList(new byte[32]), ReportTell.message(TV_ID, "TV", REPORT, null)));
            assertTrue(s.done.await(5, TimeUnit.SECONDS));
            assertTrue(s.heard.isEmpty());
        }
    }

    @Test
    public void nobodyListeningIsNotReached() throws Exception {
        assertFalse(ReportTell.tell(new Socket(), new InetSocketAddress("127.0.0.1", 9), keys("/fake-tv.p12", "faketv"),
                Collections.singletonList(new byte[32]), ReportTell.message(TV_ID, "TV", REPORT, null)));
    }

    @Test
    public void theMessageIsTheSchemas() throws Exception {
        JSONObject m = ReportTell.message(TV_ID, "  ", REPORT, null);
        assertEquals("TV", m.getString("name"));
        assertEquals(Collections.emptyList(), ProtocolSchema.errors("report_started", m.toString()));
    }
}
