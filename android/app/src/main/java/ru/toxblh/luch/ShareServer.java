// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What this phone shares with a receiver (PROTOCOL.md 4a, 4b, 4g): the files stay where they are and are offered over
 * plain HTTP at {@code /<token>/<n>/<name>}, to the receiver's address only, while the show lasts. HTTP/1.1 with one
 * {@code Range} per request, so a video can be seeked; one request per connection, which every receiver handles.
 * Plain Java (the content:// side is a {@link Source}), so it runs in JVM tests.
 */
final class ShareServer implements Closeable {
    private static final int MAX_CONNECTIONS = 8;

    /** One shared thing: a file behind a content:// link, or another link relayed. */
    interface Source {
        /** Its length in bytes, -1 when unknown (then no ranges). */
        long length();

        /** Its bytes from {@code from} on. */
        InputStream open(long from) throws IOException;
    }

    /**
     * Files made as they are asked for, under one link: a conversion's playlists and pieces (PROTOCOL.md 4b) at
     * {@code /<token>/<n>/<path>}.
     */
    interface Tree {
        /** The file at {@code path} ("index.m3u8", "3.m4s", "a1/init.mp4"), made if need be. */
        byte[] get(String path) throws IOException;

        /** Its Content-Type. */
        String type(String path);
    }

    private static final class Entry {
        final Source source;
        final String mime;
        final Tree tree;
        /** Its DLNA features when not the type's own (a JPEG made to fit names its profile); null: by the type. */
        final String features;
        /**
         * What the receiver fetched of it since the show began ({@link #restart}): HEAD and GET requests, the bytes
         * sent, how far from the start they cover without a gap, the last status of a GET that went to its end; the
         * length when known. Under the entry's lock.
         */
        int heads, gets, status;
        long bytes, covered;
        volatile long length = -1;

        synchronized void sent(long from, long n) {
            bytes += n;
            if (from <= covered) covered = Math.max(covered, from + n);
        }

        Entry(Source source, String mime, Tree tree, String features) {
            this.source = source;
            this.mime = mime;
            this.tree = tree;
            this.features = features;
        }
    }

    /**
     * What the receiver fetched of one link so far (a DLNA TV's black picture is told apart by it: never fetched, cut
     * short, all of it): HEAD and GET requests, the bytes sent, the last status, the file's length (-1: unknown).
     */
    static final class Fetched {
        final int requests, heads, gets, status;
        final long bytes, covered, length;

        Fetched(int heads, int gets, long bytes, long covered, long length, int status) {
            this.heads = heads;
            this.gets = gets;
            this.requests = heads + gets;
            this.bytes = bytes;
            this.covered = covered;
            this.length = length;
            this.status = status;
        }

        /** All of it went, from its start without a gap (a file of unknown length: something went). */
        boolean whole() {
            return gets > 0 && (length >= 0 ? covered >= length : covered > 0);
        }
    }

    private final InetAddress client;
    private final String token;
    private final List<Entry> entries = new CopyOnWriteArrayList<>();
    private final ServerSocket server;
    private int connections;

    /** The servers open now, by token: a link of this phone's own is read from them (readOwn). */
    // ConcurrentHashMap, not Map: Map.remove(key, value) is from Android 7, ConcurrentHashMap's from the start
    private static final java.util.concurrent.ConcurrentHashMap<String, ShareServer> OPEN =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Listens on {@code bind} (the address this phone has towards {@code client}), on a port of its own. */
    ShareServer(InetAddress bind, InetAddress client) throws IOException {
        this.client = client;
        byte[] t = new byte[16];
        new SecureRandom().nextBytes(t);
        token = Pairing.hex(t);
        server = new ServerSocket(0, 8, bind);
        OPEN.put(token, this);
        Thread accept = new Thread(this::acceptLoop, "luch-share-http");
        accept.setDaemon(true);
        accept.start();
    }

    /**
     * Whether a fetch from {@code from} is the receiver's: its control address, IPv4 or link-local IPv6 exactly, a
     * global IPv6 one by its /64 (it may fetch from a temporary address of its own, PROTOCOL.md 2).
     */
    boolean accepts(InetAddress from) {
        return Address.samePeer(from, client);
    }

    int port() {
        return server.getLocalPort();
    }

    /** Offers {@code s}; the link the receiver fetches it at, on this phone's {@code host}. */
    String share(Source s, String mime, String name, String host) {
        return share(s, mime, name, host, null);
    }

    /** As {@link #share(Source, String, String, String)}, saying {@code features} as its DLNA contentFeatures. */
    String share(Source s, String mime, String name, String host, String features) {
        return base(new Entry(s, mime, null, features), host) + pathName(name);
    }

    /** What the receiver fetched of {@code url} (one this server gave); null for any other link. */
    Fetched fetched(String url) {
        if (url == null) return null;
        int slash = url.indexOf('/', url.indexOf("://") + 3);
        Entry e = slash < 0 ? null : find(url.substring(slash));
        if (e == null || e.tree != null) return null;
        synchronized (e) {
            return new Fetched(e.heads, e.gets, e.bytes, e.covered, e.length, e.status);
        }
    }

    /** Counts {@code url}'s fetches from now on: a photo shown again reuses its link. */
    void restart(String url) {
        if (url == null) return;
        int slash = url.indexOf('/', url.indexOf("://") + 3);
        Entry e = slash < 0 ? null : find(url.substring(slash));
        if (e == null || e.tree != null) return;
        synchronized (e) {
            e.heads = 0;
            e.gets = 0;
            e.bytes = 0;
            e.covered = 0;
            e.status = 0;
        }
    }

    /** Offers the files of {@code t}; the link of their folder (ending in /), on this phone's {@code host}. */
    String share(Tree t, String host) {
        return base(new Entry(null, null, t, null), host);
    }

    private synchronized String base(Entry e, String host) {
        entries.add(e);
        int n = entries.size() - 1;
        // IPv6 in brackets, never a zone: it names this phone's interface, nothing to the receiver (PROTOCOL.md 2)
        String at = Address.linkHost(host);
        return "http://" + (at != null ? at : host) + ":" + port() + "/" + token + "/" + n + "/";
    }

    /** The name in a link: what the receiver may show, or guess the type from; nothing that breaks a URL. */
    static String pathName(String name) {
        StringBuilder b = new StringBuilder();
        for (char c : (name == null ? "" : name).toCharArray()) {
            b.append(Character.isLetterOrDigit(c) && c < 128 || c == '.' || c == '-' || c == '_' ? c : '_');
        }
        String s = b.length() > 80 ? b.substring(b.length() - 80) : b.toString();
        return s.isEmpty() ? "file" : s;
    }

    /**
     * The bytes behind {@code url}, a link one of this phone's open servers gave out (what AirPlay's {@code PUT /photo}
     * carries itself), read here and not over HTTP, where only the receiver's address is let in. At most {@code max}
     * bytes: {@link TooBig} beyond. IOException for a link that is not one of them (gone, another phone's).
     */
    static byte[] readOwn(String url, int max) throws IOException {
        Source src = sourceOf(url);
        long n = src.length();
        if (n > max) throw new TooBig(n);
        try (InputStream in = src.open(0)) {
            if (n >= 0) {
                byte[] b = new byte[(int) n];
                int at = 0;
                for (int k; at < b.length && (k = in.read(b, at, b.length - at)) > 0; ) at += k;
                if (at < b.length) throw new IOException("short: " + at + " of " + n + " bytes");
                return b;
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(1 << 16);
            byte[] buf = new byte[1 << 16];
            for (int k; (k = in.read(buf)) > 0; ) {
                if (out.size() + k > max) throw new TooBig(-1);
                out.write(buf, 0, k);
            }
            return out.toByteArray();
        }
    }

    /**
     * What one of this phone's own links serves, read here without the network: a file a TV's screen stream is made
     * from on the phone (ScreenPlay), whose TV fetches nothing.
     */
    static Source sourceOf(String url) throws IOException {
        String path;
        try {
            path = new java.net.URI(url).getRawPath();
        } catch (java.net.URISyntaxException | NullPointerException e) {
            throw new IOException("not a link: " + e.getMessage());
        }
        String[] p = path == null ? new String[0] : path.split("/");
        ShareServer srv = p.length > 1 ? OPEN.get(p[1]) : null;
        Entry e = srv == null ? null : srv.find(path);
        if (e == null || e.source == null) throw new IOException("not a link of this phone's");
        return e.source;
    }

    /** More than was asked for at most; its length when known, else -1. */
    static final class TooBig extends IOException {
        final long length;

        TooBig(long length) {
            super("too big" + (length >= 0 ? " (" + length / (1 << 20) + " MB)" : ""));
            this.length = length;
        }
    }

    @Override
    public void close() {
        OPEN.remove(token, this);
        try {
            server.close();
        } catch (IOException ignored) {
            // closed already
        }
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            Socket c;
            try {
                c = server.accept();
            } catch (IOException e) {
                return;
            }
            synchronized (this) {
                if (connections >= MAX_CONNECTIONS) {
                    closeQuietly(c);
                    continue;
                }
                connections++;
            }
            Thread t = new Thread(() -> {
                try {
                    serve(c);
                } finally {
                    synchronized (this) {
                        connections--;
                    }
                }
            }, "luch-share-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    /** DLNA's words for a file served (7.4.1.3.17): byte seeks, streaming; a picture: interactive, no seeks. */
    static final String DLNA_STREAM = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    static final String DLNA_PHOTO = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00D00000000000000000000000000000";
    private static final String CORS = "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n"
            + "Access-Control-Allow-Headers: Range, Content-Type, Origin, Accept\r\nAccess-Control-Max-Age: 600\r\n";

    private void serve(Socket c) {
        try (Socket s = c) {
            // only the receiver this was shared with: its control address, or for a global IPv6 one its /64 (it may
            // fetch from a temporary address of its own, PROTOCOL.md 2)
            if (!accepts(s.getInetAddress())) return;
            s.setSoTimeout(10_000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String request = line(in);
            String range = null, transferMode = null;
            boolean dlnaFeatures = false, origin = false;
            for (String h; (h = line(in)) != null && !h.isEmpty(); ) {
                int colon = h.indexOf(':');
                if (colon <= 0) continue;
                String name = h.substring(0, colon).trim(), value = h.substring(colon + 1).trim();
                if (name.equalsIgnoreCase("range")) range = value;
                else if (name.equalsIgnoreCase("getcontentFeatures.dlna.org")) dlnaFeatures = "1".equals(value);
                else if (name.equalsIgnoreCase("transferMode.dlna.org")) transferMode = value;
                else if (name.equalsIgnoreCase("origin")) origin = true;
            }
            OutputStream out = s.getOutputStream();
            String[] parts = request == null ? new String[0] : request.split(" ");
            if (parts.length > 0 && parts[0].equals("OPTIONS")) {
                // a Chromecast's page asks before it fetches with a Range (everything here is behind a token anyway)
                out.write(status(204, "No Content").append(CORS).append("Content-Length: 0\r\n\r\n").toString()
                        .getBytes(StandardCharsets.US_ASCII));
                return;
            }
            boolean head = parts.length > 0 && parts[0].equals("HEAD");
            Entry e = parts.length > 1 && (head || parts[0].equals("GET")) ? find(parts[1]) : null;
            if (e != null && e.tree != null) {
                try {
                    e = made(e.tree, parts[1]);
                } catch (NotYet later) {
                    // not made yet (a film's subtitles still being read): the receiver asks again
                    out.write(status(503, "Service Unavailable").append("Retry-After: 5\r\nContent-Length: 0\r\n\r\n")
                            .toString().getBytes(StandardCharsets.US_ASCII));
                    return;
                }
            }

            if (e == null) {
                out.write(status(404, "Not Found").append("Content-Length: 0\r\n\r\n").toString()
                        .getBytes(StandardCharsets.US_ASCII));
                return;
            }
            long size = e.source.length();
            synchronized (e) {
                if (head) e.heads++;
                else e.gets++;
            }
            if (size >= 0) e.length = size;
            long start = 0, end = size - 1;
            StringBuilder h = status(200, "OK");
            if (range != null && size >= 0) {
                long[] r = parseRange(range, size);
                if (r == null) {
                    out.write(status(416, "Range Not Satisfiable").append("Content-Range: bytes */").append(size)
                            .append("\r\nContent-Length: 0\r\n\r\n").toString().getBytes(StandardCharsets.US_ASCII));
                    return;
                }
                start = r[0];
                end = r[1];
                h = status(206, "Partial Content").append("Content-Range: bytes ").append(start).append('-')
                        .append(end).append('/').append(size).append("\r\n");
            }
            h.append("Content-Type: ").append(e.mime).append("\r\n");
            if (size >= 0) h.append("Accept-Ranges: bytes\r\nContent-Length: ").append(end - start + 1).append("\r\n");
            // DLNA TVs that ask (as luchd answers them): many will not play, or not seek, a link that does not say. A
            // picture says it whether asked or not: LG's renderers ask nothing and show black for what they cannot place.
            boolean picture = e.mime.startsWith("image/");
            if (dlnaFeatures || picture) {
                h.append("contentFeatures.dlna.org: ").append(e.features != null ? e.features : picture ? DLNA_PHOTO
                                : e.mime.toLowerCase(Locale.ROOT).contains("mpegurl") ? Dlna.DLNA_PLAYLIST : DLNA_STREAM)
                        .append("\r\n");
            }
            if (picture) {
                h.append("transferMode.dlna.org: Interactive\r\n");   // a picture is always that, whatever is asked
            } else if (transferMode != null && transferMode.matches("[A-Za-z]{1,32}")) {
                h.append("transferMode.dlna.org: ").append(transferMode).append("\r\n");
            }
            if (origin) {
                h.append("Access-Control-Allow-Origin: *\r\n")
                        .append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n");
            }
            out.write(h.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
            if (head) return;
            long left = size >= 0 ? end - start + 1 : Long.MAX_VALUE;
            long pos = start;
            try (InputStream src = e.source.open(start)) {
                byte[] buf = new byte[64 * 1024];
                while (left > 0) {
                    int n = src.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) break;
                    out.write(buf, 0, n);
                    e.sent(pos, n);
                    pos += n;
                    left -= n;
                }
            }
            out.flush();
            synchronized (e) {
                e.status = range != null && size >= 0 ? 206 : 200;   // all of what was asked went
            }
        } catch (IOException e) {
            // the receiver let go (a seek ends the request before): nothing to do
        }
    }

    /** A file of a {@link Tree} not made yet: answered 503, to be asked for again. */
    static final class NotYet extends IOException {
        NotYet(String why) {
            super(why);
        }
    }

    /**
     * The file of {@code tree} a request's path names, as an entry of its bytes; null when there is none; NotYet when
     * it is not made yet.
     */
    private static Entry made(Tree tree, String path) throws NotYet {
        String[] p = path.split("\\?", 2)[0].split("/", 4);
        if (p.length < 4 || p[3].isEmpty() || p[3].contains("..")) return null;
        byte[] b;
        try {
            b = tree.get(p[3]);
        } catch (NotYet ex) {
            throw ex;
        } catch (IOException ex) {
            return null;
        }
        if (b == null) return null;
        Source s = new Source() {
            @Override
            public long length() {
                return b.length;
            }

            @Override
            public InputStream open(long from) {
                java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(b);
                in.skip(from);
                return in;
            }
        };
        return new Entry(s, tree.type(p[3]), null, null);
    }

    /** The entry at {@code /<token>/<n>[/name]}, null for anything else. */
    private Entry find(String path) {
        String[] p = path.split("/");
        if (p.length < 3 || !p[0].isEmpty() || !token.equals(p[1])) return null;
        try {
            int n = Integer.parseInt(p[2]);
            return n >= 0 && n < entries.size() ? entries.get(n) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static StringBuilder status(int code, String reason) {
        return new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason)
                .append("\r\nConnection: close\r\n");
    }

    /**
     * {@code bytes=a-b}, {@code bytes=a-} or {@code bytes=-n} of something {@code size} long: the first and last byte,
     * or null when it cannot be served (luchd's cast::parse_range, the same answers).
     */
    static long[] parseRange(String r, long size) {
        String spec = r.trim();
        if (!spec.startsWith("bytes=") || size <= 0) return null;
        spec = spec.substring(6);
        int comma = spec.indexOf(',');
        if (comma >= 0) spec = spec.substring(0, comma);
        spec = spec.trim();
        int dash = spec.indexOf('-');
        if (dash < 0) return null;
        String a = spec.substring(0, dash), b = spec.substring(dash + 1);
        long start, end;
        try {
            if (a.isEmpty()) {
                start = Math.max(0, size - Long.parseLong(b));
                end = size - 1;
            } else {
                start = Long.parseLong(a);
                end = b.isEmpty() ? size - 1 : Math.min(Long.parseLong(b), size - 1);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return start <= end && start < size && start >= 0 ? new long[]{start, end} : null;
    }

    /** One header line in ASCII, at most 8 KiB; null at the end. */
    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != -1; ) {
            if (c == '\n') return b.toString();
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) throw new IOException("header too long");
        }
        return b.length() == 0 ? null : b.toString();
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // closed already
        }
    }

    /** "video/mp4" for "clip.MP4": the type by the name's extension, "" when unknown (luchd's cast::mime_of). */
    static String mimeOf(String name) {
        String path = name == null ? "" : name;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int hash = path.indexOf('#');
        if (hash >= 0) path = path.substring(0, hash);
        path = path.substring(path.lastIndexOf('/') + 1);
        int dot = path.lastIndexOf('.');
        String ext = dot < 0 ? "" : path.substring(dot + 1).toLowerCase(Locale.ROOT);
        switch (ext) {
            case "mp4": case "m4v": case "mov": return "video/mp4";
            case "mkv": return "video/x-matroska";
            case "webm": return "video/webm";
            case "ts": case "m2ts": case "mts": return "video/mp2t";
            case "avi": return "video/x-msvideo";
            case "flv": return "video/x-flv";
            case "wmv": case "asf": return "video/x-ms-asf";
            case "mpg": case "mpeg": case "vob": return "video/mpeg";
            case "ogv": return "video/ogg";
            case "3gp": return "video/3gpp";
            case "m3u8": return "application/vnd.apple.mpegurl";
            case "mpd": return "application/dash+xml";
            case "mp3": return "audio/mpeg";
            case "m4a": case "m4b": return "audio/mp4";
            case "aac": return "audio/aac";
            case "ogg": case "oga": case "opus": return "audio/ogg";
            case "flac": return "audio/flac";
            case "wav": return "audio/wav";
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "bmp": return "image/bmp";
            case "heic": case "heif": return "image/heif";
            case "avif": return "image/avif";
            case "pdf": return "application/pdf";
            case "ppt": return "application/vnd.ms-powerpoint";
            case "pptx": return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "odp": return "application/vnd.oasis.opendocument.presentation";
            case "doc": return "application/msword";
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "odt": return "application/vnd.oasis.opendocument.text";
            case "xls": return "application/vnd.ms-excel";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ods": return "application/vnd.oasis.opendocument.spreadsheet";
            default: return "";
        }
    }
}
