// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashMap;
import java.util.Map;

/**
 * The way back to a sender for the links it serves (PROTOCOL.md 2, 4a, 4b): one per control connection, which it
 * came on ({@code peer}) and its local address here ({@code local}). A link names an IPv6 address without a zone; a
 * link-local one is reached through the interface the control connection came on, from that connection's own
 * address. Android's HTTP stack and the player cannot be given a zone, so such a link is fetched through a relay of
 * this connection's on loopback ({@link #fetchUrl}); a raw socket connects itself ({@link #connect}). Plain Java.
 */
final class SenderPath implements Closeable {
    final InetAddress local, peer;
    private final Map<String, Relay> relays = new HashMap<>();
    private boolean closed;

    SenderPath(InetAddress local, InetAddress peer) {
        this.local = local;
        this.peer = peer;
    }

    /** The control connection's path of {@code control}, null when it has none (not over IP). */
    static SenderPath of(MirrorSession.Control control) {
        return control == null ? null : control.path();
    }

    /** {@code url} as {@code path}'s fetch takes it; the link itself without a path. */
    static String fetchUrl(SenderPath path, String url) {
        return path == null ? url : path.fetchUrl(url);
    }

    /**
     * The link to fetch: as it is, but a link-local IPv6 one (which the platform's HTTP stack cannot reach without a
     * zone) through this connection's relay on loopback, {@code http://127.0.0.1:<port>/<the same path>}.
     */
    String fetchUrl(String url) {
        URI u;
        try {
            u = new URI(url);
        } catch (URISyntaxException | NullPointerException e) {
            return url;
        }
        Address host = u.getHost() == null ? null : Address.parse(u.getHost());
        if (host == null || !host.isV6() || !host.isLinkLocal() || !"http".equalsIgnoreCase(u.getScheme())) return url;
        int port = u.getPort() > 0 ? u.getPort() : 80;
        try {
            int at = relay(host.bare(), port);
            String rest = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
            if (u.getRawQuery() != null) rest += "?" + u.getRawQuery();
            return "http://127.0.0.1:" + at + rest;
        } catch (IOException e) {
            Log.w(LuchService.TAG, "no relay for a link-local link: " + e);
            return url;
        }
    }

    /**
     * A socket to {@code host}:{@code port} of the sender's links: a link-local address through the control
     * connection's interface, from the control connection's own address where the family is the same.
     */
    Socket connect(String host, int port, int timeoutMs) throws IOException {
        Address a = Address.scoped(host, peer);
        InetAddress to = a == null ? null : a.inet();
        Socket s = new Socket();
        try {
            Address mine = Address.of(local);
            if (to != null && mine != null && mine.isV6() == a.isV6() && !mine.isLoopback()) {
                s.bind(new InetSocketAddress(local, 0));
            }
            s.connect(to != null ? new InetSocketAddress(to, port) : new InetSocketAddress(host, port), timeoutMs);
            return s;
        } catch (IOException | RuntimeException e) {
            s.close();
            throw e;
        }
    }

    /** As {@link #connect}, without a path: the system's way. */
    static Socket connect(SenderPath path, String host, int port, int timeoutMs) throws IOException {
        if (path != null) return path.connect(host, port, timeoutMs);
        Socket s = new Socket();
        try {
            s.connect(Address.socketAddress(host, port), timeoutMs);
            return s;
        } catch (IOException | RuntimeException e) {
            s.close();
            throw e;
        }
    }

    /** The loopback port that relays to {@code host}:{@code port}, made once. */
    synchronized int relay(String host, int port) throws IOException {
        if (closed) throw new IOException("the connection ended");
        String key = Address.hostPort(host, port);
        Relay r = relays.get(key);
        if (r == null) {
            r = new Relay(host, port);
            relays.put(key, r);
        }
        return r.server.getLocalPort();
    }

    @Override
    public synchronized void close() {
        closed = true;
        for (Relay r : relays.values()) r.close();
        relays.clear();
    }

    /** One link's host and port on loopback: each connection there is one to the sender, the bytes copied both ways. */
    private final class Relay implements Closeable {
        final ServerSocket server;
        final String host;
        final int port;

        Relay(String host, int port) throws IOException {
            this.host = host;
            this.port = port;
            server = new ServerSocket(0, 8, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
            Thread t = new Thread(this::accept, "luch-relay");
            t.setDaemon(true);
            t.start();
        }

        private void accept() {
            while (!server.isClosed()) {
                Socket in;
                try {
                    in = server.accept();
                } catch (IOException e) {
                    return;
                }
                Thread t = new Thread(() -> {
                    try (Socket player = in; Socket out = connect(host, port, 5000)) {
                        copy(out.getInputStream(), player.getOutputStream(), player);
                        // the player's request, and its close: both ends then (no player half-closes over HTTP)
                        pump(player.getInputStream(), out.getOutputStream());
                    } catch (IOException e) {
                        // the player or the sender went: its connection here goes too
                    }
                }, "luch-relay-conn");
                t.setDaemon(true);
                t.start();
            }
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException ignored) {
                // closed already
            }
        }
    }

    private static void copy(InputStream from, OutputStream to, Socket done) {
        Thread t = new Thread(() -> {
            try {
                pump(from, to);
                done.shutdownOutput();
            } catch (IOException ignored) {
                // one side closed
            }
        }, "luch-relay-back");
        t.setDaemon(true);
        t.start();
    }

    private static void pump(InputStream from, OutputStream to) throws IOException {
        byte[] b = new byte[64 * 1024];
        for (int n; (n = from.read(b)) > 0; ) {
            to.write(b, 0, n);
            to.flush();
        }
    }
}
