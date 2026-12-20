// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * One TCP connection to an AirPlay TV: HTTP-like requests and their answers, {@code RTSP/1.0} for the session's
 * methods, {@code /info}, {@code /pair-*}, {@code /command} and {@code /feedback}, {@code HTTP/1.1} for AirPlay 1's
 * video endpoints ({@code /play}, {@code /rate}, ...). After an AirPlay 2 pairing every byte both ways goes through the
 * sealed channel ({@link Hap.Channel}). Also the events connection the TV opens a port for, where it is the one that
 * asks. As luch-linux's airplay/rtsp.rs. Plain Java.
 */
final class AirPlayConn {
    static final int ANSWER_MS = 8000;
    /** A control or event message's body at most: plists of a few KB, never media. */
    static final int MAX_BODY = 1 << 20;
    /** "rtsp://<our address>/<session id>": the target of the session's methods. */
    final String uri;
    final InetAddress local, peer;
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final String host, dacpId, activeRemote, session = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
    private Hap.Channel channel;
    private final ByteArrayOutputStream plain = new ByteArrayOutputStream();
    private int cseq;
    /** Bytes the message being read needs in all, once its head is read: nothing is parsed again before they are in. */
    private int need;

    /** One message read off the wire: a status line or a request line, headers (lower-case names) and the body. */
    static final class Message {
        final String start;
        final Map<String, String> headers;
        final byte[] body;

        Message(String start, Map<String, String> headers, byte[] body) {
            this.start = start;
            this.headers = headers;
            this.body = body;
        }

        /** A response's status code (0 for a request). */
        int code() {
            String[] p = start.split(" ");
            try {
                return p.length > 1 ? Integer.parseInt(p[1]) : 0;
            } catch (NumberFormatException e) {
                return 0;
            }
        }
    }

