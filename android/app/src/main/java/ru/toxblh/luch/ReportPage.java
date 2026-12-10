// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The page a phone opens from the QR code on a TV's report form (PROTOCOL.md 6c): plain HTTP on the LAN, at
 * {@code /r/<token>/}, for this one report. The person writes, records and adds photos and videos there; what comes
 * joins the form here and goes with the report (6b). The token serves this page and takes text and files for this
 * report, and nothing else; the server is gone when the form closes. Plain Java, for the JVM tests.
 */
final class ReportPage implements Closeable {
    static final int TEXT_MAX = 16 * 1024, TEXTS_MAX = 64 * 1024;
    /** The request's head must come within HEAD_MS: a slow stranger cannot hold the few connections. */
    private static final int HEAD_MAX = 8 * 1024, CONNECTIONS = 4, READ_MS = 30_000, HEAD_MS = 10_000;
    /** Room the TV keeps for itself after a file. */
    private static final long KEEP_FREE = 256L << 20;

    /** One file the phone sent. */
    static final class Item {
        final File file;
        final String name, mime;

        Item(File file, String name, String mime) {
            this.file = file;
            this.name = name;
            this.mime = mime;
        }
    }

    private final File dir;
    private final String token;
    private final ServerSocket server;
    private final Thread accepting;
    private final Runnable changed;
    private final List<Item> files = new ArrayList<>();
    private final List<String> texts = new ArrayList<>();
    private final Set<String> names = new HashSet<>();
    private long bytes, textBytes;
    private int connections;
    private final Set<Socket> open = new HashSet<>();
    private volatile boolean closed;

    /**
     * Listens on {@code port} (0: any free) of every interface; files go into {@code dir} (made, and deleted with
     * what is in it on {@link #close}). {@code changed} runs on the server's thread after each text or file.
     */
    ReportPage(File dir, int port, Runnable changed) throws IOException {
        this.dir = dir;
        this.changed = changed;
        byte[] t = new byte[16];
        new SecureRandom().nextBytes(t);
        token = LogShare.base64(t, 0, t.length).replace('+', '-').replace('/', '_').replace("=", "");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no " + dir);
        server = new ServerSocket(port, 16);
        accepting = new Thread(this::accept, "luch-report-page");
        accepting.setDaemon(true);
        accepting.start();
    }

    int port() {
        return server.getLocalPort();
    }

    String path() {
        return "/r/" + token + "/";
    }

    /** What the QR code says. */
    String url(String host) {
        return "http://" + host + ":" + port() + path();
    }

    /** The texts sent since the last call, oldest first. */
    synchronized List<String> takeTexts() {
        List<String> out = new ArrayList<>(texts);
        texts.clear();
        return out;
    }

    synchronized List<Item> files() {
        return new ArrayList<>(files);
    }

