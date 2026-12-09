// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A report's files (PROTOCOL.md 6b): which go inside the event and which to luch-files after it, under which names,
 * and the uploads with their retries. The same rules on every device: luch-parity's spec/report_files.json holds
 * them as tables. Plain Java, for the JVM tests.
 */
final class ReportFiles {
    /** The files inside the event together, before base64. */
    static final long INLINE_MAX = 280 * 1024;
    /** What luch-files takes: each file, per event, how many. */
    static final long UPLOAD_MAX = 200L << 20, EVENT_UPLOADS_MAX = 400L << 20;
    static final int UPLOADS_MAX = 12;
    static final int NAME_MAX = 80;
    /** Pauses (s) before each retry: a network error, 400 incomplete, 429, 503; and 403 event_unknown. */
    static final int[] AGAIN = {2, 4, 8, 16}, QUEUE = {5, 10, 20, 40};
    static final int RETRY_AFTER_MAX = 60;
    private static final Set<String> STOP_REST = new HashSet<>(Arrays.asList(
            "event_unknown", "event_expired", "event_too_large", "too_many_files", "storage_full"));
    private static final int CONNECT_MS = 20_000, READ_MS = 60_000;
    /** Files over this are asked about with luch-files' pre-check (OPTIONS ...?size=N) before their body goes. */
    static final long CHECK_OVER = 1 << 20;

    enum Where { INLINE, UPLOAD, LEFT_OUT }

    /** One file of the report, where it goes and the name it goes under. */
    static final class Placed {
        final ReportUpload.Attachment file;
        final String name;
        final Where where;

        Placed(ReportUpload.Attachment file, String name, Where where) {
            this.file = file;
            this.name = name;
            this.where = where;
        }
    }

    private ReportFiles() {
    }

    /** In order: inline while the inline ones stay within INLINE_MAX; else uploaded within luch-files' limits. */
    static List<Placed> plan(List<ReportUpload.Attachment> files) {
        List<Placed> out = new ArrayList<>();
        Set<String> taken = new HashSet<>();
        long inline = 0, uploaded = 0;
        int uploads = 0;
        for (ReportUpload.Attachment a : files) {
            String name = unique(safeName(a.name), taken);
            long size = a.size();
            Where w;
            if (inline + size <= INLINE_MAX) {
                w = Where.INLINE;
                inline += size;
            } else if (size <= UPLOAD_MAX && uploads < UPLOADS_MAX && uploaded + size <= EVENT_UPLOADS_MAX) {
                w = Where.UPLOAD;
                uploads++;
                uploaded += size;
            } else {
                w = Where.LEFT_OUT;
            }
            out.add(new Placed(a, name, w));
        }
        return out;
    }

