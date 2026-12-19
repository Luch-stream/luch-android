// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

/** The phone's page on a TV's report form (PROTOCOL.md 6c): what its token opens, and only that. */
public class ReportPageTest {
    private File dir;
    private ReportPage page;
    private final AtomicInteger changes = new AtomicInteger();

    @Before
    public void open() throws IOException {
        dir = new File(Files.createTempDirectory("luch-page").toFile(), "report");
        page = new ReportPage(dir, 0, changes::incrementAndGet);
    }

    @After
    public void close() {
        page.close();
    }

    /** One request: the status line's code and the body. */
    private Object[] request(String head, byte[] body) throws IOException {
        try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), page.port())) {
            OutputStream out = s.getOutputStream();
            out.write(head.getBytes(StandardCharsets.UTF_8));
            if (body != null) out.write(body);
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            String all = new String(b.toByteArray(), StandardCharsets.UTF_8);
            int code = Integer.parseInt(all.substring(9, 12));
            return new Object[]{code, all.substring(all.indexOf("\r\n\r\n") + 4), all};
        }
    }

    private Object[] put(String name, byte[] body) throws IOException {
        return request("PUT " + page.path() + "file?name=" + name + " HTTP/1.1\r\nHost: x\r\nContent-Length: "
                + body.length + "\r\n\r\n", body);
    }

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 13, 'I', 'H'};

    @Test
    public void theTokenServesThePage() throws IOException {
        Object[] r = request("GET " + page.path() + " HTTP/1.1\r\nHost: x\r\n\r\n", null);
        assertEquals(200, r[0]);
        assertTrue(((String) r[1]).contains("<script src=\"page.js\">"));
        assertTrue("no referrer: the token is in the address", ((String) r[2]).contains("Referrer-Policy: no-referrer"));
        assertEquals(200, request("GET " + page.path() + "page.js HTTP/1.1\r\n\r\n", null)[0]);
        assertTrue(page.url("192.168.1.5").matches("http://192\\.168\\.1\\.5:\\d+/r/[A-Za-z0-9_-]{22}/"));
    }

    @Test
    public void anyOtherPathOrTokenIsNotFound() throws IOException {
        assertEquals(404, request("GET / HTTP/1.1\r\n\r\n", null)[0]);
        assertEquals(404, request("GET /r/AAAAAAAAAAAAAAAAAAAAAA/ HTTP/1.1\r\n\r\n", null)[0]);
        assertEquals(404, request("GET " + page.path() + "../etc/passwd HTTP/1.1\r\n\r\n", null)[0]);
        assertEquals(404, request("DELETE " + page.path() + "file HTTP/1.1\r\n\r\n", null)[0]);
        String other = page.path().substring(0, page.path().length() - 2) + "x/";
        assertEquals(404, request("PUT " + other + "file?name=a.png HTTP/1.1\r\nContent-Length: 14\r\n\r\n", PNG)[0]);
        assertTrue(page.files().isEmpty());
    }

    @Test
    public void textJoinsTheForm() throws IOException {
        byte[] t = "  The sound lags on the second HDMI  ".getBytes(StandardCharsets.UTF_8);
        assertEquals(201, request("POST " + page.path() + "text HTTP/1.1\r\nContent-Length: " + t.length + "\r\n\r\n", t)[0]);
        assertEquals(Collections.singletonList("The sound lags on the second HDMI"), page.takeTexts());
        assertTrue("taken once", page.takeTexts().isEmpty());
        assertEquals(1, changes.get());
        byte[] big = new byte[ReportPage.TEXT_MAX + 1];
        assertEquals(413, request("POST " + page.path() + "text HTTP/1.1\r\nContent-Length: " + big.length + "\r\n\r\n", big)[0]);
    }

    @Test
    public void filesAreKeptUnderSafeNamesByWhatTheyAre() throws Exception {
        assertEquals(201, put("%D0%A4%D0%BE%D1%82%D0%BE.png", PNG)[0]);
        assertEquals(201, put("%D0%A4%D0%BE%D1%82%D0%BE.png", PNG)[0]);
        assertEquals(2, page.files().size());
        assertEquals("----.png", page.files().get(0).name);
        assertEquals("-----2.png", page.files().get(1).name);
        assertEquals("image/png", page.files().get(0).mime);
        assertArrayEquals(PNG, Files.readAllBytes(page.files().get(0).file.toPath()));
        ReportUpload.Attachment a = page.attachments().get(0);
        assertEquals(PNG.length, a.size());

        assertEquals(415, put("x.exe", "MZ\u0090\u0000 not a picture".getBytes(StandardCharsets.ISO_8859_1))[0]);
        assertEquals(411, request("PUT " + page.path() + "file?name=a.png HTTP/1.1\r\n\r\n", null)[0]);
        assertEquals(2, page.files().size());
        assertEquals("the refused one is not left behind", 2, dir.listFiles().length);
    }

    @Test
    public void aFileWhoseFirstBytesComeApartIsStillKnown() throws Exception {
        try (Socket s = new Socket(InetAddress.getByName("127.0.0.1"), page.port())) {
            s.setTcpNoDelay(true);
            OutputStream out = s.getOutputStream();
            out.write(("PUT " + page.path() + "file?name=p.png HTTP/1.1\r\nContent-Length: " + PNG.length
                    + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(PNG, 0, 3);
            out.flush();
            Thread.sleep(200);
            out.write(PNG, 3, PNG.length - 3);
            out.flush();
            byte[] head = new byte[12];
            int n = s.getInputStream().read(head);
            assertEquals("HTTP/1.1 201", new String(head, 0, n, StandardCharsets.US_ASCII));
        }
    }

    @Test
    public void theTextsTogetherHaveALimit() throws IOException {
        byte[] t = new byte[ReportPage.TEXT_MAX];
        java.util.Arrays.fill(t, (byte) 'a');
        for (int i = 0; i < ReportPage.TEXTS_MAX / ReportPage.TEXT_MAX; i++) {
            assertEquals(201, request("POST " + page.path() + "text HTTP/1.1\r\nContent-Length: " + t.length
                    + "\r\n\r\n", t)[0]);
        }
        assertEquals(413, request("POST " + page.path() + "text HTTP/1.1\r\nContent-Length: 1\r\n\r\n",
                new byte[]{'b'})[0]);
    }

    @Test
    public void overTheLimitsIsRefusedBeforeTheBytes() throws IOException {
        Object[] r = request("PUT " + page.path() + "file?name=a.mp4 HTTP/1.1\r\nContent-Length: "
                + (ReportFiles.UPLOAD_MAX + 1) + "\r\n\r\n", null);
        assertEquals(413, r[0]);
        assertTrue(((String) r[1]).contains("file_too_large"));
        for (int i = 0; i < ReportFiles.UPLOADS_MAX; i++) assertEquals(201, put("p.png", PNG)[0]);
        assertTrue(((String) put("p.png", PNG)[1]).contains("too_many_files"));
    }

    @Test
    public void closedItListensNoMoreAndKeepsNothing() throws Exception {
        assertEquals(201, put("p.png", PNG)[0]);
        page.close();
        assertFalse(dir.exists());
        try {
            Object[] r = request("GET " + page.path() + " HTTP/1.1\r\n\r\n", null);
            // The port was any free one: another test's server may have it by now. This page is not there.
            assertNotEquals("still listening", 200, r[0]);
        } catch (IOException expected) {
            // refused
        }
    }

    @Test
    public void onlyTheLocalNetwork() throws Exception {
        for (String a : new String[]{"127.0.0.1", "192.168.5.10", "10.1.2.3", "172.20.0.1", "169.254.1.1", "::1",
                "fe80::1", "fd12:3456::1"}) {
            assertTrue(a, ReportPage.lan(InetAddress.getByName(a)));
        }
        for (String a : new String[]{"8.8.8.8", "100.64.0.1", "2001:db8::1", "2a00:1450::1"}) {
            assertFalse(a, ReportPage.lan(InetAddress.getByName(a), new java.util.ArrayList<ReportPage.Prefix>()));
        }
        // an IPv6 network with global addresses: a phone in this device's own /64 is on the LAN, others are not
        java.util.List<ReportPage.Prefix> own = java.util.Arrays.asList(
                new ReportPage.Prefix(InetAddress.getByName("2001:db8:0:1::20"), 64),
                new ReportPage.Prefix(InetAddress.getByName("fe80::20"), 64));
        assertTrue(ReportPage.lan(InetAddress.getByName("2001:db8:0:1:1c2b:3cff:fe4d:5e6f"), own));
        assertFalse(ReportPage.lan(InetAddress.getByName("2001:db8:0:2::5"), own));
        assertFalse(ReportPage.lan(InetAddress.getByName("2a00:1450::1"), own));
        assertFalse(ReportPage.lan(InetAddress.getByName("8.8.8.8"), own));
    }

    @Test
    public void kindsAsLuchFilesTakesThem() {
        assertEquals("image/png", ReportPage.sniff(PNG, PNG.length));
        byte[] mp4 = "\0\0\0\u0018ftypmp42\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("video/mp4", ReportPage.sniff(mp4, mp4.length));
        byte[] m4a = "\0\0\0\u0018ftypM4A \0\0\0\0".getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("audio/mp4", ReportPage.sniff(m4a, m4a.length));
        byte[] amr = "#!AMR\n".getBytes(StandardCharsets.ISO_8859_1);
        assertNull(ReportPage.sniff(amr, amr.length));
    }
}
