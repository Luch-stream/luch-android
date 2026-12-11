// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

public class ShareServerTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    /** The same answers as luchd's cast::tests::ranges, so both senders serve a seek alike. */
    @Test
    public void rangesAsLuchd() {
        assertArrayEquals(new long[]{0, 99}, ShareServer.parseRange("bytes=0-", 100));
        assertArrayEquals(new long[]{10, 19}, ShareServer.parseRange("bytes=10-19", 100));
        assertArrayEquals(new long[]{90, 99}, ShareServer.parseRange("bytes=90-200", 100));
        assertArrayEquals(new long[]{90, 99}, ShareServer.parseRange("bytes=-10", 100));
        assertNull(ShareServer.parseRange("bytes=100-", 100));
        assertNull(ShareServer.parseRange("bytes=5-1", 100));
        assertNull(ShareServer.parseRange("items=0-1", 100));
        assertArrayEquals(new long[]{0, 4}, ShareServer.parseRange("bytes=0-4, 10-20", 100));
        assertNull(ShareServer.parseRange("bytes=0-", 0));
    }

    private static byte[] data() {
        byte[] d = new byte[200_000];
        for (int i = 0; i < d.length; i++) d[i] = (byte) (i * 31 + 7);
        return d;
    }

    private static ShareServer.Source source(byte[] d, boolean knownLength) {
        return new ShareServer.Source() {
            @Override
            public long length() {
                return knownLength ? d.length : -1;
            }

            @Override
            public InputStream open(long from) {
                return new ByteArrayInputStream(d, (int) from, d.length - (int) from);
            }
        };
    }

    /** The head and the body of one request. */
    private static final class Answer {
        final String head;
        final byte[] body;

        Answer(String head, byte[] body) {
            this.head = head;
            this.body = body;
        }
    }

    private static Answer get(int port, String method, String path, String range) throws IOException {
        return get(LOOPBACK, port, method, path, range);
    }

    private static Answer get(InetAddress at, int port, String method, String path, String range) throws IOException {
        try (Socket s = new Socket(at, port)) {
            OutputStream o = s.getOutputStream();
            o.write((method + " " + path + " HTTP/1.1\r\nHost: x\r\n" + (range == null ? "" : "Range: " + range + "\r\n")
                    + "\r\n").getBytes(StandardCharsets.US_ASCII));
            o.flush();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
            byte[] b = all.toByteArray();
            int split = 0;
            for (int i = 0; i + 3 < b.length; i++) {
                if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') {
                    split = i + 4;
                    break;
                }
            }
            return new Answer(new String(b, 0, split, StandardCharsets.US_ASCII),
                    Arrays.copyOfRange(b, split, b.length));
        }
    }

    private static String path(String url) {
        return url.substring(url.indexOf('/', "http://".length()));
    }

    @Test
    public void servesWholeFilesAndRanges() throws Exception {
        byte[] d = data();
        try (ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(source(d, true), "video/mp4", "Holiday clip.mp4", "127.0.0.1");
            assertTrue(url, url.startsWith("http://127.0.0.1:" + srv.port() + "/"));
            assertTrue(url, url.endsWith("/0/Holiday_clip.mp4"));

            Answer all = get(srv.port(), "GET", path(url), null);
            assertTrue(all.head, all.head.startsWith("HTTP/1.1 200 OK\r\n"));
            assertTrue(all.head, all.head.contains("Content-Type: video/mp4\r\n"));
            assertTrue(all.head, all.head.contains("Accept-Ranges: bytes\r\n"));
            assertTrue(all.head, all.head.contains("Content-Length: 200000\r\n"));
            assertArrayEquals(d, all.body);

            Answer part = get(srv.port(), "GET", path(url), "bytes=150000-150009");
            assertTrue(part.head, part.head.startsWith("HTTP/1.1 206 Partial Content\r\n"));
            assertTrue(part.head, part.head.contains("Content-Range: bytes 150000-150009/200000\r\n"));
            assertTrue(part.head, part.head.contains("Content-Length: 10\r\n"));
            assertArrayEquals(Arrays.copyOfRange(d, 150000, 150010), part.body);

            Answer tail = get(srv.port(), "GET", path(url), "bytes=-5");
            assertArrayEquals(Arrays.copyOfRange(d, d.length - 5, d.length), tail.body);

            Answer open = get(srv.port(), "GET", path(url), "bytes=199990-");
            assertTrue(open.head, open.head.contains("Content-Range: bytes 199990-199999/200000\r\n"));
            assertEquals(10, open.body.length);

            Answer bad = get(srv.port(), "GET", path(url), "bytes=300000-");
            assertTrue(bad.head, bad.head.startsWith("HTTP/1.1 416 "));
            assertTrue(bad.head, bad.head.contains("Content-Range: bytes */200000\r\n"));

            Answer head = get(srv.port(), "HEAD", path(url), null);
            assertTrue(head.head, head.head.contains("Content-Length: 200000\r\n"));
            assertEquals(0, head.body.length);
        }
    }

    @Test
    public void aConversionsFilesAreMadeAsTheyAreAsked() throws Exception {
        List<String> asked = new java.util.ArrayList<>();
        ShareServer.Tree t = new ShareServer.Tree() {
            @Override
            public byte[] get(String path) throws IOException {
                asked.add(path);
                if (path.equals("index.m3u8")) return "#EXTM3U\n".getBytes(StandardCharsets.US_ASCII);
                if (path.equals("a1/3.m4s")) return new byte[]{1, 2, 3, 4};
                throw new IOException("no such file");
            }

            @Override
            public String type(String path) {
                return path.endsWith(".m3u8") ? Convert.HLS : "video/mp4";
            }
        };
        try (ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String base = srv.share(t, "127.0.0.1");
            assertTrue(base, base.endsWith("/0/"));
            Answer pl = get(srv.port(), "GET", path(base) + "index.m3u8", null);
            assertTrue(pl.head, pl.head.contains("Content-Type: application/vnd.apple.mpegurl\r\n"));
            assertEquals("#EXTM3U\n", new String(pl.body, StandardCharsets.US_ASCII));
            Answer piece = get(srv.port(), "GET", path(base) + "a1/3.m4s", "bytes=1-2");
            assertTrue(piece.head, piece.head.startsWith("HTTP/1.1 206 "));
            assertArrayEquals(new byte[]{2, 3}, piece.body);
            assertTrue(get(srv.port(), "GET", path(base) + "9.m4s", null).head.startsWith("HTTP/1.1 404 "));
            assertTrue(get(srv.port(), "GET", path(base) + "../x", null).head.startsWith("HTTP/1.1 404 "));
            assertTrue(get(srv.port(), "GET", path(base), null).head.startsWith("HTTP/1.1 404 "));
            assertEquals(java.util.Arrays.asList("index.m3u8", "a1/3.m4s", "9.m4s"), asked);
        }
    }

    @Test
    public void wrongTokenOrIndexIsNotFound() throws Exception {
        try (ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(source(data(), true), "image/jpeg", "a.jpg", "127.0.0.1");
            String token = path(url).split("/")[1];
            assertTrue(get(srv.port(), "GET", "/" + token + "/1", null).head.startsWith("HTTP/1.1 404 "));
            assertTrue(get(srv.port(), "GET", "/0123456789abcdef0123456789abcdef/0", null).head.startsWith("HTTP/1.1 404 "));
            assertTrue(get(srv.port(), "GET", "/", null).head.startsWith("HTTP/1.1 404 "));
            assertTrue(get(srv.port(), "POST", path(url), null).head.startsWith("HTTP/1.1 404 "));
            // the photo receiver's plain GET of /<token>/<n>, without a name
            assertTrue(get(srv.port(), "GET", "/" + token + "/0", null).head.startsWith("HTTP/1.1 200 "));
        }
    }

    /**
     * Over IPv6 (PROTOCOL.md 2): the link names this phone in brackets without its zone, and the receiver's fetch is
     * taken from its control address.
     */
    @Test
    public void overIpv6() throws Exception {
        InetAddress v6 = InetAddress.getByName("::1");
        try (ShareServer srv = new ShareServer(v6, v6)) {
            String url = srv.share(source(data(), true), "image/jpeg", "a.jpg", "fe80::1c2b:3cff:fe4d:5e6f%wlan0");
            assertTrue(url, url.startsWith("http://[fe80::1c2b:3cff:fe4d:5e6f]:" + srv.port() + "/"));
            assertTrue(srv.share(source(data(), true), "image/jpeg", "b.jpg", "2001:db8:0:0:0:0:0:20")
                    .startsWith("http://[2001:db8::20]:" + srv.port() + "/"));
            Answer a = get(v6, srv.port(), "GET", path(url), null);
            assertTrue(a.head, a.head.startsWith("HTTP/1.1 200 OK\r\n"));
        }
        // a global receiver: its /64; a link-local one: that address alone; IPv4: that address alone
        try (ShareServer srv = new ShareServer(v6, InetAddress.getByName("2001:db8:0:1::20"))) {
            assertTrue(srv.accepts(InetAddress.getByName("2001:db8:0:1::20")));
            assertTrue(srv.accepts(InetAddress.getByName("2001:db8:0:1:1c2b:3cff:fe4d:5e6f")));
            assertFalse(srv.accepts(InetAddress.getByName("2001:db8:0:2::20")));
            assertFalse(srv.accepts(InetAddress.getByName("192.168.1.20")));
        }
        try (ShareServer srv = new ShareServer(v6, InetAddress.getByName("fe80::20"))) {
            assertTrue(srv.accepts(InetAddress.getByName("fe80::20")));
            assertFalse(srv.accepts(InetAddress.getByName("fe80::21")));
        }
        try (ShareServer srv = new ShareServer(v6, InetAddress.getByName("192.168.1.20"))) {
            assertTrue(srv.accepts(InetAddress.getByName("192.168.1.20")));
            assertTrue(srv.accepts(InetAddress.getByAddress(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1,
                    (byte) 192, (byte) 168, 1, 20})));
            assertFalse(srv.accepts(InetAddress.getByName("192.168.1.21")));
        }
    }

    /** Only the receiver it was shared with gets anything: anyone else is closed on without an answer. */
    @Test
    public void otherAddressesGetNothing() throws Exception {
        try (ShareServer srv = new ShareServer(LOOPBACK, InetAddress.getByName("192.0.2.7"))) {
            String url = srv.share(source(data(), true), "image/jpeg", "a.jpg", "127.0.0.1");
            try {
                Answer a = get(srv.port(), "GET", path(url), null);
                assertEquals("", a.head);
                assertEquals(0, a.body.length);
            } catch (java.net.SocketException reset) {
                // closed before the request was read: nothing either
            }
        }
    }

    /** A source of unknown length (a relayed link) is sent whole, ranges or not, and ends with the connection. */
    @Test
    public void unknownLengthIsStreamedWhole() throws Exception {
        byte[] d = data();
        try (ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(source(d, false), "application/pdf", "talk.pdf", "127.0.0.1");
            Answer a = get(srv.port(), "GET", path(url), "bytes=10-20");
            assertTrue(a.head, a.head.startsWith("HTTP/1.1 200 OK\r\n"));
            assertTrue(a.head, !a.head.contains("Content-Length"));
            assertArrayEquals(d, a.body);
        }
    }

    @Test
    public void namesInLinksAreSafe() {
        assertEquals("IMG_2024.jpg", ShareServer.pathName("IMG_2024.jpg"));
        assertEquals("___.mp4", ShareServer.pathName("?#/.mp4"));
        assertEquals("file", ShareServer.pathName(""));
        assertEquals("_________.pdf", ShareServer.pathName("Презентац.pdf"));
        assertEquals(80, ShareServer.pathName(new String(new char[200]).replace('\0', 'a')).length());
    }

    @Test
    public void typesByName() {
        assertEquals("video/mp4", ShareServer.mimeOf("clip.MOV"));
        assertEquals("audio/mpeg", ShareServer.mimeOf("https://example.com/song.mp3?x=1#t"));
        assertEquals("application/vnd.apple.mpegurl", ShareServer.mimeOf("https://example.com/live/index.m3u8"));
        assertEquals("application/pdf", ShareServer.mimeOf("slides.pdf"));
        assertEquals("", ShareServer.mimeOf("https://example.com/watch"));
        assertEquals("", ShareServer.mimeOf(null));
    }
    /**
     * A picture for a DLNA TV says what it is whether or not the TV asked (LG's renderers ask nothing and show black
     * for an answer they cannot place): its contentFeatures (the profile of a JPEG made to fit), Interactive.
     */
    @Test
    public void aPictureAlwaysSaysItsDlnaFeatures() throws Exception {
        byte[] d = data();
        try (ShareServer server = new ShareServer(LOOPBACK, LOOPBACK)) {
            String fitted = server.share(source(d, true), "image/jpeg", "a.jpg", "127.0.0.1",
                    PhotoFit.features("JPEG_LRG"));
            String plain = server.share(source(d, true), "image/png", "b.png", "127.0.0.1");
            String video = server.share(source(d, true), "video/mp4", "c.mp4", "127.0.0.1");
            Answer f = get(server.port(), "HEAD", path(fitted), null);
            assertTrue(f.head, f.head.contains("contentFeatures.dlna.org: " + PhotoFit.features("JPEG_LRG") + "\r\n"));
            assertTrue(f.head, f.head.contains("transferMode.dlna.org: Interactive\r\n"));
            assertTrue(f.head, f.head.contains("Content-Length: " + d.length + "\r\n"));
            Answer p = get(server.port(), "GET", path(plain), null);
            assertTrue(p.head, p.head.contains("contentFeatures.dlna.org: " + ShareServer.DLNA_PHOTO + "\r\n"));
            assertTrue(p.head, p.head.contains("transferMode.dlna.org: Interactive\r\n"));
            Answer v = get(server.port(), "GET", path(video), null);
            assertFalse(v.head, v.head.contains("transferMode.dlna.org"));   // a video only when asked, as before
        }
    }

    /** What the TV fetched of a link, so a black picture can be told apart: never fetched, cut short, or all of it. */
    @Test
    public void whatTheTvFetchedIsCounted() throws Exception {
        byte[] d = data();
        try (ShareServer server = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = server.share(source(d, true), "image/jpeg", "a.jpg", "127.0.0.1", PhotoFit.features("JPEG_LRG"));
            ShareServer.Fetched none = server.fetched(url);
            assertEquals(0, none.requests);
            assertFalse(none.whole());
            get(server.port(), "HEAD", path(url), null);
            get(server.port(), "GET", path(url), null);
            ShareServer.Fetched all = until(server, url);
            assertEquals(2, all.requests);
            assertEquals(d.length, all.bytes);
            assertTrue(all.whole());
            assertNull(server.fetched("http://127.0.0.1:1/nothing/0/x"));
        }
    }

    private static ShareServer.Fetched until(ShareServer server, String url) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            ShareServer.Fetched f = server.fetched(url);
            if (f.whole()) return f;
            Thread.sleep(20);
        }
        return server.fetched(url);
    }


    /**
     * A show's fetch is counted from its start (a photo shown again reuses its link): HEAD apart, and "whole" only for
     * bytes that cover the file from its start, not two fetches of its first half.
     */
    @Test
    public void aShowsFetchIsCountedFromItsStartAndCoversTheFile() throws Exception {
        byte[] d = data();
        try (ShareServer server = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = server.share(source(d, true), "image/jpeg", "a.jpg", "127.0.0.1", PhotoFit.features("JPEG_LRG"));
            get(server.port(), "GET", path(url), null);
            until(server, url);
            server.restart(url);
            ShareServer.Fetched again = server.fetched(url);
            assertEquals(0, again.requests);
            assertFalse(again.whole());
            get(server.port(), "HEAD", path(url), null);
            get(server.port(), "GET", path(url), "bytes=0-99999");
            get(server.port(), "GET", path(url), "bytes=0-99999");
            Thread.sleep(200);
            ShareServer.Fetched half = server.fetched(url);
            assertEquals(1, half.heads);
            assertEquals(2, half.gets);
            assertEquals(100_000, half.covered);
            assertFalse("twice the first half is not the whole", half.whole());
            get(server.port(), "GET", path(url), "bytes=100000-");
            assertTrue(until(server, url).whole());
        }
    }
}
