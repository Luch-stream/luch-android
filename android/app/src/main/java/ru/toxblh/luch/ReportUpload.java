// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

/**
 * "Report a problem" → Send: a made report goes to the project's GlitchTip (Sentry's protocol) as an event, with no
 * account on the person's side. The DSN is baked in at build time (BuildConfig.REPORT_DSN, empty: sends nothing). One
 * envelope with one event: what happened, about.txt, the kept crash reports, the log tails and the report's files (a
 * voice recording; later a phone's screenshots) as base64 in "extra". Not as Sentry "attachment" items: GlitchTip
 * (6.2.6 and 7.0, apps/event_ingest/schema.py IgnoredItemType) reads them, answers 200 and throws them away.
 * tools/report_files.py takes the files out of an event again. Plain Java, for the JVM tests.
 */
final class ReportUpload {
    /** Each log in the event: its last 64 KB, whole lines. */
    static final int LOG_TAIL = 64 * 1024;
    /**
     * Where this build sends reports: BuildConfig.REPORT_DSN, or nowhere (null) when it has none or runs under the
     * instrumented tests, which load AndroidX Test into the app's process (a test run on an emulator, by Gradle or by
     * adb's am instrument, sends no real report). Every send asks here.
     */
    static Dsn dsn() {
        return dsn(BuildConfig.REPORT_DSN, Instrumented.ON);
    }

    static Dsn dsn(String configured, boolean instrumented) {
        return instrumented ? null : Dsn.parse(configured);
    }

    /** Whether AndroidX Test is loaded, as under the instrumented tests; looked up once. */
    private static final class Instrumented {
        static final boolean ON = loads("androidx.test.platform.app.InstrumentationRegistry");
    }