    /** The phone's files as the report's attachments, after the form's own. */
    synchronized List<ReportUpload.Attachment> attachments() {
        List<ReportUpload.Attachment> out = new ArrayList<>();
        for (Item i : files) out.add(new ReportUpload.Attachment(i.name, i.mime, i.file, "from the phone: " + i.name));
        return out;
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
            // closed already
        }
        synchronized (this) {
            for (Socket s : open) closeQuietly(s);   // an upload under way ends now, its file is not kept
            File[] in = dir.listFiles();
            if (in != null) for (File f : in) f.delete();
            dir.delete();
            files.clear();
        }
    }

    /**
     * The local network only: loopback, private and link-local addresses (IPv6: fc00::/7, fe80::/10), and on an
     * IPv6 network with global addresses (the QR code then names one, PROTOCOL.md 1e) one in a prefix this device
     * has on a LAN interface.
     */
    static boolean lan(InetAddress a) {
        return lan(a, ownPrefixes());
    }

    /** One of this device's prefixes: an address of its and the prefix length. */
    static final class Prefix {
        final InetAddress address;
        final int length;

        Prefix(InetAddress address, int length) {
            this.address = address;
            this.length = length;
        }
    }

    static boolean lan(InetAddress a, java.util.List<Prefix> own) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()) return true;
        if (a instanceof Inet6Address && (a.getAddress()[0] & 0xFE) == 0xFC) return true;
        if (!(a instanceof Inet6Address)) return false;   // a public IPv4 address is never on a home LAN
        for (Prefix p : own) {
            // a global IPv6 prefix of this device's: on its link (a prefix this short would be anyone)
            if (p.length >= 48 && !p.address.isLinkLocalAddress() && LanRoute.sameSubnet(p.address, p.length, a)) return true;
        }
        return false;
    }

    /** This device's prefixes on its LAN interfaces (no VPN's, no mobile network's). */
    static java.util.List<Prefix> ownPrefixes() {
        java.util.List<Prefix> out = new java.util.ArrayList<>();
        try {
            for (java.net.NetworkInterface i : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!i.isUp() || i.isLoopback() || Address.notALan(i.getName()) || Compat.tunnel(i.getName())) continue;
                for (java.net.InterfaceAddress a : i.getInterfaceAddresses()) {
                    if (a.getAddress() instanceof Inet6Address) out.add(new Prefix(a.getAddress(), a.getNetworkPrefixLength()));
                }
            }
        } catch (java.net.SocketException | RuntimeException none) {
            // no interfaces: the private ranges alone
        }
        return out;
    }

    private void accept() {
        while (!closed) {
            Socket c;
            try {
                c = server.accept();
            } catch (IOException e) {
                return;
            }
            synchronized (this) {
                if (connections >= CONNECTIONS) {
                    closeQuietly(c);
                    continue;
                }
                connections++;
                open.add(c);
            }
            Thread t = new Thread(() -> {
                try (Socket s = c) {
                    s.setSoTimeout(HEAD_MS);
                    serve(s);
                    linger(s);
                } catch (IOException | RuntimeException e) {
                    // the phone went away, or sent nonsense
                } finally {
                    synchronized (ReportPage.this) {
                        connections--;
                        open.remove(c);
                    }
                }
            }, "luch-report-page-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    /**
     * After an answer given before the whole request was read (a refusal): the rest is read and dropped for a moment,
     * so that closing does not reset the connection before the phone has read the answer.
     */
    private static void linger(Socket s) throws IOException {
        s.shutdownOutput();
        s.setSoTimeout(2000);
        InputStream in = s.getInputStream();
        byte[] buf = new byte[16 * 1024];
        try {
            for (int total = 0; total < (1 << 20); ) {
                int n = in.read(buf);
                if (n < 0) return;
                total += n;
            }
        } catch (IOException timedOut) {
            // enough
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // gone
        }
    }

    private void serve(Socket s) throws IOException {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        if (!lan(s.getInetAddress())) {
            answer(out, 403, "forbidden");
            return;
        }
        String[] request = line(in).split(" ");
        if (request.length != 3) {
            answer(out, 400, "bad_request");
            return;
        }
        long length = -1;
        int head = 0;
        for (String h; !(h = line(in)).isEmpty(); ) {
            head += h.length();
            if (head > HEAD_MAX) {
                answer(out, 400, "bad_request");
                return;
            }
            int colon = h.indexOf(':');
            if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase("content-length")) {
                try {
                    length = Long.parseLong(h.substring(colon + 1).trim());
                } catch (NumberFormatException e) {
                    answer(out, 400, "bad_request");
                    return;
                }
            }
        }
        s.setSoTimeout(READ_MS);   // the head is in: the body may take its time, a read at a time
        String method = request[0], target = request[1], query = "";
        int q = target.indexOf('?');
        if (q >= 0) {
            query = target.substring(q + 1);
            target = target.substring(0, q);
        }
        String prefix = path();
        if (closed || !target.startsWith("/r/") || target.length() < prefix.length()
                || !MessageDigest.isEqual(target.substring(0, prefix.length()).getBytes(StandardCharsets.UTF_8),
                prefix.getBytes(StandardCharsets.UTF_8))) {
            answer(out, 404, "not_found");
            return;
        }
        String rest = target.substring(prefix.length());
        if (method.equals("GET") && rest.isEmpty()) {
            page(out, "text/html; charset=utf-8", resource("/ru/toxblh/luch/report-page.html"));
        } else if (method.equals("GET") && rest.equals("page.js")) {
            page(out, "text/javascript; charset=utf-8", resource("/ru/toxblh/luch/report-page.js"));
        } else if (method.equals("POST") && rest.equals("text")) {
            text(in, out, length);
        } else if (method.equals("PUT") && rest.equals("file")) {
            file(in, out, length, param(query, "name"));
        } else {
            answer(out, 404, "not_found");
        }
    }

    private void text(InputStream in, OutputStream out, long length) throws IOException {
        if (length < 0) {
            answer(out, 411, "length_required");
            return;
        }
        if (length > TEXT_MAX) {
            answer(out, 413, "too_large");
            return;
        }
        byte[] b = new byte[(int) length];
        for (int off = 0, n; off < b.length; off += n) {
            n = in.read(b, off, b.length - off);
            if (n < 0) throw new IOException("cut short");
        }
        String t = new String(b, StandardCharsets.UTF_8).trim();
        if (t.isEmpty()) {
            answer(out, 400, "empty");
            return;
        }
        synchronized (this) {
            if (closed) {
                answer(out, 404, "not_found");
                return;
            }
            if (textBytes + b.length > TEXTS_MAX) {
                answer(out, 413, "too_large");
                return;
            }
            textBytes += b.length;
            texts.add(t);
        }
        changed.run();
        answer(out, 201, null);
    }

    private void file(InputStream in, OutputStream out, long length, String raw) throws IOException {
        if (length < 0) {
            answer(out, 411, "length_required");
            return;
        }
        if (length == 0) {
            answer(out, 400, "empty");
            return;
        }
        String name;
        synchronized (this) {
            if (length > ReportFiles.UPLOAD_MAX) {
                answer(out, 413, "file_too_large");
                return;
            }
            if (files.size() >= ReportFiles.UPLOADS_MAX) {
                answer(out, 413, "too_many_files");
                return;
            }
            if (bytes + length > ReportFiles.EVENT_UPLOADS_MAX) {
                answer(out, 413, "event_too_large");
                return;
            }
            if (dir.getUsableSpace() < length + KEEP_FREE) {
                answer(out, 507, "storage_full");
                return;
            }
            name = ReportFiles.unique(ReportFiles.safeName(raw == null || raw.isEmpty() ? "file" : raw), names);
            bytes += length;   // held while it comes, given back if it does not
        }
        File f = new File(dir, name);
        boolean kept = false;
        String mime = null;
        try {
            byte[] buf = new byte[64 * 1024];
            long left = length;
            try (OutputStream w = new FileOutputStream(f)) {
                while (left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) throw new IOException("cut short");
                    // What it is needs its first 16 bytes: a short first read waits for the rest of them.
                    while (mime == null && n < 16 && n < left) {
                        int more = in.read(buf, n, (int) Math.min(16 - n, left - n));
                        if (more < 0) throw new IOException("cut short");
                        n += more;
                    }
                    if (mime == null) {
                        // The first bytes say what it is, as luch-files reads them: nothing else is kept.
                        mime = sniff(buf, n);
                        if (mime == null) {
                            answer(out, 415, "type_not_allowed");
                            return;
                        }
                    }
                    w.write(buf, 0, n);
                    left -= n;
                }
            }
            synchronized (this) {
                if (closed) {
                    answer(out, 404, "not_found");
                    return;
                }
                files.add(new Item(f, name, mime));
                kept = true;
            }
            changed.run();
            answer(out, 201, null);
        } finally {
            if (!kept) {
                f.delete();
                synchronized (this) {
                    bytes -= length;
                    names.remove(name);
                }
            }
        }
    }

    /**
     * What a file is from its first bytes, of the kinds luch-files takes (its sniff.go, the same ISO brands): video
     * MP4/QuickTime/WebM, audio M4A/Ogg/WAV (and a phone recorder's 3GP: ISO media), pictures PNG/JPEG/WebP/HEIC, ZIP.
     * Not text: the page sends text as text.
     */
    static String sniff(byte[] b, int n) {
        if (n >= 8 && b[0] == (byte) 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (n >= 3 && b[0] == (byte) 0xFF && b[1] == (byte) 0xD8 && b[2] == (byte) 0xFF) return "image/jpeg";
        if (n >= 4 && b[0] == 0x1A && b[1] == 0x45 && b[2] == (byte) 0xDF && b[3] == (byte) 0xA3) return "video/webm";
        if (n >= 4 && b[0] == 'O' && b[1] == 'g' && b[2] == 'g' && b[3] == 'S') return "audio/ogg";
        if (n >= 4 && b[0] == 'P' && b[1] == 'K' && (b[2] == 3 || b[2] == 5)) return "application/zip";
        if (n >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F') {
            String k = new String(b, 8, 4, StandardCharsets.US_ASCII);
            if (k.equals("WAVE")) return "audio/wav";
            if (k.equals("WEBP")) return "image/webp";
            return null;
        }
        if (n >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            String brand = new String(b, 8, 4, StandardCharsets.US_ASCII);
            if (brand.equals("qt  ")) return "video/quicktime";
            if (brand.startsWith("M4A") || brand.startsWith("M4B")) return "audio/mp4";
            if (brand.startsWith("hei") || brand.startsWith("hev") || brand.equals("mif1") || brand.equals("msf1")) {
                return "image/heic";
            }
            for (String p : new String[]{"iso", "mp4", "mp7", "avc1", "3gp", "3g2", "M4V", "dash", "mmp4", "MSNV", "f4v"}) {
                if (brand.startsWith(p)) return "video/mp4";
            }
            return null;
        }
        return null;
    }

    private static String param(String query, String key) {
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0 && kv.substring(0, eq).equals(key)) {
                try {
                    return URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                } catch (IllegalArgumentException | java.io.UnsupportedEncodingException e) {
                    return "";
                }
            }
        }
        return "";
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = ReportPage.class.getResourceAsStream(name)) {
            if (in == null) throw new IOException("no " + name);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            return b.toByteArray();
        }
    }

    private static final String HEADERS = "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"
            + "Referrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\n"
            + "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; "
            + "connect-src 'self'; media-src blob:; img-src blob:; form-action 'none'; frame-ancestors 'none'\r\n"
            + "Connection: close\r\n";

    private static void page(OutputStream out, String type, byte[] body) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\n"
                + HEADERS + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static void answer(OutputStream out, int status, String error) throws IOException {
        byte[] body = (error == null ? "{}" : "{\"error\":\"" + error + "\"}").getBytes(StandardCharsets.US_ASCII);
        out.write(("HTTP/1.1 " + status + " " + (status < 300 ? "OK" : "No") + "\r\nContent-Type: application/json\r\n"
                + "Content-Length: " + body.length + "\r\n" + HEADERS + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int ch; (ch = in.read()) != '\n'; ) {
            if (ch < 0) throw new IOException("cut short");
            if (b.length() > HEAD_MAX) throw new IOException("line too long");
            if (ch != '\r') b.append((char) ch);
        }
        return b.toString();
    }
}
