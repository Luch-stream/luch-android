// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Reports that did not reach the developers yet (luch-parity spec/report_delivery.json): kept on the device, in a
 * folder of their own, and sent again by themselves until the server takes them. The event's id is the report's own,
 * fixed when the form opened, so a try whose answer was lost and a try again are one event (GlitchTip keeps the
 * first of an id). Each try waits longer ({@link #BACKOFF_MS}), the network's return tries at once, a 429 waits what
 * its Retry-After said, a 413 makes the event smaller step by step ({@link #shrink}: the logs' ends shorter, the files
 * inside it to luch-files, then no logs), a refusal (another 4xx) is not tried again, and one kept two weeks is
 * dropped. "Delivered" only once the server answered 2xx. Plain Java with a test clock; ProblemReport runs it.
 */
final class ReportQueue {
    enum State { WAITING, DELIVERED, REFUSED, EXPIRED }

    /** The pauses after each failed try, the last one again from then on. */
    static final long[] BACKOFF_MS = {30_000, 60_000, 120_000, 300_000, 900_000, 1_800_000, 3_600_000};
    /** How long a report is kept trying. */
    static final long KEEP_MS = 14L * 24 * 3600_000;
    /** How many times a 413 makes it smaller before it counts as refused. */
    static final int SHRINK_STEPS = 3;
    /** Each log's end after the first step. */
    static final int SHRUNK_LOG = 16 * 1024;
    /** What a finished report's record is kept for: its state for the form that asks. */
    private static final long FINISHED_KEPT_MS = 30L * 24 * 3600_000;

    /** Where the event and its files go. */
    interface Transport {
        /** The event, in one envelope; a Failure says why not. */
        void post(JSONObject event) throws ReportUpload.Failure;

        /** The files after the event took (luch-files, PROTOCOL.md 6b); those that did not go ("name: why"). */
        List<String> upload(String eventId, List<ReportUpload.Attachment> files);
    }

    private final File dir;
    private final Transport transport;
    private final String filesBase;

    ReportQueue(File dir, Transport transport, String filesBase) {
        this.dir = dir;
        this.transport = transport;
        this.filesBase = filesBase;
    }

    /** Keeps the report {@code id} to send: its event as made, and copies of the files that go to luch-files. */
    synchronized void add(String id, JSONObject event, List<ReportUpload.Attachment> uploads, long now)
            throws IOException {
        File d = new File(dir, id);
        File files = new File(d, "files");
        if (!files.isDirectory() && !files.mkdirs()) throw new IOException("no room for the report");
        JSONArray names = new JSONArray();
        for (ReportUpload.Attachment a : uploads) {
            String name = ReportFiles.safeName(a.name);
            try (InputStream in = a.open(); OutputStream o = new FileOutputStream(new File(files, name))) {
                copy(in, o);
            }
            try {
                names.put(new JSONObject().put("name", name).put("mime", a.mime).put("title", a.title));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        write(new File(d, "event.json"), event.toString());
        try {
            write(new File(d, "meta.json"), new JSONObject().put("id", id).put("created", now).put("next_at", now)
                    .put("tries", 0).put("shrink", 0).put("state", State.WAITING.name()).put("files", names).toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The report's state; null when this device never kept it. */
    synchronized State state(String id) {
        JSONObject m = meta(id);
        return m == null ? null : State.valueOf(m.optString("state", State.WAITING.name()));
    }

    /** When it is tried next; -1 when it is not waiting. */
    synchronized long nextAt(String id) {
        JSONObject m = meta(id);
        return m == null || !State.WAITING.name().equals(m.optString("state")) ? -1 : m.optLong("next_at", -1);
    }

    /** The ids waiting to go. */
    synchronized List<String> pending() {
        List<String> out = new ArrayList<>();
        File[] all = dir.listFiles();
        for (int i = 0; all != null && i < all.length; i++) {
            JSONObject m = meta(all[i].getName());
            if (m != null && State.WAITING.name().equals(m.optString("state"))) out.add(all[i].getName());
        }
        return out;
    }

    /** The earliest next try of all waiting; -1 when none waits. */
    synchronized long nextOfAll() {
        long next = -1;
        for (String id : pending()) {
            long at = nextAt(id);
            if (at >= 0 && (next < 0 || at < next)) next = at;
        }
        return next;
    }

    /** The network came back: every waiting report is due now, except one the server asked to wait (429). */
    synchronized void networkBack(long now) {
        for (String id : pending()) {
            JSONObject m = meta(id);
            if (m == null || m.optLong("hold_until", 0) > now) continue;
            put(id, m, "next_at", now);
        }
    }

    /** One try of each report due at {@code now}; old finished records pruned. */
    void run(long now) {
        List<String> due = new ArrayList<>();
        synchronized (this) {
            for (String id : pending()) if (nextAt(id) <= now) due.add(id);
            prune(now);
        }
        for (String id : due) tryOne(id, now);
    }

    private void tryOne(String id, long now) {
        JSONObject m, event;
        synchronized (this) {
            m = meta(id);
            if (m == null || !State.WAITING.name().equals(m.optString("state"))) return;
            if (now - m.optLong("created", now) > KEEP_MS) {
                finish(id, m, State.EXPIRED, "kept two weeks");
                return;
            }
            try {
                event = new JSONObject(read(new File(new File(dir, id), "event.json")));
            } catch (IOException | JSONException e) {
                finish(id, m, State.REFUSED, "unreadable: " + e.getClass().getSimpleName());
                return;
            }
        }
        try {
            transport.post(event);
        } catch (ReportUpload.Failure f) {
            synchronized (this) {
                failed(id, meta(id), event, f, now);
            }
            return;
        }
        List<ReportUpload.Attachment> files = new ArrayList<>();
        File folder = new File(new File(dir, id), "files");
        JSONArray names = m.optJSONArray("files");
        for (int i = 0; names != null && i < names.length(); i++) {
            JSONObject f = names.optJSONObject(i);
            File file = new File(folder, f.optString("name"));
            if (file.isFile()) files.add(new ReportUpload.Attachment(f.optString("name"), f.optString("mime"), file, f.optString("title")));
        }
        List<String> notSent = files.isEmpty() ? new ArrayList<>() : transport.upload(id, files);
        synchronized (this) {
            JSONObject now2 = meta(id);
            if (now2 != null) {
                try {
                    now2.put("files_not_sent", new JSONArray(notSent));
                } catch (JSONException ignored) {
                    // strings only
                }
                finish(id, now2, State.DELIVERED, "");
            }
        }
    }

    private void failed(String id, JSONObject m, JSONObject event, ReportUpload.Failure f, long now) {
        if (m == null) return;
        int tries = m.optInt("tries") + 1;
        try {
            m.put("tries", tries).put("last", f.why + (f.status > 0 ? " " + f.status : ""));
            switch (f.why) {
                case TOO_BIG: {
                    int step = m.optInt("shrink") + 1;
                    JSONObject smaller = step > SHRINK_STEPS ? null : shrink(event, step, id);
                    if (smaller == null) {
                        finish(id, m, State.REFUSED, "too big for the server");
                        return;
                    }
                    write(new File(new File(dir, id), "event.json"), smaller.toString());
                    m.put("shrink", step).put("next_at", now);   // the smaller one at once
                    if (step >= 2) m.put("files", filesOf(id));
                    break;
                }
                case REFUSED:
                    finish(id, m, State.REFUSED, "refused: HTTP " + f.status);
                    return;
                case TOO_MANY: {
                    long wait = f.retryAfterMs > 0 ? f.retryAfterMs : backoff(tries);
                    m.put("next_at", now + wait).put("hold_until", now + wait);
                    break;
                }
                default:
                    m.put("next_at", now + backoff(tries)).remove("hold_until");
                    break;
            }
            write(new File(new File(dir, id), "meta.json"), m.toString());
        } catch (JSONException | IOException e) {
            // tried again from what is on disk next time
        }
    }

    static long backoff(int tries) {
        return BACKOFF_MS[Math.max(0, Math.min(tries, BACKOFF_MS.length) - 1)];
    }

    /**
     * The event made smaller for a server that said 413. Step 1: each log's end to {@link #SHRUNK_LOG}. Step 2: the
     * files inside it go to luch-files instead (written into the report's folder, listed in "uploads"). Step 3: no
     * logs at all, the kept reports too. Null when the step takes nothing out.
     */
    JSONObject shrink(JSONObject event, int step, String id) throws JSONException, IOException {
        JSONObject e = new JSONObject(event.toString());
        JSONObject extra = e.optJSONObject("extra");
        if (extra == null) return null;
        boolean changed = false;
        List<String> keys = new ArrayList<>();
        for (Iterator<String> it = extra.keys(); it.hasNext(); ) keys.add(it.next());
        for (String k : keys) {
            boolean log = k.endsWith(".log") || k.equals("reports.json");
            if (step == 1 && log) {
                String t = extra.optString(k), cut = ReportUpload.tail(t, SHRUNK_LOG);
                if (!cut.equals(t)) {
                    extra.put(k, cut);
                    changed = true;
                }
            } else if (step == 2 && k.startsWith(ReportUpload.FILE_PREFIX)) {
                String name = ReportFiles.safeName(k.substring(ReportUpload.FILE_PREFIX.length()));
                byte[] bytes = LogShare.unbase64(extra.optString(k));
                File files = new File(new File(dir, id), "files");
                if (!files.isDirectory() && !files.mkdirs()) throw new IOException("no room");
                try (OutputStream o = new FileOutputStream(new File(files, name))) {
                    o.write(bytes);
                }
                extra.remove(k);
                JSONArray uploads = extra.optJSONArray("uploads");
                if (uploads == null) extra.put("uploads", uploads = new JSONArray());
                String mime = mimeIn(extra.optJSONArray("attachments"), k);
                uploads.put(new JSONObject().put("name", name).put("mime", mime).put("bytes", bytes.length)
                        .put("url", filesBase + id + "/" + name).put("why", "moved out: the event was too big"));
                changed = true;
            } else if (step == 3 && log && !extra.optString(k).isEmpty()) {
                extra.put(k, "(left out: the server said the report was too big)");
                changed = true;
            }
        }
        if (step == 2 && changed) extra.remove("attachments");
        return changed ? e : null;
    }

    private static String mimeIn(JSONArray attachments, String key) {
        for (int i = 0; attachments != null && i < attachments.length(); i++) {
            JSONObject a = attachments.optJSONObject(i);
            if (a != null && key.equals(a.optString("key"))) return a.optString("mime", "application/octet-stream");
        }
        return "application/octet-stream";
    }

    /** The files in the report's folder, as meta lists them. */
    private JSONArray filesOf(String id) throws JSONException {
        JSONArray out = new JSONArray();
        File[] in = new File(new File(dir, id), "files").listFiles();
        for (int i = 0; in != null && i < in.length; i++) {
            out.put(new JSONObject().put("name", in[i].getName()).put("mime", ShareServer.mimeOf(in[i].getName()))
                    .put("title", ""));
        }
        return out;
    }

    /** Ends a report: its record stays (the state), its event and files go. */
    private void finish(String id, JSONObject m, State s, String why) {
        File d = new File(dir, id);
        try {
            m.put("state", s.name()).put("finished", System.currentTimeMillis()).put("why", why);
            write(new File(d, "meta.json"), m.toString());
        } catch (JSONException | IOException ignored) {
            // the record as it was
        }
        new File(d, "event.json").delete();
        CastService.deleteTree(new File(d, "files"));
    }

    private void prune(long now) {
        File[] all = dir.listFiles();
        for (int i = 0; all != null && i < all.length; i++) {
            JSONObject m = meta(all[i].getName());
            if (m == null) continue;
            if (!State.WAITING.name().equals(m.optString("state")) && now - m.optLong("finished", now) > FINISHED_KEPT_MS) {
                CastService.deleteTree(all[i]);
            }
        }
    }

    private void put(String id, JSONObject m, String key, long value) {
        try {
            m.put(key, value);
            write(new File(new File(dir, id), "meta.json"), m.toString());
        } catch (JSONException | IOException ignored) {
            // as it was
        }
    }

    private JSONObject meta(String id) {
        try {
            return new JSONObject(read(new File(new File(dir, id), "meta.json")));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private static String read(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            copy(in, b);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Written whole or not at all: a crash mid-write leaves the one before. */
    private static void write(File f, String text) throws IOException {
        File part = new File(f.getPath() + ".part");
        try (OutputStream o = new FileOutputStream(part)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!part.renameTo(f)) {
            f.delete();
            if (!part.renameTo(f)) throw new IOException("cannot keep " + f.getName());
        }
    }

    private static void copy(InputStream in, OutputStream o) throws IOException {
        byte[] buf = new byte[64 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
    }
}