    /** Connects to {@code address}:{@code port}, bound to the Wi‑Fi's own address (never through a VPN). */
    static AirPlayConn open(String address, int port) throws IOException {
        Socket s = new Socket();
        try {
            OtherTvs.bind(s, address);
            s.connect(new InetSocketAddress(address, port), 5000);
            s.setSoTimeout(ANSWER_MS);
            s.setTcpNoDelay(true);
            return new AirPlayConn(s, address, port);
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    private AirPlayConn(Socket s, String address, int port) throws IOException {
        socket = s;
        in = s.getInputStream();
        out = s.getOutputStream();
        local = s.getLocalAddress();
        peer = s.getInetAddress();
        host = hostHeader(address, port);
        byte[] r = Hap.random(12);
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < 8; i++) d.append(String.format(Locale.ROOT, "%02X", r[i] & 0xFF));
        dacpId = d.toString();
        activeRemote = String.valueOf(((r[8] & 0xFFL) << 24 | (r[9] & 0xFF) << 16 | (r[10] & 0xFF) << 8 | (r[11] & 0xFF)));
        String lh = local.getHostAddress();
        int zone = lh.indexOf('%');
        if (zone >= 0) lh = lh.substring(0, zone);
        uri = "rtsp://" + (lh.contains(":") ? "[" + lh + "]" : lh) + "/" + ((r[0] & 0x7F) << 24 | (r[1] & 0xFF) << 16
                | (r[2] & 0xFF) << 8 | (r[3] & 0xFF));
    }

    /** {@code Host:}'s value: an IPv6 address in brackets, without its zone (RFC 7230, 3986). */
    static String hostHeader(String address, int port) {
        String h = Address.linkHost(address);
        return (h != null ? h : address) + ":" + port;
    }

    /** From now on everything both ways is sealed with keys from {@code secret}. */
    synchronized void seal(byte[] secret) {
        channel = Hap.Channel.control(secret, false);
    }

    synchronized boolean sealed() {
        return channel != null;
    }

    /** AirPlay 1's HTTP endpoints, asked as HTTP/1.1 on the same connection. */
    static boolean httpPath(String target) {
        String path = target.split("\\?")[0];
        switch (path) {
            case "/play":
            case "/rate":
            case "/scrub":
            case "/stop":
            case "/playback-info":
            case "/photo":
            case "/server-info":
                return true;
            default:
                return false;
        }
    }

    /**
     * Sends one request and reads its answer; {@code target} null: the session's URI. Status codes are the caller's to
     * judge. An answer not read (late, cut) would be taken as the next request's: the connection is closed then.
     */
    synchronized Message request(String method, String target, Map<String, String> extra, String type, byte[] body)
            throws IOException {
        return request(method, target, extra, type, body, ANSWER_MS);
    }

    /** As {@link #request}, its answer waited for {@code answerMs}. */
    synchronized Message request(String method, String target, Map<String, String> extra, String type, byte[] body,
                                 int answerMs) throws IOException {
        String t = target == null ? uri : target;
        boolean http = httpPath(t);
        StringBuilder h = new StringBuilder();
        h.append(method).append(' ').append(t).append(http ? " HTTP/1.1\r\n" : " RTSP/1.0\r\n");
        if (http) h.append("Host: ").append(host).append("\r\n");
        h.append("CSeq: ").append(++cseq).append("\r\n")
                .append("User-Agent: AirPlay/550.10\r\n")
                .append("DACP-ID: ").append(dacpId).append("\r\n")
                .append("Active-Remote: ").append(activeRemote).append("\r\n")
                .append("Client-Instance: ").append(dacpId).append("\r\n");
        if (http) h.append("X-Apple-Session-ID: ").append(session).append("\r\n");
        if (extra != null) for (Map.Entry<String, String> e : extra.entrySet()) {
            h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        if (type != null) h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n\r\n");
        byte[] head = h.toString().getBytes(StandardCharsets.UTF_8);
        try {
            // sealed block by block as it goes: a photo's MB are not copied whole again
            java.io.BufferedOutputStream o = new java.io.BufferedOutputStream(out, 64 * 1024);
            if (channel != null) {
                channel.sealTo(o, head, body);
            } else {
                o.write(head);
                if (body != null) o.write(body);
            }
            o.flush();
            if (answerMs != ANSWER_MS) socket.setSoTimeout(answerMs);
            try {
                return readMessage();
            } catch (java.net.SocketTimeoutException quiet) {
                // which request the TV left unanswered: said with it, not a bare "Read timed out"
                java.net.SocketTimeoutException named = new java.net.SocketTimeoutException(
                        "no answer to " + method + " " + t + " in " + answerMs / 1000 + " s");
                named.initCause(quiet);
                throw named;
            } finally {
                if (answerMs != ANSWER_MS && !socket.isClosed()) socket.setSoTimeout(ANSWER_MS);
            }
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    /** The next whole message from the other end (an answer, or on the events connection a request). */
    synchronized Message readMessage() throws IOException {
        byte[] chunk = new byte[16 * 1024];
        while (true) {
            Message m = plain.size() >= need ? parse() : null;
            if (m != null) return m;
            int n = in.read(chunk);
            if (n < 0) throw new IOException("the TV closed the connection");
            if (channel != null) {
                byte[] opened = channel.open(chunk, 0, n);
                plain.write(opened, 0, opened.length);
            } else {
                plain.write(chunk, 0, n);
            }
        }
    }

    /** Writes a message as it is (sealed when the connection is): the events connection's 200s. */
    synchronized void write(byte[] raw) throws IOException {
        out.write(channel != null ? channel.seal(raw) : raw);
        out.flush();
    }

    /** One whole message at the start of what was read, taken out of it; null while it is not all there. */
    private Message parse() throws IOException {
        byte[] buf = plain.toByteArray();
        int end = -1;
        for (int i = 0; i + 3 < buf.length; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                end = i;
                break;
            }
        }
        if (end < 0) {
            if (buf.length > 64 * 1024) throw new IOException("a message head longer than 64 KB");
            return null;
        }
        String[] lines = new String(buf, 0, end, StandardCharsets.ISO_8859_1).split("\r\n");
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) headers.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
        }
        int len = 0;
        try {
            if (headers.containsKey("content-length")) len = Integer.parseInt(headers.get("content-length"));
        } catch (NumberFormatException e) {
            throw new IOException("a broken Content-Length");
        }
        if (len < 0 || len > MAX_BODY) throw new IOException("a message body of " + len + " bytes");
        int total = end + 4 + len;
        if (buf.length < total) {
            need = total;
            return null;
        }
        need = 0;
        plain.reset();
        plain.write(buf, total, buf.length - total);
        return new Message(lines[0], headers, Arrays.copyOfRange(buf, end + 4, total));
    }

    /** Connects to the TV's events port, sealed with the events keys of {@code secret} (plain when null). */
    static AirPlayConn events(String address, int port, byte[] secret) throws IOException {
        IOException last = null;
        for (int i = 0; i < 3; i++) {
            try {
                AirPlayConn c = open(address, port);
                c.socket.setSoTimeout(0);   // the TV speaks when it has something to say
                if (secret != null) {
                    synchronized (c) {
                        c.channel = Hap.Channel.events(secret, false);
                    }
                }
                return c;
            } catch (IOException e) {
                last = e;   // it may open the port a moment after its answer
                try {
                    Thread.sleep(500);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
        }
        throw last;
    }

    /**
     * Whether the TV closed this connection, looked at for up to {@code ms} while no request waits (pair-setup's
     * connection while its code is on the screen: the TV closing it takes the code away). What it sends meanwhile is
     * kept for the next answer.
     */
    synchronized boolean peerClosed(int ms) {
        if (socket.isClosed()) return true;
        try {
            socket.setSoTimeout(Math.max(1, ms));
            byte[] chunk = new byte[4096];
            int n = in.read(chunk);
            if (n < 0) return true;
            if (channel != null) {
                byte[] opened = channel.open(chunk, 0, n);
                plain.write(opened, 0, opened.length);
            } else {
                plain.write(chunk, 0, n);
            }
            return false;
        } catch (java.net.SocketTimeoutException quiet) {
            return false;
        } catch (IOException gone) {
            return true;
        } finally {
            try {
                if (!socket.isClosed()) socket.setSoTimeout(ANSWER_MS);
            } catch (IOException ignored) {
                // closed meanwhile
            }
        }
    }

    void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closed already
        }
    }
}
