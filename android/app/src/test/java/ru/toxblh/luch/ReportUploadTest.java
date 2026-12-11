// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * "Send to the developers": the one envelope a GlitchTip gets, byte for byte, against a local HTTP server. GlitchTip
 * (6.2 and 7.0 alike) reads an "attachment" item and throws it away, so all of the report, the voice too, is in the
 * event.
 */
public class ReportUploadTest {
    private static final String EVENT_ID = "0123456789abcdef0123456789abcdef";
    private static final String REPORT_ID = "fedcba9876543210fedcba9876543210";
    private static final Date NOW = new Date(1_800_000_000_123L);

    /** One request as the server saw it. */
    private static final class Seen {
        String method, path, auth, type;
        byte[] body;
    }

    private ServerSocket server;
    private Thread serving;
    private final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
    /** The answers, one per request in order: status and body. */
    private final List<Object[]> answers = Collections.synchronizedList(new ArrayList<>());

    /**
     * A small HTTP/1.1 server of our own, one request per connection (the JDK's HttpServer is not on the classpath
     * the Android unit tests compile against): enough to see the request as it went out.
     */
    @Before
    public void start() throws IOException {
        server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        serving = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket c = server.accept()) {
                    serve(c);
                } catch (IOException closed) {
                    // the test is over, or the client went away
                }
            }
        }, "test-http");
        serving.start();
    }

    private void serve(Socket c) throws IOException {
        InputStream in = c.getInputStream();
        Seen s = new Seen();
        String[] request = line(in).split(" ");
        s.method = request[0];
        s.path = request[1];
        int length = 0;
        for (String h; !(h = line(in)).isEmpty(); ) {
            int colon = h.indexOf(':');
            String name = h.substring(0, colon).trim().toLowerCase(Locale.ROOT), value = h.substring(colon + 1).trim();
            if (name.equals("x-sentry-auth")) s.auth = value;
            if (name.equals("content-type")) s.type = value;
            if (name.equals("content-length")) length = Integer.parseInt(value);
        }
        s.body = new byte[length];
        for (int off = 0, n; off < length; off += n) {
            n = in.read(s.body, off, length - off);
            if (n < 0) throw new IOException("cut short");
        }
        seen.add(s);
        Object[] a = answers.isEmpty() ? new Object[]{200, "{\"id\":\"" + EVENT_ID + "\"}"} : answers.remove(0);
        if ("drop".equals(a[0])) return;   // the connection lost before an answer
        byte[] body = ((String) a[1]).getBytes(StandardCharsets.UTF_8);
        OutputStream out = c.getOutputStream();
        out.write(("HTTP/1.1 " + a[0] + " X\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                + "\r\n" + (a.length > 2 && a[2] != null ? a[2] + "\r\n" : "") + "Connection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int ch; (ch = in.read()) != '\n'; ) {
            if (ch < 0) throw new IOException("cut short");
            if (ch != '\r') b.append((char) ch);
        }
        return b.toString();
    }

    @After
    public void stop() throws Exception {
        server.close();
        serving.join(2000);
    }

    private String dsn() {
        return "http://abc123@127.0.0.1:" + server.getLocalPort() + "/42";
    }

    /** A recording's worth of bytes, newlines and all, as MediaRecorder writes an MP4 with AAC. */
    private static byte[] voice(int size) {
        byte[] v = new byte[size];
        new Random(9).nextBytes(v);
        v[4] = 'f';
        v[5] = 't';
        v[6] = 'y';
        v[7] = 'p';
        v[100] = '\n';
        return v;
    }

    private static ReportUpload.Report report() {
        ReportUpload.Report r = new ReportUpload.Report();
        r.what = "The picture froze\nafter two minutes";
        r.about = "Luch problem report\nLuch: 0.4 (github, debug)\n";
        r.logs.put("luch.log", "2026-01-31 20:15:02.123+0100 I luch-video: started\n");
        r.logs.put("receiver-1.log", "2026-01-31 20:15:03.000+0100 I luch-control: hello from Receiver 1\n");
        r.tags.put("flavor", "github");
        r.tags.put("sdk", "34");
        r.tags.put("device", "Google Pixel 8");
        r.tags.put("role", "sender");
        r.tags.put("codec", "HEVC");
        r.version = "0.4";
        r.osVersion = "14";
        r.manufacturer = "Google";
        r.model = "Pixel 8";
        r.family = "phone";
        r.id = REPORT_ID;
        r.reports = "[{\"kind\":\"crash\",\"what\":\"render\"}]";
        return r;
    }

    /** An envelope cut as Sentry reads it: two header lines, then exactly "length" bytes, then a newline. */
    private static final class Envelope {
        final JSONObject header, item;
        final byte[] payload;

        Envelope(byte[] b) throws Exception {
            int a = indexOf(b, 0), c = indexOf(b, a + 1);
            header = new JSONObject(new String(b, 0, a, StandardCharsets.UTF_8));
            item = new JSONObject(new String(b, a + 1, c - a - 1, StandardCharsets.UTF_8));
            int len = item.getInt("length");
            assertEquals("payload, then one newline", c + 1 + len + 1, b.length);
            assertEquals('\n', b[b.length - 1]);
            payload = Arrays.copyOfRange(b, c + 1, c + 1 + len);
        }

        private static int indexOf(byte[] b, int from) {
            for (int i = from; i < b.length; i++) if (b[i] == '\n') return i;
            throw new AssertionError("no newline");
        }
    }

    @Test
    public void theReportGoesAsOneEventWithAllInIt() throws Exception {
        List<long[]> progress = new ArrayList<>();
        ReportUpload.Sent sent = new ReportUpload(ReportUpload.Dsn.parse(dsn()))
                .send(report(), EVENT_ID, NOW, (done, total) -> progress.add(new long[]{done, total}));
        assertEquals("the number is the report's, made when the form opened", "LUCH-FEDCBA98", sent.number);
        assertEquals(EVENT_ID, sent.eventId);
        assertEquals("no attachment envelope: GlitchTip would drop it and answer 200", 1, seen.size());

        Seen s = seen.get(0);
        assertEquals("POST", s.method);
        assertEquals("/api/42/envelope/", s.path);
        assertEquals("application/x-sentry-envelope", s.type);
        assertEquals("Sentry sentry_version=7, sentry_key=abc123, sentry_client=luch-android/0.4", s.auth);

        Envelope first = new Envelope(s.body);
        assertEquals(EVENT_ID, first.header.getString("event_id"));
        assertEquals("2027-01-15T08:00:00.123Z", first.header.getString("sent_at"));
        assertEquals("event", first.item.getString("type"));
        JSONObject e = new JSONObject(new String(first.payload, StandardCharsets.UTF_8));
        assertEquals(EVENT_ID, e.getString("event_id"));
        assertEquals("info", e.getString("level"));
        assertEquals("java", e.getString("platform"));
        assertEquals("luch-android@0.4", e.getString("release"));
        assertEquals("Problem report: The picture froze", e.getJSONObject("message").getString("formatted"));
        JSONObject tags = e.getJSONObject("tags");
        assertEquals("github", tags.getString("flavor"));
        assertEquals("34", tags.getString("sdk"));
        assertEquals("Google Pixel 8", tags.getString("device"));
        assertEquals("sender", tags.getString("role"));
        assertEquals("HEVC", tags.getString("codec"));
        assertFalse("no recording, no voice tag", tags.has("voice"));
        assertEquals("each attempt its own event id, the report's id in a tag", REPORT_ID, tags.getString("report"));
        assertEquals("Android", e.getJSONObject("contexts").getJSONObject("os").getString("name"));
        assertEquals("14", e.getJSONObject("contexts").getJSONObject("os").getString("version"));
        assertEquals("Pixel 8", e.getJSONObject("contexts").getJSONObject("device").getString("model"));
        JSONObject extra = e.getJSONObject("extra");
        assertEquals("The picture froze\nafter two minutes", extra.getString("what_happened"));
        assertEquals(report().about, extra.getString("about.txt"));
        assertEquals(report().logs.get("luch.log"), extra.getString("luch.log"));
        assertEquals(report().logs.get("receiver-1.log"), extra.getString("receiver-1.log"));
        assertEquals("the kept crash reports, once only in the zip", report().reports, extra.getString("reports.json"));
        assertFalse(extra.has("attachments"));

        long total = s.body.length;
        long[] last = progress.get(progress.size() - 1);
        assertEquals(total, last[0]);
        assertEquals(total, last[1]);
        for (int i = 1; i < progress.size(); i++) assertTrue(progress.get(i)[0] >= progress.get(i - 1)[0]);
    }

    @Test
    public void aRecordingOrAnyFileTravelsInsideTheEvent() throws Exception {
        ReportUpload.Report r = report();
        r.what = "";
        r.attachments.add(new ReportUpload.Attachment("voice.m4a", "audio/mp4", voice(150_000),
                "voice recording, 0:42"));
        new ReportUpload(ReportUpload.Dsn.parse(dsn())).send(r, EVENT_ID, NOW, (d, t) -> { });
        assertEquals(1, seen.size());
        JSONObject e = new JSONObject(new String(new Envelope(seen.get(0).body).payload, StandardCharsets.UTF_8));
        assertEquals("Problem report: (voice recording, 0:42)", e.getJSONObject("message").getString("formatted"));
        assertEquals("recorded", e.getJSONObject("tags").getString("voice"));
        JSONObject extra = e.getJSONObject("extra");
        JSONObject listed = extra.getJSONArray("attachments").getJSONObject(0);
        assertEquals("voice.m4a", listed.getString("name"));
        assertEquals("audio/mp4", listed.getString("mime"));
        assertEquals(150_000, listed.getInt("bytes"));
        assertEquals("voice recording, 0:42", listed.getString("title"));
        assertEquals(ReportUpload.FILE_PREFIX + "voice.m4a", listed.getString("key"));
        assertTrue(listed.getString("how"), listed.getString("how").contains("tools/report_files.py"));
        assertArrayEquals(voice(150_000), LogShare.unbase64(extra.getString(ReportUpload.FILE_PREFIX + "voice.m4a")));
    }

    @Test
    public void theFilesAreNeverCutForTheLogs() throws Exception {
        ReportUpload.Report r = report();
        StringBuilder log = new StringBuilder();
        for (int i = 0; log.length() < 1_000_000; i++) log.append("line ").append(i).append(" — ok\n");
        r.logs.clear();
        for (int i = 0; i < 15; i++) r.logs.put("receiver-" + (i + 1) + ".log", log.toString());
        r.about = log.toString();
        byte[] v = voice(ReportUpload.FILES_MAX - 1000);
        r.attachments.add(new ReportUpload.Attachment("voice.m4a", "audio/mp4", v, "voice recording, 1:00"));
        r.attachments.add(new ReportUpload.Attachment("shot.png", "image/png", voice(1000), "screenshot"));
        JSONObject e = ReportUpload.event(r, EVENT_ID, NOW);
        assertTrue("as big as on Android, whose org.json writes each / as \\/",
                onDevice(e) < ReportUpload.EVENT_MAX);
        assertArrayEquals(v,
                LogShare.unbase64(e.getJSONObject("extra").getString(ReportUpload.FILE_PREFIX + "voice.m4a")));
        assertArrayEquals(voice(1000),
                LogShare.unbase64(e.getJSONObject("extra").getString(ReportUpload.FILE_PREFIX + "shot.png")));
        assertTrue(e.getJSONObject("extra").getString("receiver-15.log").startsWith("(left out"));
    }

    @Test
    public void slashesInTheBase64AreCountedAsAndroidWritesThem() throws Exception {
        ReportUpload.Report r = report();
        StringBuilder log = new StringBuilder();
        for (int i = 0; log.length() < 200_000; i++) log.append("line ").append(i).append(" — ok\n");
        r.logs.clear();
        for (int i = 0; i < 8; i++) r.logs.put("receiver-" + (i + 1) + ".log", log.toString());
        byte[] slashes = new byte[ReportUpload.FILES_MAX];
        java.util.Arrays.fill(slashes, (byte) 0xFF);   // base64 "////…": twice its length once escaped
        r.attachments.add(new ReportUpload.Attachment("voice.m4a", "audio/mp4", slashes, "voice recording, 1:00"));
        JSONObject e = ReportUpload.event(r, EVENT_ID, NOW);
        assertTrue(String.valueOf(onDevice(e)), onDevice(e) < ReportUpload.EVENT_MAX);
        assertArrayEquals(slashes,
                LogShare.unbase64(e.getJSONObject("extra").getString(ReportUpload.FILE_PREFIX + "voice.m4a")));
    }

    /** A file over the event's room, on disk as a phone's video would be. */
    private static java.io.File video(int size) throws IOException {
        java.io.File f = java.io.File.createTempFile("luch-video", ".mp4");
        f.deleteOnExit();
        java.nio.file.Files.write(f.toPath(), voice(size));
        return f;
    }

    private final List<Long> slept = Collections.synchronizedList(new ArrayList<>());

    private ReportUpload.Sent sendWithFiles(ReportUpload.Report r) throws ReportUpload.Failure {
        ReportUpload up = new ReportUpload(ReportUpload.Dsn.parse(dsn()));
        up.sleeper = slept::add;
        return up.send(r, EVENT_ID, NOW, (d, t) -> { });
    }

    private static final String CREATED = "{\"name\":\"x\",\"size\":1}";

    @Test
    public void filesOverTheEventsRoomGoToLuchFilesAfterTheEvent() throws Exception {
        ReportUpload.Report r = report();
        r.attachments.add(new ReportUpload.Attachment("voice.m4a", "audio/mp4", voice(150_000), "voice recording"));
        java.io.File v = video(ReportUpload.FILES_MAX);
        r.attachments.add(new ReportUpload.Attachment("Phone video.mp4", "video/mp4", v, "phone video"));
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{201, CREATED});
        ReportUpload.Sent sent = sendWithFiles(r);

        assertEquals(2, seen.size());
        assertEquals("the event first", "POST", seen.get(0).method);
        JSONObject e = new JSONObject(new String(new Envelope(seen.get(0).body).payload, StandardCharsets.UTF_8));
        JSONObject extra = e.getJSONObject("extra");
        assertTrue("the voice is inside", extra.has(ReportUpload.FILE_PREFIX + "voice.m4a"));
        assertFalse("the video is not", extra.has(ReportUpload.FILE_PREFIX + "Phone-video.mp4"));
        JSONObject u = extra.getJSONArray("uploads").getJSONObject(0);
        assertEquals("Phone-video.mp4", u.getString("name"));
        assertEquals(ReportUpload.FILES_MAX, u.getLong("bytes"));
        assertEquals("http://127.0.0.1:" + server.getLocalPort() + "/luch-files/" + EVENT_ID + "/Phone-video.mp4",
                u.getString("url"));
        assertEquals("1", e.getJSONObject("tags").getString("uploads"));
        assertEquals(REPORT_ID, e.getJSONObject("tags").getString("report"));

        Seen put = seen.get(1);
        assertEquals("PUT", put.method);
        assertEquals("/luch-files/" + EVENT_ID + "/Phone-video.mp4", put.path);
        assertArrayEquals(java.nio.file.Files.readAllBytes(v.toPath()), put.body);
        assertEquals(Collections.singletonList("Phone-video.mp4"), sent.uploaded);
        assertTrue(sent.notSent.isEmpty());
        assertTrue(slept.isEmpty());
    }

    @Test
    public void anUploadIsTriedAgainWhileTheQueueCatchesUp() throws Exception {
        ReportUpload.Report r = report();
        r.attachments.add(new ReportUpload.Attachment("phone.mp4", "video/mp4", video(300_000), "video"));
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{503, "{\"error\":\"busy\"}", "Retry-After: 3"});
        answers.add(new Object[]{"drop", ""});
        answers.add(new Object[]{400, "{\"error\":\"incomplete\"}"});
        answers.add(new Object[]{403, "{\"error\":\"event_unknown\"}"});
        answers.add(new Object[]{201, CREATED});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals(6, seen.size());
        assertEquals(java.util.Arrays.asList(3000L, 4000L, 8000L, 40000L), slept);
        assertEquals(Collections.singletonList("phone.mp4"), sent.uploaded);
    }

    @Test
    public void aBigFileIsAskedAboutBeforeItsBodyGoes() throws Exception {
        ReportUpload.Report r = report();
        java.io.File v = video((int) ReportFiles.CHECK_OVER + 1);
        r.attachments.add(new ReportUpload.Attachment("phone.mp4", "video/mp4", v, "video"));
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{403, "{\"error\":\"event_unknown\"}"});
        answers.add(new Object[]{204, ""});
        answers.add(new Object[]{201, CREATED});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals(4, seen.size());
        assertEquals("OPTIONS", seen.get(1).method);
        assertEquals("/luch-files/" + EVENT_ID + "/phone.mp4?size=" + v.length(), seen.get(1).path);
        assertEquals("OPTIONS", seen.get(2).method);
        assertEquals("PUT", seen.get(3).method);
        assertEquals("the queue's pause, heard from the question", Collections.singletonList(5000L), slept);
        assertEquals(Collections.singletonList("phone.mp4"), sent.uploaded);
    }

    @Test
    public void aBigFileTakenAlreadyIsNotSentAgain() throws Exception {
        ReportUpload.Report r = report();
        ReportUpload.Attachment a = new ReportUpload.Attachment("phone.mp4", "video/mp4",
                video((int) ReportFiles.CHECK_OVER + 1), "video");
        r.attachments.add(a);
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{409, "{\"error\":\"exists\",\"sha256\":\"" + ReportFiles.sha256(a) + "\"}"});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals("the event and the question: no body", 2, seen.size());
        assertEquals(Collections.singletonList("phone.mp4"), sent.uploaded);
    }

    @Test
    public void aServiceWithoutTheQuestionIsJustSentTo() throws Exception {
        ReportUpload.Report r = report();
        r.attachments.add(new ReportUpload.Attachment("phone.mp4", "video/mp4",
                video((int) ReportFiles.CHECK_OVER + 1), "video"));
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{405, "{\"error\":\"method_not_allowed\"}"});
        answers.add(new Object[]{201, CREATED});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals("PUT", seen.get(2).method);
        assertEquals(Collections.singletonList("phone.mp4"), sent.uploaded);
    }

    @Test
    public void aYesOfAnyKindToTheQuestionIsNotTheFile() throws Exception {
        ReportUpload.Report r = report();
        r.attachments.add(new ReportUpload.Attachment("phone.mp4", "video/mp4",
                video((int) ReportFiles.CHECK_OVER + 1), "video"));
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{200, "{}"});   // a proxy answering OPTIONS itself
        answers.add(new Object[]{201, CREATED});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals("the PUT still goes", "PUT", seen.get(2).method);
        assertEquals(Collections.singletonList("phone.mp4"), sent.uploaded);
    }

    @Test
    public void afterThePutsOwn429ItIsThePutAgain() throws Exception {
        ReportUpload.Report r = report();
        r.attachments.add(new ReportUpload.Attachment("phone.mp4", "video/mp4",
                video((int) ReportFiles.CHECK_OVER + 1), "video"));
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{204, ""});
        answers.add(new Object[]{429, "{\"error\":\"rate_limited\"}", "Retry-After: 20"});
        answers.add(new Object[]{201, CREATED});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals(4, seen.size());
        assertEquals("no second question", "PUT", seen.get(3).method);
        assertEquals(Collections.singletonList(20000L), slept);
        assertEquals(Collections.singletonList("phone.mp4"), sent.uploaded);
    }

    @Test
    public void aServiceThatDoesNotKnowTheQuestionIsAskedItOnce() throws Exception {
        ReportUpload.Report r = report();
        r.attachments.add(new ReportUpload.Attachment("a.mp4", "video/mp4", video((int) ReportFiles.CHECK_OVER + 1), "a"));
        r.attachments.add(new ReportUpload.Attachment("b.mp4", "video/mp4", video((int) ReportFiles.CHECK_OVER + 1), "b"));
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{501, ""});
        answers.add(new Object[]{201, CREATED});
        answers.add(new Object[]{201, CREATED});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals(4, seen.size());
        assertEquals("PUT", seen.get(3).method);
        assertEquals(java.util.Arrays.asList("a.mp4", "b.mp4"), sent.uploaded);
    }

    @Test
    public void anUploadThatAlreadyWentIsDone() throws Exception {
        ReportUpload.Report r = report();
        ReportUpload.Attachment a = new ReportUpload.Attachment("phone.mp4", "video/mp4", video(300_000), "video");
        r.attachments.add(a);
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{409, "{\"error\":\"exists\",\"sha256\":\"" + ReportFiles.sha256(a) + "\"}"});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals(Collections.singletonList("phone.mp4"), sent.uploaded);
        assertTrue(sent.notSent.isEmpty());
    }

    @Test
    public void aRefusedFileDoesNotFailTheReportAnExpiredEventStopsTheRest() throws Exception {
        ReportUpload.Report r = report();
        for (String n : new String[]{"a.bin", "b.mp4", "c.mp4", "d.mp4"}) {
            r.attachments.add(new ReportUpload.Attachment(n, "video/mp4", video(300_000), n));
        }
        answers.add(new Object[]{200, "{}"});
        answers.add(new Object[]{415, "{\"error\":\"type_not_allowed\"}"});
        answers.add(new Object[]{201, CREATED});
        answers.add(new Object[]{403, "{\"error\":\"event_expired\"}"});
        ReportUpload.Sent sent = sendWithFiles(r);
        assertEquals("the event and three tries; d is not tried", 4, seen.size());
        assertEquals(Collections.singletonList("b.mp4"), sent.uploaded);
        assertEquals(java.util.Arrays.asList("a.bin: 415 type_not_allowed", "c.mp4: 403 event_expired",
                "d.mp4: left out"), sent.notSent);
    }

    @Test
    public void aRefusedEventSendsNoFile() throws Exception {
        ReportUpload.Report r = report();
        r.attachments.add(new ReportUpload.Attachment("phone.mp4", "video/mp4", video(300_000), "video"));
        answers.add(new Object[]{429, "{}"});
        try {
            sendWithFiles(r);
            fail("sent");
        } catch (ReportUpload.Failure f) {
            assertEquals(ReportUpload.Why.TOO_MANY, f.why);
            assertEquals(1, seen.size());
        }
    }

    private ReportUpload.Failure refusal(int status, String body) {
        answers.add(new Object[]{status, body});
        try {
            new ReportUpload(ReportUpload.Dsn.parse(dsn())).send(report(), EVENT_ID, NOW, (d, t) -> { });
        } catch (ReportUpload.Failure f) {
            assertEquals(1, seen.size());
            seen.clear();
            return f;
        }
        fail("sent");
        return null;
    }

    @Test
    public void aRefusedEventSaysWhy() {
        ReportUpload.Failure f = refusal(429, "{\"detail\":\"Too many requests\"}");
        assertEquals(ReportUpload.Why.TOO_MANY, f.why);
        assertEquals(429, f.status);
        f = refusal(413, "");
        assertEquals(ReportUpload.Why.TOO_BIG, f.why);
        f = refusal(403, "{\"detail\":\"Invalid api key\"}");
        assertEquals(ReportUpload.Why.REFUSED, f.why);
        assertEquals("Invalid api key", f.detail);
        f = refusal(400, "{\"error\":\"bad envelope\"}");
        assertEquals("bad envelope", f.detail);
        f = refusal(502, "<html>\n<body>Bad gateway</body>\n</html>");
        assertEquals(ReportUpload.Why.SERVER, f.why);
        assertEquals("<html> <body>Bad gateway</body> </html>", f.detail);
    }

    /** The event's size as Android's org.json writes it: every '/' escaped (the JVM's escapes only "</"). */
    private static int onDevice(JSONObject e) {
        String s = e.toString().replace("\\/", "/");
        int slashes = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '/') slashes++;
        return s.getBytes(StandardCharsets.UTF_8).length + slashes;
    }

    @Test
    public void nobodyThereIsANetworkFailure() throws Exception {
        // A port held by a bound socket that never listens: refused, and no other test or process can take it.
        try (Socket held = new Socket()) {
            held.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            int port = held.getLocalPort();
            nobodyAt(port);
        }
    }

    private void nobodyAt(int port) {
        try {
            new ReportUpload(ReportUpload.Dsn.parse("http://k@127.0.0.1:" + port + "/1")).send(report(), EVENT_ID, NOW,
                    (d, t) -> { });
            fail("sent");
        } catch (ReportUpload.Failure f) {
            assertEquals(ReportUpload.Why.NETWORK, f.why);
        }
    }

    @Test
    public void bigLogsAreCutToTheirEndsAndTheEventStaysSmall() throws Exception {
        ReportUpload.Report r = report();
        StringBuilder log = new StringBuilder();
        for (int i = 0; log.length() < 1_000_000; i++) log.append("line ").append(i).append(" — ok\n");
        r.logs.clear();
        for (int i = 0; i < 15; i++) r.logs.put("receiver-" + (i + 1) + ".log", log.toString());
        JSONObject e = ReportUpload.event(r, EVENT_ID, NOW);
        assertTrue(String.valueOf(onDevice(e)), onDevice(e) < ReportUpload.EVENT_MAX);
        String first = e.getJSONObject("extra").getString("receiver-1.log");
        assertTrue(first.getBytes(StandardCharsets.UTF_8).length <= ReportUpload.LOG_TAIL);
        assertTrue("whole lines", first.startsWith("line "));
        assertTrue("the end of it", log.toString().endsWith(first));
        assertTrue(e.getJSONObject("extra").getString("receiver-15.log").startsWith("(left out"));
    }

    @Test
    public void tailKeepsWholeLinesAndWholeCharacters() {
        assertEquals("c\n", ReportUpload.tail("a\nb\nc\n", 3));
        assertEquals("short", ReportUpload.tail("short", 100));
        // One line longer than the room: its end, not half a letter.
        assertEquals("яя", ReportUpload.tail("яяя", 5));
    }

    @Test
    public void theDsnSaysWhereAndWithWhichKey() {
        ReportUpload.Dsn d = ReportUpload.Dsn.parse("https://0123abcd@reports.example.org/7");
        assertEquals("0123abcd", d.key);
        assertEquals("https://reports.example.org/api/7/envelope/", d.envelope);
        d = ReportUpload.Dsn.parse(" https://key:secret@example.org:8443/glitch/12 ");
        assertEquals("key", d.key);
        assertEquals("https://example.org:8443/glitch/api/12/envelope/", d.envelope);
        assertNull(ReportUpload.Dsn.parse(""));
        assertNull(ReportUpload.Dsn.parse(null));
        assertNull(ReportUpload.Dsn.parse("https://example.org/7"));
        assertNull(ReportUpload.Dsn.parse("https://key@example.org/"));
        assertNull(ReportUpload.Dsn.parse("ftp://key@example.org/7"));
        assertNull(ReportUpload.Dsn.parse("not a dsn"));
    }

    @Test
    public void theNumberAndTheFirstLine() {
        assertEquals("LUCH-ABCDEF01", ReportUpload.number("abcdef0123456789abcdef0123456789"));
        String id = ReportUpload.newEventId();
        assertTrue(id, id.matches("[0-9a-f]{32}"));
        assertEquals("(nothing written)", ReportUpload.firstLine("  "));
        assertEquals("It froze", ReportUpload.firstLine("\n It froze \nthen more"));
    }

    @Test
    public void aCrashGoesAsOneEnvelopeWithItsEvent() throws Exception {
        JSONObject r = new JSONObject().put("kind", "crash").put("what", "java.lang.IllegalStateException: render")
                .put("count", 1).put("stack", "java.lang.IllegalStateException: render\n\tat ru.toxblh.luch.X.y(X.java:1)\n")
                .put("signature", "crash|render|x").put("device", "Maker Model").put("android", "14");
        JSONObject event = AutoReports.event(r, EVENT_ID, NOW, "0.4", "ru.toxblh.luch", "github");
        new ReportUpload(ReportUpload.Dsn.parse(dsn())).sendEvent(event, "0.4");
        assertEquals(1, seen.size());
        Seen s = seen.get(0);
        assertEquals("POST", s.method);
        assertEquals("/api/42/envelope/", s.path);
        assertEquals("application/x-sentry-envelope", s.type);
        assertEquals("Sentry sentry_version=7, sentry_key=abc123, sentry_client=luch-android/0.4", s.auth);
        String[] lines = new String(s.body, StandardCharsets.UTF_8).split("\n");
        assertEquals(3, lines.length);
        assertEquals(EVENT_ID, new JSONObject(lines[0]).getString("event_id"));
        JSONObject item = new JSONObject(lines[1]);
        assertEquals("event", item.getString("type"));
        assertEquals(lines[2].getBytes(StandardCharsets.UTF_8).length, item.getInt("length"));
        JSONObject sent = new JSONObject(lines[2]);
        assertEquals("fatal", sent.getString("level"));
        assertEquals("crash|render|x", sent.getJSONArray("fingerprint").getString(0));
    }

    @Test
    public void aRefusedCrashSaysWhy() throws Exception {
        answers.add(new Object[]{429, "{\"detail\":\"slow down\"}"});
        JSONObject event = AutoReports.event(new JSONObject().put("kind", "error").put("what", "x"), EVENT_ID, NOW,
                "0.4", "ru.toxblh.luch", "github");
        try {
            new ReportUpload(ReportUpload.Dsn.parse(dsn())).sendEvent(event, "0.4");
            fail("429 is a failure");
        } catch (ReportUpload.Failure f) {
            assertEquals(ReportUpload.Why.TOO_MANY, f.why);
            assertEquals("slow down", f.detail);
        }
    }

    /** A 429's Retry-After reaches the queue, in seconds or as a date; nonsense is nothing. */
    @Test
    public void retryAfterIsRead() throws Exception {
        answers.add(new Object[]{429, "{\"detail\":\"slow down\"}", "Retry-After: 120"});
        try {
            new ReportUpload(ReportUpload.Dsn.parse(dsn())).sendEvent(new JSONObject().put("event_id", EVENT_ID), "0.7.1");
            fail("a 429 is no success");
        } catch (ReportUpload.Failure f) {
            assertEquals(ReportUpload.Why.TOO_MANY, f.why);
            assertEquals(120_000, f.retryAfterMs);
        }
        assertEquals(30_000, ReportUpload.retryAfter("Wed, 21 Oct 2015 07:28:30 GMT", 1445412480000L));
        assertEquals(0, ReportUpload.retryAfter("soon", 0));
        assertEquals(24L * 3600_000, ReportUpload.retryAfter("999999", 0));
    }
}
