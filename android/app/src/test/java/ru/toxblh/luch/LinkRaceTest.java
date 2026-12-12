// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The race over a receiver's addresses (PROTOCOL.md 2, RFC 8305): luch-parity's spec/addresses.json {@code fallback}
 * on real sockets on loopback, a refused port against a listening one, and the field report's case (a receiver
 * listening on IPv4 alone that announced IPv6 too) through the phone's own query.
 */
public class LinkRaceTest {
    private static boolean ipv6() {
        try (ServerSocket s = new ServerSocket()) {
            s.bind(new InetSocketAddress(InetAddress.getByName("::1"), 0));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** A port on {@code addr} that refuses: bound, then closed. */
    private static int refused(String addr) throws IOException {
        try (ServerSocket s = new ServerSocket()) {
            s.bind(new InetSocketAddress(InetAddress.getByName(addr), 0));
            return s.getLocalPort();
        }
    }

    @Test
    public void fallbackAsTheSpec() throws Exception {
        assumeTrue("no IPv6 on this host", ipv6());
        JSONArray rows = new JSONObject(ReportFilesTest.resource("/parity/addresses.json")).getJSONArray("fallback");
        assertTrue(rows.length() >= 3);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            JSONArray targets = r.getJSONArray("targets");
            List<ServerSocket> listening = new ArrayList<>();
            List<String> hosts = new ArrayList<>();
            java.util.Map<String, Integer> ports = new java.util.HashMap<>();
            try {
                for (int k = 0; k < targets.length(); k++) {
                    String a = targets.getJSONObject(k).getString("addr");
                    hosts.add(a);
                    if (targets.getJSONObject(k).getBoolean("listens")) {
                        ServerSocket s = new ServerSocket();
                        s.bind(new InetSocketAddress(InetAddress.getByName(a), 0), 4);
                        listening.add(s);
                        ports.put(a, s.getLocalPort());
                    } else {
                        ports.put(a, refused(a));
                    }
                }
                List<String> failed = new ArrayList<>();
                String connected = null;
                long t0 = System.nanoTime();
                try {
                    Link.Raced got = raceByHost(hosts, ports, failed);
                    connected = got.host;
                    got.socket.close();
                } catch (IOException none) {
                    // every address failed
                }
                long ms = (System.nanoTime() - t0) / 1_000_000;
                JSONObject want = r.getJSONObject("want");
                String id = r.getString("id");
                assertEquals(id, want.isNull("connected") ? null : want.getString("connected"), connected);
                assertEquals(id, want.getJSONArray("failed").toString(), new JSONArray(failed).toString());
                assertTrue(id + ": " + ms + " ms", ms < want.getInt("within_ms"));
            } finally {
                for (ServerSocket s : listening) s.close();
            }
        }
    }

    /** The race with a port of each address's own, as the spec's runner has it. */
    private static Link.Raced raceByHost(List<String> hosts, java.util.Map<String, Integer> ports, List<String> failed)
            throws IOException {
        List<Integer> each = new ArrayList<>();
        for (String h : hosts) each.add(ports.get(h));
        return Link.race(hosts, each, null, null, 2000, Link.STAGGER_MS, (h, why) -> failed.add(h));
    }

    /** A first address that neither answers nor refuses: the next starts 250 ms after it, not after its timeout. */
    @Test
    public void aSilentFirstAddressWaitsOnlyTheStagger() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = s.getLocalPort();
            int[] calls = {0};
            Link.Route slowFirst = (sock, to) -> {
                synchronized (calls) {
                    if (calls[0]++ > 0) return false;
                }
                try {
                    Thread.sleep(3000);   // as a SYN that nobody answers
                } catch (InterruptedException ignored) {
                    // the race is over
                }
                return false;
            };
            long t0 = System.nanoTime();
            Link.Raced got = Link.race(Arrays.asList("127.0.0.1", "127.0.0.1"), port, slowFirst, null, 5000,
                    Link.STAGGER_MS, null);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            got.socket.close();
            assertTrue(ms + " ms", ms >= 200 && ms < 1500);
        }
    }

    /** Every address refusing: the first one's failure, the others' in it. */
    @Test
    public void allRefusingSaysEach() throws Exception {
        int port = refused("127.0.0.1");
        List<String> failed = new ArrayList<>();
        try {
            Link.race(Arrays.asList("127.0.0.1", "127.0.0.1"), port, null, null, 2000, Link.STAGGER_MS,
                    (h, why) -> failed.add(h));
            fail("connected to a refused port");
        } catch (IOException e) {
            assertEquals(1, e.getSuppressed().length);
        }
        assertEquals(Arrays.asList("127.0.0.1", "127.0.0.1"), failed);
        try {
            Link.race(Collections.<String>emptyList(), port, null, null, 2000, Link.STAGGER_MS, null);
            fail("no address, no connection");
        } catch (IOException expected) {
            // nothing to try
        }
    }

    /**
     * The field report: a receiver listening on IPv4 alone announced IPv6 too, and the IPv6 address came first. The
     * phone's query (Link.query, the TVs page) gets its welcome over IPv4 all the same.
     */
    @Test
    public void receiverOnIpv4AloneStillAnswers() throws Exception {
        assumeTrue("no IPv6 on this host", ipv6());
        try (ServerSocket srv = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = srv.getLocalPort();
            assertEquals(port, refusedOn6(port));
            Thread t = new Thread(() -> {
                try (Socket s = srv.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    in.readLine();
                    s.getOutputStream().write("{\"t\":\"welcome\",\"v\":0,\"id\":\"tv-1\",\"name\":\"Living room TV\"}\n"
                            .getBytes(StandardCharsets.UTF_8));
                    s.getOutputStream().flush();
                    in.readLine();
                } catch (IOException ignored) {
                    // the test says
                }
            });
            t.setDaemon(true);
            t.start();
            Luch.Receiver to = new Luch.Receiver("tv-1", "Living room TV", "", Arrays.asList("::1", "127.0.0.1"), port,
                    "", 0);
            JSONObject hello = new JSONObject().put("t", "hello").put("id", "phone").put("name", "Phone");
            JSONObject w = Link.query(() -> {
                throw new AssertionError("no identity is needed for a receiver never paired");
            }, new Link.Pins() {
                @Override
                public String get(String receiverId) {
                    return null;
                }

                @Override
                public void put(String receiverId, String fingerprint) {
                }
            }, null, to, hello, 3000);
            assertNotNull(w);
            assertEquals("welcome", w.getString("t"));
            assertEquals("Living room TV", w.getString("name"));
        }
    }

    /** {@code port} on ::1 refuses (nothing listens there): the IPv6 address of the field report. */
    private static int refusedOn6(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getByName("::1"), port), 1000);
            fail("::1 answered on " + port);
        } catch (IOException refused) {
            // as wanted
        }
        return port;
    }
}
