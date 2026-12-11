// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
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

/** A TV asking a computer for its screen (PROTOCOL.md 4n), against a sender made of a keystore on loopback. */
public class ScreenAskTest {
    private static final String TV_ID = "6f1c2a9e-4b7d-4e3a-9c21-0d5e8f7a6b13";

    private static KeyStore store(String name, String pass) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = ScreenAskTest.class.getResourceAsStream(name)) {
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

    /** The sender: asks for the TV's certificate, then answers what {@code script} says, line by line. */
    private static final class Sender implements AutoCloseable {
        final SSLServerSocket server;
        final List<String> heard = new CopyOnWriteArrayList<>();
        volatile byte[] client;
        final CountDownLatch closed = new CountDownLatch(1);

        Sender(String... script) throws Exception {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(new KeyManager[]{keys("/fake-cast.p12", "fakecast")}, new TrustManager[]{new Identity.AnyCertificate()},
                    null);
            server = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0, 4, InetAddress.getLoopbackAddress());
            server.setNeedClientAuth(true);
            new Thread(() -> {
                try (SSLSocket s = (SSLSocket) server.accept()) {
                    s.startHandshake();
                    client = Identity.fingerprint((X509Certificate) s.getSession().getPeerCertificates()[0]);
                    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    String req = in.readLine();
                    if (req == null) return;
                    heard.add(req);
                    OutputStream out = s.getOutputStream();
                    for (String line : script) {
                        if (line.equals("WAIT")) {
                            // the TV withdrawing: its connection ends
                            if (in.readLine() == null) heard.add("EOF");
                            return;
                        }
                        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                } catch (Exception e) {
                    heard.add("ERR " + e);
                } finally {
                    closed.countDown();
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

    private static List<ScreenAsk.State> ask(Sender s, byte[] pin) throws Exception {
        List<ScreenAsk.State> states = new ArrayList<>();
        List<byte[]> pins = pin == null ? Collections.<byte[]>emptyList() : Arrays.asList(new byte[32], pin);
        new ScreenAsk.Run().ask(new Socket(), s.at(), keys("/fake-tv.p12", "faketv"), pins,
                ScreenAsk.request(TV_ID, "Living room TV", "luch-android/test"), states::add);
        return states;
    }

    private static List<ScreenAsk.Kind> kinds(List<ScreenAsk.State> states) {
        List<ScreenAsk.Kind> out = new ArrayList<>();
        for (ScreenAsk.State s : states) out.add(s.kind);
        return out;
    }

    @Test
    public void theRequestGoesWithTheTvsCertificateAndTheAnswersFollow() throws Exception {
        try (Sender s = new Sender("{\"t\":\"screen_answer\",\"answer\":\"asking\"}", "{\"t\":\"screen_answer\",\"answer\":\"yes\"}")) {
            List<ScreenAsk.State> states = ask(s, fp("/fake-cast.p12", "fakecast"));
            assertEquals(Arrays.asList(ScreenAsk.Kind.CONNECTING, ScreenAsk.Kind.ASKING, ScreenAsk.Kind.YES), kinds(states));
            assertFalse(states.get(2).remembered);
            assertTrue(s.closed.await(5, TimeUnit.SECONDS));
            assertTrue("the TV's own certificate", Arrays.equals(fp("/fake-tv.p12", "faketv"), s.client));
            String req = s.heard.get(0);
            assertEquals(Collections.emptyList(), ProtocolSchema.errors("screen_request", req));
            JSONObject r = new JSONObject(req);
            assertEquals(TV_ID, r.getString("id"));
            assertEquals("Living room TV", r.getString("name"));
        }
    }

    @Test
    public void aSenderThatIsNotThePairedOneIsToldNothing() throws Exception {
        try (Sender s = new Sender("{\"t\":\"screen_answer\",\"answer\":\"yes\"}")) {
            byte[] other = new byte[32];
            other[0] = 1;
            List<ScreenAsk.State> states = ask(s, other);
            assertEquals(ScreenAsk.Kind.NO, states.get(states.size() - 1).kind);
            assertEquals("not_paired", states.get(states.size() - 1).reason);
            assertTrue(s.closed.await(5, TimeUnit.SECONDS));
            assertTrue("no request was sent", s.heard.isEmpty());
        }
    }

    @Test
    public void noPinNoRequest() throws Exception {
        try (Sender s = new Sender("{\"t\":\"screen_answer\",\"answer\":\"yes\"}")) {
            List<ScreenAsk.State> states = ask(s, null);
            assertEquals("not_paired", states.get(states.size() - 1).reason);
            assertTrue(s.closed.await(5, TimeUnit.SECONDS));
            assertTrue(s.heard.isEmpty());
        }
    }

    @Test
    public void aRefusalCarriesItsReasonAndWait() throws Exception {
        try (Sender s = new Sender("{\"t\":\"screen_answer\",\"answer\":\"no\",\"reason\":\"busy\",\"retry_s\":30,\"detail\":\"Another TV is asking\"}")) {
            List<ScreenAsk.State> states = ask(s, fp("/fake-cast.p12", "fakecast"));
            ScreenAsk.State last = states.get(states.size() - 1);
            assertEquals(ScreenAsk.Kind.NO, last.kind);
            assertEquals("busy", last.reason);
            assertEquals(30, last.retryS);
            assertEquals("Another TV is asking", last.detail);
        }
    }

    @Test
    public void cancellingWhileAskedClosesTheConnectionAndSaysNothingMore() throws Exception {
        try (Sender s = new Sender("{\"t\":\"screen_answer\",\"answer\":\"asking\"}", "WAIT")) {
            ScreenAsk.Run run = new ScreenAsk.Run();
            List<ScreenAsk.State> states = new CopyOnWriteArrayList<>();
            CountDownLatch asking = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                try {
                    run.ask(new Socket(), s.at(), keys("/fake-tv.p12", "faketv"),
                            Collections.singletonList(fp("/fake-cast.p12", "fakecast")),
                            ScreenAsk.request(TV_ID, "Living room TV", null), st -> {
                                states.add(st);
                                if (st.kind == ScreenAsk.Kind.ASKING) asking.countDown();
                            });
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            t.start();
            assertTrue(asking.await(5, TimeUnit.SECONDS));
            run.cancel();
            t.join(5000);
            assertTrue(s.closed.await(5, TimeUnit.SECONDS));
            assertEquals("EOF", s.heard.get(s.heard.size() - 1));
            assertEquals(Arrays.asList(ScreenAsk.Kind.CONNECTING, ScreenAsk.Kind.ASKING), kinds(states));
        }
    }

    /**
     * Cancel is pressed on the main thread (the dialog's button): closing a TLS socket writes its close_notify, which
     * Android's StrictMode refuses there (NetworkOnMainThreadException, LUCH-6H). The socket is closed elsewhere and
     * the press returns at once, however slow the close.
     */
    @Test
    public void cancelClosesTheSocketOffTheCallingThread() throws Exception {
        CountDownLatch connecting = new CountDownLatch(1), closed = new CountDownLatch(1);
        Thread[] closedOn = new Thread[1];
        Socket slow = new Socket() {
            @Override
            public void connect(java.net.SocketAddress at, int timeout) throws java.io.IOException {
                connecting.countDown();
                try {
                    closed.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                throw new java.net.SocketException("closed");
            }

            @Override
            public synchronized void close() throws java.io.IOException {
                closedOn[0] = Thread.currentThread();
                try {
                    Thread.sleep(1000);   // a close_notify on a slow network
                } catch (InterruptedException ignored) {
                }
                super.close();
                closed.countDown();
            }
        };
        ScreenAsk.Run run = new ScreenAsk.Run();
        Thread t = new Thread(() -> {
            try {
                run.ask(slow, new InetSocketAddress("127.0.0.1", 9), keys("/fake-tv.p12", "faketv"),
                        Collections.<byte[]>emptyList(), ScreenAsk.request(TV_ID, "Living room TV", null), st -> { });
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        t.start();
        assertTrue(connecting.await(5, TimeUnit.SECONDS));
        long t0 = System.nanoTime();
        run.cancel();
        assertTrue("cancel waited for the close", System.nanoTime() - t0 < 500_000_000L);
        assertTrue(closed.await(5, TimeUnit.SECONDS));
        assertNotNull(closedOn[0]);
        assertFalse("closed on the caller's thread", closedOn[0] == Thread.currentThread());
        t.join(5000);
    }

    @Test
    public void nobodyListeningIsAFailure() throws Exception {
        java.net.ServerSocket gone = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        int port = gone.getLocalPort();
        gone.close();
        List<ScreenAsk.State> states = new ArrayList<>();
        new ScreenAsk.Run().ask(new Socket(), new InetSocketAddress("127.0.0.1", port), keys("/fake-tv.p12", "faketv"),
                Collections.<byte[]>emptyList(), ScreenAsk.request(TV_ID, "Living room TV", null), states::add);
        assertEquals(ScreenAsk.Kind.FAILED, states.get(states.size() - 1).kind);
    }

    @Test
    public void everyExampleAnswerReadsAsItSays() throws Exception {
        File dir = new File(ProtocolSchema.DIR, "examples/screen_answer");
        File[] files = dir.listFiles();
        assertNotNull(files);
        assertTrue(files.length >= 5);
        for (File f : files) {
            JSONObject v = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            ScreenAsk.State s = ScreenAsk.read(v);
            assertNotNull(f.getName(), s);
            String answer = v.getString("answer");
            assertEquals(f.getName(), answer.equals("asking") ? ScreenAsk.Kind.ASKING
                    : answer.equals("yes") ? ScreenAsk.Kind.YES : ScreenAsk.Kind.NO, s.kind);
            assertEquals(f.getName(), v.optString("reason", ""), s.reason);
            assertEquals(f.getName(), v.optBoolean("remembered", false), s.remembered);
        }
        // An older sender's unknown t: a refusal it cannot explain.
        assertEquals("unavailable", ScreenAsk.read(new JSONObject("{\"t\":\"error\",\"code\":\"unknown\",\"for\":\"screen_request\"}")).reason);
        assertNull(ScreenAsk.read(new JSONObject("{\"t\":\"pong\",\"n\":1}")));
    }

    @Test
    public void whoCanBeAsked() {
        List<String> paired = Collections.singletonList("laptop");
        assertEquals(ScreenAsk.Can.ASK, ScreenAsk.can(new Luch.Peer("laptop", "Linux Laptop", "192.168.1.20", 47804), paired));
        assertEquals(ScreenAsk.Can.PAIR_FIRST, ScreenAsk.can(new Luch.Peer("desk", "Desktop", "192.168.1.21", 47804), paired));
        assertEquals(ScreenAsk.Can.NO, ScreenAsk.can(new Luch.Peer("laptop", "Linux Laptop", "192.168.1.20"), paired));
        // A Mac whose ask port takes only report_started (6d, TXT asks=report) is not one to ask for the screen.
        assertEquals(ScreenAsk.Can.NO, ScreenAsk.can(new Luch.Peer("laptop", "Mac", "192.168.1.20", 47804,
                Luch.Peer.asksScreen("report")), paired));
        assertTrue(Luch.Peer.asksScreen(null));
        assertFalse("a change of asks alone is a change the list hears",
                new Luch.Peer("m", "Mac", "a", 47804, true).equals(new Luch.Peer("m", "Mac", "a", 47804, false)));
        assertTrue(Luch.Peer.asksScreen("report, screen"));
        // Paired twice under one id (a new key): both keys are its.
        List<Gate.Sender> senders = Arrays.asList(new Gate.Sender("0a0b", "laptop", "Linux Laptop", 0, 0),
                new Gate.Sender("0c0d", "laptop", "Linux Laptop", 0, 0));
        List<byte[]> pins = ScreenAsk.pinsOf(senders, "laptop");
        assertEquals(2, pins.size());
        assertTrue(ScreenAsk.pinned(pins, new byte[]{12, 13}));
        assertFalse(ScreenAsk.pinned(pins, new byte[]{12, 14}));
        assertTrue(ScreenAsk.pinsOf(senders, "desk").isEmpty());
        assertEquals(Arrays.asList("laptop", "laptop"), ScreenAsk.ids(senders));
        assertEquals(47804, ScreenAsk.port("47804"));
        assertEquals(0, ScreenAsk.port("70000"));
        assertEquals(0, ScreenAsk.port("-1"));
        assertEquals(0, ScreenAsk.port("x"));
        assertEquals("Pixel", ScreenAsk.name("  ", "Pixel"));
        assertEquals(200, ScreenAsk.name(new String(new char[300]).replace('\0', 'a'), "Pixel").length());
        assertEquals(Arrays.asList("TLSv1.2", "TLSv1.3"),
                Arrays.asList(ScreenAsk.tls12and13(new String[]{"TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3"})));
    }

    @Test
    public void linesAreBoundedAndALongOneIsSkipped() throws Exception {
        String big = new String(new char[70000]).replace('\0', 'x');
        java.io.InputStream in = new java.io.ByteArrayInputStream((big + "\n{\"t\":\"pong\"}\n")
                .getBytes(StandardCharsets.UTF_8));
        assertEquals("{\"t\":\"pong\"}", ScreenAsk.line(in));
        assertNull(ScreenAsk.line(in));
    }

    @Test
    public void everyAnswerHasItsWords() {
        assertEquals(R.string.ask_waiting, ScreenAsk.words(ScreenAsk.State.of(ScreenAsk.Kind.ASKING)));
        assertEquals(R.string.ask_starting, ScreenAsk.words(ScreenAsk.State.of(ScreenAsk.Kind.YES)));
        assertEquals(R.string.ask_failed, ScreenAsk.words(ScreenAsk.State.failed("refused")));
        String[] reasons = {"denied", "never", "not_paired", "busy", "timeout", "dismissed", "unavailable", "teleported"};
        int[] said = {R.string.ask_denied, R.string.ask_never, R.string.ask_not_paired, R.string.ask_busy,
                R.string.ask_timeout, R.string.ask_dismissed, R.string.ask_unavailable, R.string.ask_unavailable};
        for (int i = 0; i < reasons.length; i++) {
            assertEquals(reasons[i], said[i], ScreenAsk.words(new ScreenAsk.State(ScreenAsk.Kind.NO, reasons[i], "", -1, false)));
        }
        assertEquals(R.string.ask_busy_retry, ScreenAsk.words(new ScreenAsk.State(ScreenAsk.Kind.NO, "busy", "", 30, false)));
        assertEquals(R.string.ask_denied_retry, ScreenAsk.words(new ScreenAsk.State(ScreenAsk.Kind.NO, "denied", "", 3570, false)));
        assertTrue(Arrays.equals(new int[]{R.string.ask_seconds, 30}, ScreenAsk.wait(30)));
        assertTrue(Arrays.equals(new int[]{R.string.ask_minutes, 60}, ScreenAsk.wait(3570)));
        assertTrue(Arrays.equals(new int[]{R.string.ask_minutes, 1}, ScreenAsk.wait(60)));
    }
}
