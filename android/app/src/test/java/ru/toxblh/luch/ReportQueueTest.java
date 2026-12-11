// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A report that did not go stays on the device and goes by itself (luch-parity spec/report_delivery.json): kept across
 * restarts, again after a pause that grows, at once when the network comes back, after Retry-After on a 429, smaller
 * after a 413, never under another event id; "delivered" only once the server took it.
 */
public class ReportQueueTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String ID = "c1acc28a2d7042c5a66af2ff047f848e";
    private static final long T0 = 1_765_430_455_000L;

    /** A server that answers in turn, and what it was sent. */
    private static final class Server implements ReportQueue.Transport {
        final List<Object> answers = new ArrayList<>();
        final List<JSONObject> events = new ArrayList<>();
        final List<String> uploaded = new ArrayList<>();

        @Override
        public void post(JSONObject event) throws ReportUpload.Failure {
            events.add(event);
            Object a = answers.isEmpty() ? 200 : answers.remove(0);
            if (a instanceof ReportUpload.Failure) throw (ReportUpload.Failure) a;
        }

        @Override
        public List<String> upload(String eventId, List<ReportUpload.Attachment> files) {
            List<String> failed = new ArrayList<>();
            for (ReportUpload.Attachment f : files) uploaded.add(eventId + "/" + f.name + ":" + f.size());
            return failed;
        }
    }

    private static ReportUpload.Failure failure(ReportUpload.Why why, int status, long retryAfterMs) {
        ReportUpload.Failure f = new ReportUpload.Failure(why, status, "");
        f.retryAfterMs = retryAfterMs;
        return f;
    }

    private static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(s);
        return b.toString();
    }

    private static JSONObject event() throws Exception {
        JSONObject extra = new JSONObject().put("what_happened", "black screen")
                .put("about.txt", "Luch 0.7.0")
                .put("luch.log", repeat("2026-12-11 06:37:10.851+0100 I main: a line of the log\n", 4000))
                .put("reports.json", repeat("[]", 10))
                .put(ReportUpload.FILE_PREFIX + "voice.m4a", LogShare.base64(new byte[50_000], 0, 50_000))
                .put("attachments", new JSONArray().put(new JSONObject().put("name", "voice.m4a").put("mime", "audio/mp4")
                        .put("bytes", 50_000).put("key", ReportUpload.FILE_PREFIX + "voice.m4a")));
        return new JSONObject().put("event_id", ID).put("message", new JSONObject().put("formatted", "Problem report"))
                .put("tags", new JSONObject().put("report", ID)).put("extra", extra);
    }

    private ReportQueue queue(File dir, Server s) {
        return new ReportQueue(dir, s, "https://glitch.example/luch-files/");
    }

    @Test
    public void aReportThatDidNotGoIsKeptAcrossARestartAndGoesWithTheSameId() throws Exception {
        File dir = tmp.newFolder();
        Server s = new Server();
        s.answers.add(failure(ReportUpload.Why.NETWORK, 0, 0));
        ReportQueue q = queue(dir, s);
        q.add(ID, event(), new ArrayList<>(), T0);
        assertEquals(ReportQueue.State.WAITING, q.state(ID));
        q.run(T0);
        assertEquals(ReportQueue.State.WAITING, q.state(ID));
        long next = q.nextAt(ID);
        assertTrue("a pause first: " + (next - T0), next - T0 >= ReportQueue.BACKOFF_MS[0]);

        ReportQueue after = queue(dir, s);   // the app started again
        assertEquals(ReportQueue.State.WAITING, after.state(ID));
        after.run(next - 1);
        assertEquals("not before its time", 1, s.events.size());
        after.run(next);
        assertEquals(ReportQueue.State.DELIVERED, after.state(ID));
        assertEquals(2, s.events.size());
        for (JSONObject e : s.events) assertEquals("one id for every try: GlitchTip keeps the first", ID, e.getString("event_id"));
        assertTrue(after.pending().isEmpty());
    }

    @Test
    public void pausesGrowAndTheNetworkComingBackSendsAtOnce() throws Exception {
        File dir = tmp.newFolder();
        Server s = new Server();
        for (int i = 0; i < 4; i++) s.answers.add(failure(ReportUpload.Why.SERVER, 503, 0));
        ReportQueue q = queue(dir, s);
        q.add(ID, event(), new ArrayList<>(), T0);
        long now = T0, last = 0;
        for (int i = 0; i < 3; i++) {
            q.run(now);
            long pause = q.nextAt(ID) - now;
            assertTrue("grows: " + pause + " after " + last, pause > last);
            last = pause;
            now = q.nextAt(ID);
        }
        q.networkBack(now + 1);   // long before the pause is over
        q.run(now + 1);
        assertEquals(4, s.events.size());
        assertEquals(ReportQueue.State.WAITING, q.state(ID));
        q.networkBack(now + 2);
        q.run(now + 2);
        assertEquals(ReportQueue.State.DELIVERED, q.state(ID));
    }

    @Test
    public void a429WaitsWhatTheServerSaid() throws Exception {
        File dir = tmp.newFolder();
        Server s = new Server();
        s.answers.add(failure(ReportUpload.Why.TOO_MANY, 429, 600_000));
        ReportQueue q = queue(dir, s);
        q.add(ID, event(), new ArrayList<>(), T0);
        q.run(T0);
        assertEquals(T0 + 600_000, q.nextAt(ID));
        q.networkBack(T0 + 1000);   // the server's word stands over the network's return
        q.run(T0 + 1000);
        assertEquals(1, s.events.size());
        q.run(T0 + 600_000);
        assertEquals(ReportQueue.State.DELIVERED, q.state(ID));
    }

    @Test
    public void a413MakesItSmallerStepByStepAndTheFilesGoToLuchFiles() throws Exception {
        File dir = tmp.newFolder();
        Server s = new Server();
        s.answers.add(failure(ReportUpload.Why.TOO_BIG, 413, 0));
        s.answers.add(failure(ReportUpload.Why.TOO_BIG, 413, 0));
        ReportQueue q = queue(dir, s);
        q.add(ID, event(), new ArrayList<>(), T0);
        q.run(T0);
        q.run(T0);
        q.run(T0);
        assertEquals(ReportQueue.State.DELIVERED, q.state(ID));
        assertEquals(3, s.events.size());
        int first = s.events.get(0).toString().length(), second = s.events.get(1).toString().length(),
                third = s.events.get(2).toString().length();
        assertTrue(first + " > " + second + " > " + third, first > second && second > third);
        JSONObject sent = s.events.get(2).getJSONObject("extra");
        assertFalse("the voice is not inside any more", sent.has(ReportUpload.FILE_PREFIX + "voice.m4a"));
        JSONArray up = sent.getJSONArray("uploads");
        assertEquals("voice.m4a", up.getJSONObject(0).getString("name"));
        assertEquals("https://glitch.example/luch-files/" + ID + "/voice.m4a", up.getJSONObject(0).getString("url"));
        assertEquals(Arrays.asList(ID + "/voice.m4a:50000"), s.uploaded);
        assertTrue("its text stays", sent.getString("what_happened").contains("black screen"));
    }

    @Test
    public void aRefusalIsNotTriedAgainAndAnEventNoSmallerIsRefused() throws Exception {
        File dir = tmp.newFolder();
        Server s = new Server();
        s.answers.add(failure(ReportUpload.Why.REFUSED, 400, 0));
        ReportQueue q = queue(dir, s);
        q.add(ID, event(), new ArrayList<>(), T0);
        q.run(T0);
        assertEquals(ReportQueue.State.REFUSED, q.state(ID));
        q.run(T0 + 86_400_000L);
        assertEquals(1, s.events.size());

        Server big = new Server();
        for (int i = 0; i < 10; i++) big.answers.add(failure(ReportUpload.Why.TOO_BIG, 413, 0));
        String other = "0123456789abcdef0123456789abcdef";
        ReportQueue q2 = queue(tmp.newFolder(), big);
        q2.add(other, event().put("event_id", other), new ArrayList<>(), T0);
        for (int i = 0; i < 10; i++) q2.run(T0);
        assertEquals("nothing left to take out", ReportQueue.State.REFUSED, q2.state(other));
        assertTrue(big.events.size() <= ReportQueue.SHRINK_STEPS + 1);
    }

    @Test
    public void aReportOlderThanTwoWeeksIsDropped() throws Exception {
        File dir = tmp.newFolder();
        Server s = new Server();
        for (int i = 0; i < 100; i++) s.answers.add(failure(ReportUpload.Why.NETWORK, 0, 0));
        ReportQueue q = queue(dir, s);
        q.add(ID, event(), new ArrayList<>(), T0);
        q.run(T0 + ReportQueue.KEEP_MS + 1);
        assertEquals(ReportQueue.State.EXPIRED, q.state(ID));
        assertTrue(q.pending().isEmpty());
        assertEquals("not even tried", 0, s.events.size());
    }

    @Test
    public void filesToUploadAreCopiedAndGoAfterTheEvent() throws Exception {
        File dir = tmp.newFolder();
        File video = tmp.newFile("clip.mp4");
        java.nio.file.Files.write(video.toPath(), new byte[1234]);
        Server s = new Server();
        s.answers.add(failure(ReportUpload.Why.NETWORK, 0, 0));
        ReportQueue q = queue(dir, s);
        List<ReportUpload.Attachment> up = new ArrayList<>();
        up.add(new ReportUpload.Attachment("clip.mp4", "video/mp4", video, "from the phone"));
        q.add(ID, event(), up, T0);
        assertTrue(video.delete());   // the cache may go: the queue has its own copy
        q.run(T0);
        assertTrue(s.uploaded.isEmpty());
        q.run(q.nextAt(ID));
        assertEquals(Arrays.asList(ID + "/clip.mp4:1234"), s.uploaded);
        assertEquals(ReportQueue.State.DELIVERED, q.state(ID));
    }

    @Test
    public void unknownIsNotWaiting() throws Exception {
        ReportQueue q = queue(tmp.newFolder(), new Server());
        assertNull(q.state("ffffffffffffffffffffffffffffffff"));
        assertEquals(-1, q.nextAt("ffffffffffffffffffffffffffffffff"));
        assertNotNull(q.pending());
    }
}
