// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

/** The receiver's sockets over IPv6 (PROTOCOL.md 2, 4): dual-stack ports, media from the control address, links. */
public class SenderPathTest {
    private static final InetAddress V4 = loop(new byte[] {127, 0, 0, 1});
    private static final InetAddress V6 = loop(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});

    private static InetAddress loop(byte[] b) {
        try {
            return InetAddress.getByAddress(b);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** The control ports take an IPv4 and an IPv6 sender on the same port; the IPv4 one is said as IPv4. */
    @Test
    public void controlPortTakesBothFamilies() throws Exception {
        try (ServerSocket server = new ServerSocket()) {
            DualStack.bind(server, 0);
            int port = server.getLocalPort();
            for (InetAddress from : new InetAddress[] {V4, V6}) {
                try (Socket c = new Socket()) {
                    c.connect(new InetSocketAddress(from, port), 2000);
                    try (Socket s = server.accept()) {
                        assertEquals(Address.text(from), Address.text(s.getInetAddress()));
                        assertEquals(Address.text(from), Address.text(s.getLocalAddress()));
                    }
                }
            }
        }
    }

    /** A port taken is said so; a family or address the system lacks (EADDRNOTAVAIL) falls back to IPv4. */
    @Test
    public void aTakenPortIsNotAMissingFamily() throws Exception {
        assertTrue(DualStack.taken(new java.net.BindException("Address already in use")));
        assertTrue(DualStack.taken(new java.net.BindException("bind failed: EADDRINUSE (Address already in use)")));
        assertFalse(DualStack.taken(new java.net.BindException("bind failed: EADDRNOTAVAIL (Cannot assign requested address)")));
        assertFalse(DualStack.taken(new java.net.SocketException("Protocol family unavailable")));
        try (ServerSocket first = new ServerSocket()) {
            DualStack.bind(first, 0);
            try (ServerSocket second = new ServerSocket()) {
                DualStack.bind(second, first.getLocalPort());
                throw new AssertionError("bound a taken port");
            } catch (java.net.BindException expected) {
                assertTrue(DualStack.taken(expected));
            }
        }
    }

    /** Media comes to one port from either family; only the control connection's address, in its family, is taken. */
    @Test
    public void mediaOnlyFromTheControlAddress() throws Exception {
        try (DatagramSocket media = DualStack.udp(0); DatagramSocket a = new DatagramSocket(0, V4);
             DatagramSocket b = new DatagramSocket(0, V6)) {
            media.setSoTimeout(2000);
            byte[] x = {1, 2, 3};
            a.send(new DatagramPacket(x, x.length, new InetSocketAddress(V4, media.getLocalPort())));
            DatagramPacket p = new DatagramPacket(new byte[16], 16);
            media.receive(p);
            assertTrue(Address.sameSource(V4, p.getAddress()));
            assertFalse(Address.sameSource(V6, p.getAddress()));
            b.send(new DatagramPacket(x, x.length, new InetSocketAddress(V6, media.getLocalPort())));
            media.receive(p);
            assertTrue(Address.sameSource(V6, p.getAddress()));
            assertFalse(Address.sameSource(V4, p.getAddress()));
        }
    }

    /** One small HTTP file server; says where each request came from. */
    private static final class Files implements AutoCloseable {
        final ServerSocket server;
        final AtomicReference<String> from = new AtomicReference<>(), line = new AtomicReference<>();

        Files(InetAddress at) throws IOException {
            server = new ServerSocket(0, 8, at);
            Thread t = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        from.set(Address.text(s.getInetAddress()));
                        InputStream in = s.getInputStream();
                        StringBuilder head = new StringBuilder();
                        while (!head.toString().endsWith("\r\n\r\n")) {
                            int c = in.read();
                            if (c < 0) break;
                            head.append((char) c);
                        }
                        line.set(head.substring(0, Math.max(0, head.indexOf("\r\n"))));
                        OutputStream out = s.getOutputStream();
                        out.write("HTTP/1.0 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello"
                                .getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    private static String get(String url) throws IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[1024];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    /** Links that need no zone are fetched as they are; a link-local one goes through the relay on loopback. */
    @Test
    public void onlyALinkLocalLinkIsRelayed() throws Exception {
        Inet6Address ll = Inet6Address.getByAddress(null, Address.parse("fe80::1").bytes(), 993);
        try (SenderPath path = new SenderPath(ll, ll)) {
            assertEquals("http://192.168.1.20:47810/a/b?c=d", path.fetchUrl("http://192.168.1.20:47810/a/b?c=d"));
            assertEquals("http://[2001:db8::20]:47810/a", path.fetchUrl("http://[2001:db8::20]:47810/a"));
            String r = path.fetchUrl("http://[fe80::1]:47810/t0k/0/a%20b.jpg?x=1");
            assertTrue(r, r.matches("http://127\\.0\\.0\\.1:[0-9]+/t0k/0/a%20b\\.jpg\\?x=1"));
            assertEquals(r, path.fetchUrl("http://[fe80::1]:47810/t0k/0/a%20b.jpg?x=1"));   // the same relay
        }
        assertEquals("http://[fe80::1]:1/a", SenderPath.fetchUrl(null, "http://[fe80::1]:1/a"));
    }

    /** The relay goes to the control connection's peer only, whoever asks for it. */
    @Test(expected = IOException.class)
    public void aRelayToAnotherHostIsRefused() throws Exception {
        try (SenderPath path = new SenderPath(V6, V6)) {
            path.relay("fe80::2", 47810);
        }
    }

    /** The connection's end closes the relay and what is under way through it; a refused accept is not its end. */
    @Test
    public void closeEndsTheConnectionsUnderWay() throws Exception {
        try (ServerSocket quiet = new ServerSocket(0, 8, V6)) {
            SenderPath path = new SenderPath(V6, V6);
            int port = path.relay("::1", quiet.getLocalPort());
            try (Socket player = new Socket(V4, port); Socket sender = quiet.accept()) {
                long until = System.currentTimeMillis() + 2000;
                while (path.relayed() < 2 && System.currentTimeMillis() < until) Thread.sleep(10);
                assertEquals(2, path.relayed());
                path.close();
                player.setSoTimeout(2000);
                assertEquals(-1, player.getInputStream().read());   // closed under it
                sender.setSoTimeout(2000);
                assertEquals(-1, sender.getInputStream().read());
                assertEquals(0, path.relayed());
            }
            try (Socket late = new Socket()) {
                late.connect(new InetSocketAddress(V4, port), 1000);
                late.setSoTimeout(1000);
                assertEquals(-1, late.getInputStream().read());
            } catch (IOException refused) {
                // the relay's port is gone: as good
            }
        }
    }

    /** The relay fetches from the control connection's own address: a sender takes the fetch only from there. */
    @Test
    public void relayFetchesFromTheControlAddress() throws Exception {
        try (Files files = new Files(V6); SenderPath path = new SenderPath(V6, V6)) {
            int port = path.relay("::1", files.server.getLocalPort());
            assertEquals("hello", get("http://127.0.0.1:" + port + "/t0k/1/x.pdf"));
            assertEquals("::1", files.from.get());
            assertEquals("GET /t0k/1/x.pdf HTTP/1.1", files.line.get());
        }
    }

    /** A raw fetch (the photos') connects to an IPv6 link from the control connection's address. */
    @Test
    public void connectFromTheControlAddress() throws Exception {
        try (Files files = new Files(V6); SenderPath path = new SenderPath(V6, V6);
             Socket s = path.connect("[::1]", files.server.getLocalPort(), 2000)) {
            assertEquals("::1", Address.text(s.getLocalAddress()));
        }
    }

    /** End to end on a link-local address where loopback has one (macOS: fe80::1%lo0): the link without a zone. */
    @Test
    public void linkLocalLinkThroughTheControlInterface() throws Exception {
        Inet6Address ll = null;
        for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!i.isLoopback()) continue;
            for (InetAddress a : Collections.list(i.getInetAddresses())) {
                if (a instanceof Inet6Address && a.isLinkLocalAddress()) ll = (Inet6Address) a;
            }
        }
        assumeTrue("no link-local address on loopback here", ll != null);
        try (Files files = new Files(ll); SenderPath path = new SenderPath(ll, ll)) {
            String link = "http://[" + Address.of(ll).bare() + "]:" + files.server.getLocalPort() + "/t0k/0/p.jpg";
            assertEquals("hello", get(path.fetchUrl(link)));
            assertEquals(Address.text(ll), files.from.get());
        }
    }
}