    static boolean loads(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /** Every event's environment: "production" in a build given its DSN (CI), "dev" in one that fell back. */
    static final String ENVIRONMENT = BuildConfig.REPORT_ENV;
    /** The event as a whole stays under what a Sentry-like server takes in one go. */
    static final int EVENT_MAX = 800 * 1024;
    /**
     * The report's files inside the event together, before base64 (ReportFiles.INLINE_MAX, PROTOCOL.md 6b): 60 s of
     * voice and its container, with room to spare. The others go to luch-files after the event.
     */
    static final int FILES_MAX = (int) ReportFiles.INLINE_MAX;
    /** Each file is in "extra" under this and its name; "attachments" lists them. */
    static final String FILE_PREFIX = "file:";
    private static final int TIMEOUT_MS = 20_000;

    /** Why it did not go, for the person (the screen words it). */
    enum Why { TOO_BIG, TOO_MANY, REFUSED, SERVER, NETWORK }

    static final class Failure extends Exception {
        final Why why;
        final int status;
        final String detail;
        /** What a 429 (or 503) said to wait, from its Retry-After; 0 when it said nothing. */
        long retryAfterMs;

        Failure(Why why, int status, String detail) {
            super(why + (status > 0 ? " " + status : "") + (detail.isEmpty() ? "" : ": " + detail));
            this.why = why;
            this.status = status;
            this.detail = detail;
        }
    }

    /** {@code https://<key>@<host>[/<path>]/<project>}: where envelopes go and with which key. */
    static final class Dsn {
        final String key, envelope;

        private Dsn(String key, String envelope) {
            this.key = key;
            this.envelope = envelope;
        }

        /** Null for an empty or unreadable DSN: then there is nowhere to send to, and no button. */
        static Dsn parse(String dsn) {
            if (dsn == null || dsn.trim().isEmpty()) return null;
            try {
                URI u = new URI(dsn.trim());
                String scheme = u.getScheme(), key = u.getRawUserInfo(), host = u.getHost(), path = u.getRawPath();
                if (scheme == null || !(scheme.equals("https") || scheme.equals("http")) || host == null
                        || key == null || key.isEmpty() || path == null) return null;
                key = key.split(":", 2)[0];   // an old DSN's secret is not used
                int slash = path.lastIndexOf('/');
                String project = path.substring(slash + 1), prefix = path.substring(0, Math.max(0, slash));
                if (project.isEmpty() || key.isEmpty()) return null;
                String hostPort = (host.contains(":") ? "[" + host + "]" : host) + (u.getPort() > 0 ? ":" + u.getPort() : "");
                return new Dsn(key, scheme + "://" + hostPort + prefix + "/api/" + project + "/envelope/");
            } catch (URISyntaxException e) {
                return null;
            }
        }
    }

    /**
     * A file that goes with the report: a voice recording now; a phone's photo or a computer's log later. Any type:
     * the event lists it by name and type, and {@code title} says what it is ("voice recording, 0:42").
     */
    static final class Attachment {
        final String name, mime, title;
        /** The bytes, for a small file made here (a voice); null for one read from {@link #file}. */
        final byte[] bytes;
        /** A file kept on disk (a phone's video): read when it goes, never whole in memory unless it goes inline. */
        final java.io.File file;

        Attachment(String name, String mime, byte[] bytes, String title) {
            this(name, mime, bytes, null, title);
        }

        Attachment(String name, String mime, java.io.File file, String title) {
            this(name, mime, null, file, title);
        }

        private Attachment(String name, String mime, byte[] bytes, java.io.File file, String title) {
            this.name = name;
            this.mime = mime;
            this.bytes = bytes;
            this.file = file;
            this.title = title == null ? "" : title;
        }

        long size() {
            return bytes != null ? bytes.length : file.length();
        }

        InputStream open() throws IOException {
            return bytes != null ? new java.io.ByteArrayInputStream(bytes) : new java.io.FileInputStream(file);
        }

        /** All of it: only for one that goes inside the event (at most ReportFiles.INLINE_MAX). */
        byte[] read() throws IOException {
            if (bytes != null) return bytes;
            try (InputStream in = open()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream((int) Math.min(size(), Integer.MAX_VALUE - 8));
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                return b.toByteArray();
            }
        }
    }

    /** What goes into the event; the texts are already as in the zip (hidden addresses and names stay hidden). */
    static final class Report {
        String what = "", about = "";
        /** The report's id, made when its form opened: its number for the person, and a tag on each event sent. */
        String id = "";
        /** reports.json: the crash and error reports kept here; empty for none. */
        String reports = "";
        /** Files added to the report, in order: inside the event while within FILES_MAX, else to luch-files (6b). */
        java.util.List<Attachment> attachments = new java.util.ArrayList<>();
        /** Where the uploads go: ReportFiles.base of the DSN; send() fills it in. */
        String filesBase = "";
        /** File name in the zip → its text: luch.log, receiver-1.log... */
        Map<String, String> logs = new java.util.LinkedHashMap<>();
        Map<String, String> tags = new java.util.LinkedHashMap<>();
        String version = "", osVersion = "", manufacturer = "", model = "", family = "";

        long filesSize() {
            long n = 0;
            for (Attachment a : attachments) n += a.size();
            return n;
        }
    }

    /** The outcome: the event that went, and the report's number to tell us. */
    static final class Sent {
        final String eventId, number;
        /** The files that went to luch-files; those that did not ("name: why"), left out by the limits included. */
        final java.util.List<String> uploaded = new java.util.ArrayList<>(), notSent = new java.util.ArrayList<>();

        Sent(String eventId, String reportId) {
            this.eventId = eventId;
            this.number = number(reportId.isEmpty() ? eventId : reportId);
        }
    }

    interface Progress {
        void sent(long done, long total);
    }

    private final Dsn dsn;
    /** Waits between an upload's tries (the tests make it instant). */
    ReportFiles.Sleeper sleeper = ms -> {
        for (long left = ms; left > 0 && !this.cancelled; left -= 250) Thread.sleep(Math.min(250, left));   // Cancel ends it
    };
    private volatile HttpURLConnection current;
    private volatile boolean cancelled;

    ReportUpload(Dsn dsn) {
        this.dsn = dsn;
    }

    /**
     * The report's number for the person: "LUCH-" and its id's first 8 hex digits. The id is made when the form
     * opens, and is the event's id too (every try of one report is one event: GlitchTip keeps the first of an id and
     * takes no repeat), and its "report" tag.
     */
    static String number(String eventId) {
        return "LUCH-" + eventId.substring(0, 8).toUpperCase(Locale.ROOT);
    }

    static String newEventId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static String auth(Dsn dsn, String version) {
        return "Sentry sentry_version=7, sentry_key=" + dsn.key + ", sentry_client=luch-android/" + version;
    }

    /**
     * Sends the report as one event under {@code eventId}, the report's own id (ProblemReport): a try whose answer was
     * lost and the queue's try again (ReportQueue) are then one event, as GlitchTip keeps the first of an id. The id
     * also goes in the "report" tag and is the number the person was shown; whatever joins the report later names it. The files go by PROTOCOL.md 6b
     * (ReportFiles): small ones inside the event, the rest to luch-files once the event is in; the event counts as
     * sent even when a file did not go ({@link Sent#notSent} says which).
     */
    Sent send(Report r, String eventId, Date now, Progress progress) throws Failure {
        if (r.filesBase.isEmpty()) r.filesBase = ReportFiles.base(dsn);
        java.util.List<ReportFiles.Placed> placed = ReportFiles.plan(r.attachments);
        byte[] body;
        try {
            byte[] event = event(r, eventId, now, placed).toString().getBytes(StandardCharsets.UTF_8);
            body = envelope(header(eventId, now), "{\"type\":\"event\",\"length\":" + event.length + "}", event);
        } catch (JSONException e) {
            throw new IllegalStateException(e);   // only strings and numbers go in
        }
        long uploads = 0;
        for (ReportFiles.Placed p : placed) if (p.where == ReportFiles.Where.UPLOAD) uploads += p.file.size();
        long total = body.length + uploads;
        post(body, r.version, done -> progress.sent(done, total));
        Sent sent = new Sent(eventId, r.id);
        if (uploads > 0) {
            long[] done = {body.length};
            ReportFiles.Result up = ReportFiles.upload(r.filesBase, eventId, placed, "luch-android/" + r.version,
                    sleeper, n -> progress.sent(done[0] += n, Math.max(total, done[0])), this::cancelled);
            sent.uploaded.addAll(up.uploaded);
            sent.notSent.addAll(up.failed);
        }
        for (ReportFiles.Placed p : placed) {
            if (p.where == ReportFiles.Where.LEFT_OUT) sent.notSent.add(p.name + ": too big");
            if (p.where == ReportFiles.Where.INLINE && p.file.bytes == null && !p.file.file.canRead()) {
                sent.notSent.add(p.name + ": unreadable");
            }
        }
        progress.sent(total, total);
        return sent;
    }

    /** One event made elsewhere (AutoReports: a crash or a failure), in one envelope; nothing attached. */
    void sendEvent(JSONObject event, String version) throws Failure {
        byte[] payload = event.toString().getBytes(StandardCharsets.UTF_8);
        if (payload.length > EVENT_MAX) throw new Failure(Why.TOO_BIG, 0, payload.length + " bytes");
        String eventId = event.optString("event_id");
        post(envelope(header(eventId, new Date()), "{\"type\":\"event\",\"length\":" + payload.length + "}", payload),
                version, done -> { });
    }

    /** Stops a send under way (the person pressed Cancel); {@link #send} then fails, unless the event is in. */
    void cancel() {
        cancelled = true;
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }

    boolean cancelled() {
        return cancelled;
    }

    static String header(String eventId, Date now) {
        return "{\"event_id\":\"" + eventId + "\",\"sent_at\":\"" + iso(now) + "\"}";
    }

    /** One item: the envelope header, the item header and the payload, each line ended by a newline. */
    static byte[] envelope(String header, String itemHeader, byte[] payload) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(payload.length + header.length() + itemHeader.length() + 3);
        byte[] h = (header + "\n" + itemHeader + "\n").getBytes(StandardCharsets.UTF_8);
        b.write(h, 0, h.length);
        b.write(payload, 0, payload.length);
        b.write('\n');
        return b.toByteArray();
    }

