// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Videos and sound by link on an AirPlay TV, by AirPlay 1's {@code POST /play}: the TV fetches the file from the
 * phone itself, as a Chromecast or a DLNA TV does. {@code /rate}, {@code /scrub} and {@code /stop} drive it, and
 * {@code GET /playback-info} is polled for its state (many TVs, XGIMI's among them, say nothing there: it is then
 * taken as playing until stopped). One HTTP/1.1 connection for the whole show, as the TV ties its session to it. No
 * pairing, no FairPlay: a TV that wants either refuses, and the phone says so. As luch-linux's airplay/play.rs
 * {@code play_v1}. Plain Java.
 */
final class AirPlayPlay implements OtherLink.Player {
    private static final int TIMEOUT_MS = 8000;
    private final OtherTv tv;
    private final String session = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
    /** Closed from another thread while a request waits: that request then fails at once. */
    private volatile Socket socket;
    private InputStream in;
    private OutputStream out;
    private int cseq;
    private boolean played;

    AirPlayPlay(OtherTv tv) {
        this.tv = tv;
    }

    /** One answer: its status code and body. */
    static final class Answer {
        final int code;
        final byte[] body;

        Answer(int code, byte[] body) {
            this.code = code;
            this.body = body;
        }
    }

    @Override
    public synchronized JSONObject connect() throws IOException {
        socket = new Socket();
        OtherTvs.bind(socket, tv.address);
        socket.connect(new InetSocketAddress(tv.address, tv.port), 5000);
        socket.setSoTimeout(TIMEOUT_MS);
        socket.setTcpNoDelay(true);
        in = new BufferedInputStream(socket.getInputStream());
        out = socket.getOutputStream();
        return null;   // AirPlay 1 tells no volume
    }

    /** {@code Host:}'s value: an IPv6 address in brackets, without its zone (RFC 7230, 3986). */
    static String hostHeader(String address, int port) {
        String h = Address.linkHost(address);
        return (h != null ? h : address) + ":" + port;
    }

    /** One request and its answer on the show's connection. */
    synchronized Answer request(String method, String path, String type, byte[] body) throws IOException {
        if (out == null) throw new IOException("not connected");
        StringBuilder h = new StringBuilder();
        h.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                .append("Host: ").append(hostHeader(tv.address, tv.port)).append("\r\n")
                .append("User-Agent: AirPlay/550.10\r\n")
                .append("CSeq: ").append(++cseq).append("\r\n")
                .append("X-Apple-Session-ID: ").append(session).append("\r\n")
                .append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n");
        if (type != null) h.append("Content-Type: ").append(type).append("\r\n");
        h.append("\r\n");
        out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body != null) out.write(body);
        out.flush();
        try {
            return read();
        } catch (IOException e) {
            // an answer not read (late, cut) would be taken as the next request's: the connection is done
            out = null;
            Socket s = socket;
            if (s != null) s.close();
            throw e;
        }
    }

    private Answer read() throws IOException {
        String status = line();
        while (status.isEmpty()) status = line();
        String[] parts = status.split(" ");
        if (parts.length < 2) throw new IOException("not an HTTP answer");
        int code;
        try {
            code = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IOException("not an HTTP answer");
        }
        int length = 0;
        for (String l; !(l = line()).isEmpty(); ) {
            int colon = l.indexOf(':');
            if (colon > 0 && l.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                try {
                    length = Integer.parseInt(l.substring(colon + 1).trim());
                } catch (NumberFormatException ignored) {
                    // none then
                }
            }
        }
        if (length < 0 || length > 1 << 20) throw new IOException("an answer of " + length + " bytes");
        byte[] body = new byte[length];
        for (int got = 0; got < length; ) {
            int n = in.read(body, got, length - got);
            if (n < 0) throw new IOException("the TV closed the connection");
            got += n;
        }
        return new Answer(code, body);
    }

    private String line() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        while (true) {
            int c = in.read();
            if (c < 0) throw new IOException("the TV closed the connection");
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("a header line too long");
        }
        return b.toString("ISO-8859-1");
    }

    /** The {@code /play} body: the link, where to start, the item's id, playing or paused. */
    static byte[] playBody(OtherLink.Item item, String uuid) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("Content-Location", item.url);
        d.put("Start-Position-Seconds", 0.0);
        d.put("uuid", uuid);
        d.put("rate", item.paused ? 0.0 : 1.0);
        return BPlist.encode(d);
    }

    @Override
    public void show(OtherLink.Item item) throws IOException {
        if (item.photo) throw new Link.Failure("unsupported", "AirPlay shows no photos from this phone");
        Answer a = request("POST", "/play", BPlist.MIME, playBody(item, UUID.randomUUID().toString().toUpperCase(Locale.ROOT)));
        if (a.code == 401 || a.code == 403 || a.code == 470) {
            throw new Link.Failure("not_allowed", tv.homekit()
                    ? "this AirPlay TV wants to be paired first, which the phone does not do yet"
                    : "this AirPlay TV wants a password or its own allowance first");
        }
        if (a.code != 200) throw new IOException("the TV answered /play with " + a.code);
        synchronized (this) {
            played = false;
        }
    }

    @Override
    public void command(String what, double pos) throws IOException {
        String path = "seek".equals(what) ? String.format(Locale.ROOT, "/scrub?position=%.6f", pos)
                : String.format(Locale.ROOT, "/rate?value=%.6f", "pause".equals(what) ? 0.0 : 1.0);
        request("POST", path, null, null);
    }

    @Override
    public OtherLink.Seen poll(long waitMs) throws IOException {
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        Answer a = request("GET", "/playback-info", null, null);
        OtherLink.Seen s = new OtherLink.Seen();
        Map<String, Object> info = BPlist.decode(a.body);
        Double dur = BPlist.number(info, "duration"), pos = BPlist.number(info, "position"),
                rate = BPlist.number(info, "rate");
        if (dur == null || dur <= 0) return s;   // it says nothing: as it was
        s.dur = dur;
        s.pos = pos == null ? -1 : pos;
        double r = rate == null ? 0 : rate;
        synchronized (this) {
            if (r > 0) played = true;
            // stopped at its end: played out
            s.state = r == 0 && played && pos != null && pos >= dur - 0.5 ? "ended" : r > 0 ? "playing" : "paused";
        }
        return s;
    }

    @Override
    public void stop() throws IOException {
        request("POST", "/stop", null, null);
    }

    @Override
    public void close() {
        Socket s = socket;
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
            // closed already
        }
    }
}