    /** {@code [A-Za-z0-9._-]}, 1 to 80, not starting with a dot. */
    static String safeName(String raw) {
        StringBuilder b = new StringBuilder();
        String s = raw == null ? "" : raw;
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            b.append(ok ? (char) c : '-');
        }
        String n = dropDots(b.toString());
        if (n.length() > NAME_MAX) n = dropDots(n.substring(n.length() - NAME_MAX));
        return n.isEmpty() ? "file" : n;
    }

    private static String dropDots(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == '.') i++;
        return s.substring(i);
    }

    /** {@code name}, or with -2, -3... before its extension when taken; then taken. */
    static String unique(String name, Set<String> taken) {
        String n = name;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        for (int k = 2; taken.contains(n); k++) {
            String suffix = "-" + k + ext;
            if (suffix.length() > NAME_MAX) suffix = suffix.substring(suffix.length() - NAME_MAX);   // an odd extension
            int cut = Math.min(stem.length(), Math.max(0, stem.length() + suffix.length() - NAME_MAX));
            n = dropDots(stem.substring(cut) + suffix);
            if (n.isEmpty()) n = "file-" + k;
        }
        taken.add(n);
        return n;
    }

    /** {@code <scheme>://<host[:port]>/luch-files/}, from the DSN's envelope address. */
    static String base(ReportUpload.Dsn dsn) {
        URI u = URI.create(dsn.envelope);
        String host = u.getHost().contains(":") ? "[" + u.getHost() + "]" : u.getHost();
        return u.getScheme() + "://" + host + (u.getPort() > 0 ? ":" + u.getPort() : "") + "/luch-files/";
    }

    /** What to do after one answer. */
    static final class Step {
        final boolean done, retry, stopRest;
        final int pauseS;

        private Step(boolean done, boolean retry, boolean stopRest, int pauseS) {
            this.done = done;
            this.retry = retry;
            this.stopRest = stopRest;
            this.pauseS = pauseS;
        }

        static final Step DONE = new Step(true, false, false, 0);

        static Step failed(boolean stopRest) {
            return new Step(false, false, stopRest, 0);
        }

        static Step again(int s) {
            return new Step(false, true, false, s);
        }
    }

    /**
     * After {@code retries} retries so far, one answer: {@code status} 0 for a network error, {@code error} its code,
     * {@code retryAfter} the header (null for none), {@code sameSha} whether a 409's sha256 is the file's.
     */
    static Step next(int retries, int status, String error, String retryAfter, boolean sameSha) {
        if (status == 200 || status == 201) return Step.DONE;
        if (status == 409 && "exists".equals(error)) return sameSha ? Step.DONE : Step.failed(false);
        boolean queue = status == 403 && "event_unknown".equals(error);
        boolean again = status == 0 || (status == 400 && "incomplete".equals(error)) || status == 429 || status == 503;
        if (queue || again) {
            if (retries >= AGAIN.length) return Step.failed(queue);
            int pause = (queue ? QUEUE : AGAIN)[retries];
            if (!queue && retryAfter != null) {
                try {
                    pause = Math.max(0, Math.min(RETRY_AFTER_MAX, Integer.parseInt(retryAfter.trim())));
                } catch (NumberFormatException notSeconds) {
                    // an HTTP date: the schedule's pause
                }
            }
            return Step.again(pause);
        }
        return Step.failed(error != null && STOP_REST.contains(error));
    }

    interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    interface Progress {
        void sent(long bytes);
    }

    /** Whether the person cancelled (java.util.function is Android 7). */
    interface Cancelled {
        boolean now();
    }

    /** How the uploads went: the names that went, and those that did not with why. */
    static final class Result {
        final List<String> uploaded = new ArrayList<>();
        final List<String> failed = new ArrayList<>();
    }

    /** One answer of luch-files. */
    private static final class Answer {
        final int status;
        final String error, sha, retryAfter;

        Answer(int status, String error, String sha, String retryAfter) {
            this.status = status;
            this.error = error;
            this.sha = sha;
            this.retryAfter = retryAfter;
        }
    }

    /**
     * PUTs each {@link Where#UPLOAD} file of {@code placed} to {@code base}{@code eventId}/name, after the event is in.
     * Never throws: a file that did not go is in {@link Result#failed} ("name: why").
     */
    static Result upload(String base, String eventId, List<Placed> placed, String userAgent, Sleeper sleeper,
            Progress progress, Cancelled cancelled) {
        Result r = new Result();
        boolean stopped = false;
        boolean noCheck = false;   // the service does not know the question (405, 501): the PUT is it
        for (Placed p : placed) {
            if (p.where != Where.UPLOAD) continue;
            if (stopped || cancelled.now()) {
                r.failed.add(p.name + ": " + (stopped ? "left out" : "cancelled"));
                continue;
            }
            String sha = null;
            boolean big = p.file.size() > CHECK_OVER, ask = big;
            for (int retries = 0; ; retries++) {
                String url = base + eventId + "/" + p.name;
                // A big file is asked about first: a refusal while its body goes is lost in a failed write.
                Answer a = ask && !noCheck ? check(url, p.file.size(), userAgent) : null;
                if (a != null && (a.status == 405 || a.status == 501)) noCheck = true;
                if (a == null || a.status / 100 == 2 || noCheck) {
                    a = put(url, p.file, userAgent, progress, cancelled);
                    // The PUT's own 429 or 503: the next try is the PUT again, a question would cost a second
                    // request of the rate the 429 asked to wait for.
                    ask = big && !(a.status == 429 || a.status == 503);
                }
                if (a.status == 409 && sha == null) sha = sha256(p.file);
                Step s = next(retries, a.status, a.error, a.retryAfter, a.sha != null && a.sha.equals(sha));
                if (s.done) {
                    r.uploaded.add(p.name);
                    break;
                }
                if (!s.retry || cancelled.now()) {
                    r.failed.add(p.name + ": " + (a.status == 0 ? "network" : a.status + " " + a.error));
                    stopped = s.stopRest;
                    break;
                }
                try {
                    sleeper.sleep(s.pauseS * 1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    r.failed.add(p.name + ": cancelled");
                    stopped = true;
                    break;
                }
            }
        }
        return r;
    }

    /**
     * luch-files' pre-check: 204 when a PUT of {@code size} bytes would be taken now, else the refusal the PUT would
     * get (405 from a service without it: then the PUT is the question).
     */
    private static Answer check(String url, long size, String userAgent) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) URI.create(url + "?size=" + size).toURL().openConnection();
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(READ_MS);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("OPTIONS");
            c.setRequestProperty("User-Agent", userAgent);
            return answer(c, c.getResponseCode());
        } catch (IOException e) {
            return new Answer(0, "network", null, null);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static Answer answer(HttpURLConnection c, int status) throws IOException {
        String body = read(status < 400 ? c.getInputStream() : c.getErrorStream());
        String error = "", sha = null;
        try {
            JSONObject o = new JSONObject(body);
            error = o.optString("error", "");
            sha = o.has("sha256") ? o.optString("sha256") : null;
        } catch (JSONException notJson) {
            // empty (204) or a proxy's page
        }
        return new Answer(status, error, sha, c.getHeaderField("Retry-After"));
    }

    private static Answer put(String url, ReportUpload.Attachment f, String userAgent, Progress progress,
            Cancelled cancelled) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(READ_MS);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("PUT");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(f.size());
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setRequestProperty("User-Agent", userAgent);
            IOException cut = null;
            try (OutputStream out = c.getOutputStream(); InputStream in = f.open()) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled.now()) return new Answer(0, "cancelled", null, null);
                    out.write(buf, 0, n);
                    progress.sent(n);
                }
            } catch (IOException e) {
                cut = e;
            }
            int status;
            try {
                // luch-files may refuse before it reads the body (an event not in yet, a name taken): the write then
                // fails, but its answer is often there to read, and says what to do better than "network".
                status = c.getResponseCode();
            } catch (IOException e) {
                throw cut != null ? cut : e;
            }
            if (cut != null && status < 300) throw cut;
            return answer(c, status);
        } catch (IOException e) {
            return new Answer(0, "network", null, null);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    static String sha256(ReportUpload.Attachment f) {
        try (InputStream in = f.open()) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) d.update(buf, 0, n);
            StringBuilder b = new StringBuilder();
            for (byte x : d.digest()) b.append(String.format(Locale.ROOT, "%02x", x));
            return b.toString();
        } catch (IOException | NoSuchAlgorithmException e) {
            return "";
        }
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