    /** The event: an "info" message with the report in tags, contexts and extra. */
    static JSONObject event(Report r, String eventId, Date now) throws JSONException {
        return event(r, eventId, now, ReportFiles.plan(r.attachments));
    }

    static JSONObject event(Report r, String eventId, Date now, java.util.List<ReportFiles.Placed> placed)
            throws JSONException {
        JSONObject tags = new JSONObject();
        for (Map.Entry<String, String> t : r.tags.entrySet()) {
            String v = t.getValue() == null ? "" : t.getValue().replace('\n', ' ').trim();
            if (!v.isEmpty()) tags.put(t.getKey(), v.length() > 200 ? v.substring(0, 200) : v);
        }
        boolean voice = false;
        for (Attachment a : r.attachments) voice |= a.mime.startsWith("audio/");
        if (voice) tags.put("voice", "recorded");
        if (!r.id.isEmpty()) tags.put("report", r.id);
        JSONObject extra = new JSONObject().put("what_happened", r.what);
        // What the texts take once in JSON (a newline is two bytes there); 16 KB for the rest of the event. The files
        // first, whole: they are what the person gave; the logs' ends take what is left.
        int room = EVENT_MAX - 16 * 1024 - json(r.what) - tags.toString().length();
        JSONArray list = new JSONArray(), uploads = new JSONArray(), leftOut = new JSONArray();
        for (ReportFiles.Placed p : placed) {
            Attachment a = p.file;
            if (p.where == ReportFiles.Where.UPLOAD) {
                uploads.put(new JSONObject().put("name", p.name).put("mime", a.mime).put("bytes", a.size())
                        .put("title", a.title).put("url", r.filesBase + eventId + "/" + p.name));
                continue;
            }
            byte[] bytes = null;
            if (p.where == ReportFiles.Where.INLINE) {
                try {
                    bytes = a.read();
                } catch (IOException e) {
                    bytes = null;   // gone from the cache: said below as left out
                }
            }
            if (bytes == null) {
                leftOut.put(new JSONObject().put("name", p.name).put("mime", a.mime).put("bytes", a.size())
                        .put("title", a.title).put("why", p.where == ReportFiles.Where.LEFT_OUT ? "too big" : "unreadable"));
                continue;
            }
            String b64 = LogShare.base64(bytes, 0, bytes.length);
            extra.put(FILE_PREFIX + p.name, b64);
            room -= json(b64) + json(FILE_PREFIX + p.name) + 2;
            list.put(new JSONObject().put("name", p.name).put("mime", a.mime).put("bytes", bytes.length)
                    .put("title", a.title).put("key", FILE_PREFIX + p.name)
                    .put("how", "base64 in extra; tools/report_files.py LUCH-… writes it out"));
        }
        if (list.length() > 0) {
            extra.put("attachments", list);
            room -= json(list.toString());
        }
        if (uploads.length() > 0) {
            extra.put("uploads", uploads);
            tags.put("uploads", String.valueOf(uploads.length()));
            room -= json(uploads.toString());
        }
        if (leftOut.length() > 0) {
            extra.put("left_out", leftOut);
            room -= json(leftOut.toString());
        }
        String about = fit(r.about, room);
        extra.put("about.txt", about);
        room -= json(about);
        if (!r.reports.isEmpty()) {
            String reports = fit(r.reports, room);
            extra.put("reports.json", reports);
            room -= json(reports);
        }
        for (Map.Entry<String, String> l : r.logs.entrySet()) {
            String t = room < 1024 ? "" : fit(l.getValue(), room);   // not a scrap of a line or two
            extra.put(l.getKey(), t.isEmpty() && !l.getValue().isEmpty() ? "(left out: too much already; see the zip)" : t);
            room -= json(t);
        }
        return new JSONObject()
                .put("event_id", eventId)
                .put("timestamp", iso(now))
                .put("level", "info")
                .put("logger", "luch.report")
                .put("platform", "java")
                .put("release", "luch-android@" + r.version)
                .put("environment", ENVIRONMENT)
                .put("message", new JSONObject().put("formatted", "Problem report: " + title(r)))
                .put("tags", tags)
                .put("contexts", new JSONObject()
                        .put("os", new JSONObject().put("name", "Android").put("version", r.osVersion))
                        .put("device", new JSONObject().put("manufacturer", r.manufacturer).put("model", r.model)
                                .put("family", r.family)))
                .put("extra", extra);
    }

    /** The event's title: the first line written, else what the first file is ("(voice recording, 0:42)"). */
    static String title(Report r) {
        if (r.what.trim().isEmpty() && !r.attachments.isEmpty() && !r.attachments.get(0).title.isEmpty()) {
            return "(" + r.attachments.get(0).title + ")";
        }
        return firstLine(r.what);
    }

    /**
     * Whether Send should first ask for a few words (LUCH-3: reports with nothing written): the field empty, no
     * recording and no files, and not asked yet on this form. The second press sends the log as it is.
     */
    static boolean askFirst(String what, boolean voice, boolean files, boolean askedBefore) {
        return !askedBefore && !voice && !files && (what == null || what.trim().isEmpty());
    }

    static String firstLine(String what) {
        String t = what == null ? "" : what.trim();
        if (t.isEmpty()) return "(nothing written)";
        int nl = t.indexOf('\n');
        String line = (nl < 0 ? t : t.substring(0, nl)).trim();
        return line.length() > 120 ? line.substring(0, 119) + "…" : line;
    }

    /** The end of {@code text} in at most {@code max} UTF-8 bytes, from the start of a line. */
    static String tail(String text, int max) {
        if (text == null || max <= 0) return "";
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        if (b.length <= max) return text;
        int from = b.length - max;
        while (from < b.length && b[from - 1] != '\n') from++;
        if (from == b.length) {
            // One long line: cut it, not in the middle of a character.
            from = b.length - max;
            while (from < b.length && (b[from] & 0xC0) == 0x80) from++;
        }
        return new String(b, from, b.length - from, StandardCharsets.UTF_8);
    }

    /** The end of {@code text}, at most LOG_TAIL bytes, that takes at most {@code room} bytes in JSON. */
    private static String fit(String text, int room) {
        int max = Math.min(LOG_TAIL, room);
        String t = tail(text, max);
        int size = json(t);
        if (size > room) t = tail(text, (int) ((long) max * room / size) - 1);   // escapes took more: once smaller
        return json(t) > room ? "" : t;
    }

    /** What {@code s} takes in the event as Android's org.json writes it: each '/' as "\\/" (the JVM's does not). */
    private static int json(String s) {
        String q = JSONObject.quote(s).replace("\\/", "/");
        int slashes = 0;
        for (int i = 0; i < q.length(); i++) if (q.charAt(i) == '/') slashes++;
        return q.getBytes(StandardCharsets.UTF_8).length + slashes;
    }

    static String iso(Date d) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(d);
    }

    private interface Sending {
        void sent(long done);
    }

    private void post(byte[] body, String version, Sending progress) throws Failure {
        if (cancelled) throw new Failure(Why.NETWORK, 0, "cancelled");
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) URI.create(dsn.envelope).toURL().openConnection();
            current = c;
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            c.setRequestProperty("Content-Type", "application/x-sentry-envelope");
            c.setRequestProperty("X-Sentry-Auth", auth(dsn, version));
            c.setRequestProperty("User-Agent", "luch-android/" + version);
            try (OutputStream out = c.getOutputStream()) {
                for (int off = 0; off < body.length; off += 16 * 1024) {
                    int n = Math.min(16 * 1024, body.length - off);
                    out.write(body, off, n);
                    progress.sent(off + n);
                }
            }
            int status = c.getResponseCode();
            if (status >= 200 && status < 300) {
                read(c.getInputStream());
                return;
            }
            String detail = detail(read(c.getErrorStream()));
            Failure f = new Failure(why(status), status, detail);
            f.retryAfterMs = retryAfter(c.getHeaderField("Retry-After"), System.currentTimeMillis());
            throw f;
        } catch (IOException e) {
            throw new Failure(Why.NETWORK, 0, cancelled ? "cancelled" : String.valueOf(e.getMessage()));
        } finally {
            current = null;
            if (c != null) c.disconnect();
        }
    }

    /**
     * What a status means for the report: 413 too big, 429 too many, a 4xx refused (never tried again) except a
     * timeout (408) or too early (425); anything else (a 5xx, a proxy's 3xx) a server's trouble, tried again.
     */
    static Why why(int status) {
        if (status == 413) return Why.TOO_BIG;
        if (status == 429) return Why.TOO_MANY;
        if (status >= 400 && status < 500 && status != 408 && status != 425) return Why.REFUSED;
        return Why.SERVER;
    }

    /** Retry-After in ms: seconds, or an HTTP date; 0 for none or nonsense, at most a day. */
    static long retryAfter(String value, long now) {
        if (value == null || value.trim().isEmpty()) return 0;
        String v = value.trim();
        long ms;
        try {
            ms = Long.parseLong(v) * 1000;
        } catch (NumberFormatException notSeconds) {
            SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("GMT"));
            try {
                ms = f.parse(v).getTime() - now;
            } catch (java.text.ParseException | RuntimeException e) {
                return 0;
            }
        }
        return Math.max(0, Math.min(ms, 24L * 3600_000));
    }

    /** What a refusal says: {"detail":...} (GlitchTip), {"error":...}, else the start of the body. */
    static String detail(String body) {
        String b = body == null ? "" : body.trim();
        try {
            JSONObject o = new JSONObject(b);
            String d = o.optString("detail", o.optString("error", ""));
            if (!d.isEmpty()) b = d;
        } catch (JSONException notJson) {
            // a proxy's page: its start says enough
        }
        b = b.replaceAll("\\s+", " ");
        return b.length() > 200 ? b.substring(0, 200) : b;
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while (b.size() < 16 * 1024 && (n = s.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
