// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Crashes and failures (Reports) go to the project's GlitchTip by themselves, in builds that carry a report DSN and
 * unless the person turned it off ("Send crash reports by themselves" on the status screen). What goes is the report
 * as a sender would see it (PROTOCOL.md 6): what failed, the stack, the hardware, the version; never the log, and
 * Reports already hides addresses. A crash is sent on the next start, as the process is gone by then.
 *
 * <p>Each failure is one GlitchTip issue (its fingerprint is the report's signature); a repeat is sent again at most
 * once an hour, and no more than {@link #DAILY} events go in a day, so a failure in a loop cannot flood the server.
 */
final class AutoReports {
    static final String PREF = "auto_reports";
    static final int DAILY = 30;
    static final long REPEAT_MS = TimeUnit.HOURS.toMillis(1);
    private static final long RETRY_MS = TimeUnit.MINUTES.toMillis(5);

    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "luch-auto-report");
        t.setDaemon(true);
        return t;
    });
    private static boolean retrying;

    private AutoReports() {
    }

    /** Whether this build can send at all: it has a DSN. */
    static boolean available() {
        return ReportUpload.Dsn.parse(BuildConfig.REPORT_DSN) != null;
    }

    /** On unless the person turned it off, and only where there is somewhere to send to. */
    static boolean enabled(Context context) {
        return available() && prefs(context).getBoolean(PREF, true);
    }

    static void setEnabled(Context context, boolean on) {
        prefs(context).edit().putBoolean(PREF, on).apply();
        if (on) kick(context);
    }

    /** Sends what is due, on a thread of its own; called when a report is kept and when the app starts. */
    static void kick(Context context) {
        if (!enabled(context)) return;
        Context app = context.getApplicationContext();
        try {
            WORKER.execute(() -> run(app));
        } catch (RuntimeException ignored) {
            // the process is going: the next start sends it
        }
    }

    private static void run(Context app) {
        ReportUpload.Dsn dsn = ReportUpload.Dsn.parse(BuildConfig.REPORT_DSN);
        if (dsn == null || !enabled(app)) return;
        boolean failed = false;
        for (JSONObject r : Reports.all(app)) {
            long now = System.currentTimeMillis();
            if (!due(r, now)) continue;
            if (!takeFromDailyBudget(app, now)) break;
            String eventId = ReportUpload.newEventId();
            try {
                new ReportUpload(dsn).sendEvent(event(r, eventId, new Date(now), BuildConfig.VERSION_NAME,
                        BuildConfig.APPLICATION_ID, BuildConfig.FLAVOR), BuildConfig.VERSION_NAME);
                Reports.uploaded(app, r.optString("id"), r.optInt("count", 1), now);
                Log.i(LuchService.TAG, "report sent by itself: " + r.optString("kind") + " "
                        + ReportUpload.number(eventId));
            } catch (ReportUpload.Failure f) {
                Log.w(LuchService.TAG, "report not sent by itself: " + f.getMessage());
                failed = f.why == ReportUpload.Why.NETWORK || f.why == ReportUpload.Why.SERVER
                        || f.why == ReportUpload.Why.TOO_MANY;
                if (!failed) Reports.uploaded(app, r.optString("id"), r.optInt("count", 1), now); // refused: not again
                break;
            } catch (JSONException | RuntimeException e) {
                Log.w(LuchService.TAG, "report not sent by itself", e);
                Reports.uploaded(app, r.optString("id"), r.optInt("count", 1), now);
            }
        }
        synchronized (AutoReports.class) {
            if (failed && !retrying) {
                retrying = true;
                WORKER.schedule(() -> {
                    synchronized (AutoReports.class) {
                        retrying = false;
                    }
                    run(app);
                }, RETRY_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    /** New since the last send, and not sent within the hour (a repeat only counts up in between). */
    static boolean due(JSONObject r, long now) {
        int count = r.optInt("count", 1);
        int sent = r.optInt("auto_sent_count", 0);
        if (count <= sent) return false;
        long at = r.optLong("auto_sent_at", 0);
        return sent == 0 || now - at >= REPEAT_MS;
    }

    private static synchronized boolean takeFromDailyBudget(Context app, long now) {
        SharedPreferences p = prefs(app);
        long day = now / TimeUnit.DAYS.toMillis(1);
        int used = p.getLong("auto_reports_day", -1) == day ? p.getInt("auto_reports_used", 0) : 0;
        if (used >= DAILY) return false;
        p.edit().putLong("auto_reports_day", day).putInt("auto_reports_used", used + 1).apply();
        return true;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("luch", Context.MODE_PRIVATE);
    }

    // ---- the event ----------------------------------------------------------------------------------------------

    /**
     * A Sentry event for one report: a fatal crash or an error, its stack as an exception, grouped by signature. Its
     * release is the version that met the error (the report's "app"), not the one sending it ({@code version}, a tag
     * of its own): a report kept over an update would otherwise be counted against the new version.
     */
    static JSONObject event(JSONObject r, String eventId, Date now, String version, String appId, String flavor)
            throws JSONException {
        String kind = r.optString("kind", "error");
        String what = r.optString("what", "");
        JSONObject tags = new JSONObject()
                .put("kind", kind)
                .put("app_id", appId)
                .put("flavor", flavor)
                .put("hardware", r.optString("hardware"))
                .put("sdk", String.valueOf(r.optInt("sdk")))
                .put("thread", r.optString("thread"))
                .put("sent_by", version);
        JSONObject extra = new JSONObject()
                .put("count", r.optInt("count", 1))
                .put("details", r.optJSONObject("details") == null ? new JSONObject() : r.optJSONObject("details"))
                .put("first_time", ReportUpload.iso(new Date(r.optLong("time", now.getTime()))));
        if (r.has("last_time")) extra.put("last_time", ReportUpload.iso(new Date(r.optLong("last_time"))));
        if (r.optJSONObject("play") != null) extra.put("play", r.optJSONObject("play"));
        String device = r.optString("device", "");
        int space = device.indexOf(' ');
        JSONObject e = new JSONObject()
                .put("event_id", eventId)
                .put("timestamp", ReportUpload.iso(now))
                .put("level", "crash".equals(kind) ? "fatal" : "error")
                .put("logger", "luch.auto")
                .put("platform", "java")
                .put("release", "luch-android@" + recordedBy(r, version))
                .put("environment", ReportUpload.ENVIRONMENT)
                .put("fingerprint", new JSONArray().put(r.optString("signature", kind + "|" + what)))
                .put("tags", tags)
                .put("contexts", new JSONObject()
                        .put("os", new JSONObject().put("name", "Android").put("version", r.optString("android")))
                        .put("device", new JSONObject()
                                .put("manufacturer", space < 0 ? device : device.substring(0, space))
                                .put("model", space < 0 ? device : device.substring(space + 1))
                                .put("family", r.optString("hardware"))))
                .put("extra", extra);
        JSONArray values = exceptions(r.optString("stack", ""));
        if (values.length() > 0) {
            e.put("exception", new JSONObject().put("values", values));
            if (!"crash".equals(kind)) e.put("message", new JSONObject().put("formatted", ReportUpload.firstLine(what)));
        } else {
            e.put("message", new JSONObject().put("formatted", ReportUpload.firstLine(what)));
        }
        return e;
    }

    /** The version a report was written by: its "app", the sender's {@code version} when it has none or "?". */
    static String recordedBy(JSONObject r, String version) {
        String app = r.optString("app", "");
        return app.isEmpty() || "?".equals(app) ? version : app;
    }

    // A class name: dotted (also R8's short ones like "y0.q1", which have no capital to go by), or a bare one ending
    // in Exception, Error or Throwable.
    private static final Pattern HEAD = Pattern.compile("^(?:Caused by: )?((?:[\\w$]+\\.)+[\\w$]+|[\\w$]*(?:Exception|"
            + "Error|Throwable))(?::\\s?(.*))?$");
    private static final Pattern FRAME = Pattern.compile("^at ([\\w$.<>]+)\\.([\\w$<>-]+)\\(([^)]*)\\)$");

    /**
     * A Java stack as printed ({@code printStackTrace}) to Sentry's exception values: the cause chain oldest first,
     * each with its frames oldest first, as Sentry wants them.
     */
    static JSONArray exceptions(String stack) throws JSONException {
        List<JSONObject> chain = new ArrayList<>();
        JSONObject current = null;
        List<JSONObject> frames = null;
        for (String raw : stack.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("...") || line.startsWith("Suppressed:")) continue;
            Matcher f = FRAME.matcher(line);
            if (f.matches()) {
                if (frames == null) continue;
                String module = f.group(1);
                String where = f.group(3);
                JSONObject frame = new JSONObject().put("module", module).put("function", f.group(2))
                        .put("in_app", module.startsWith("ru.toxblh.luch"));
                int colon = where.lastIndexOf(':');
                if (colon > 0) {
                    frame.put("filename", where.substring(0, colon));
                    try {
                        frame.put("lineno", Integer.parseInt(where.substring(colon + 1)));
                    } catch (NumberFormatException ignored) {
                        // "Unknown Source:3" and the like: the file is enough
                    }
                } else {
                    frame.put("filename", where);
                }
                frames.add(frame);
                continue;
            }
            Matcher h = HEAD.matcher(line);
            if (h.matches() && (current == null || line.startsWith("Caused by: "))) {
                if (current != null) close(current, frames);
                String type = h.group(1);
                int dot = type.lastIndexOf('.');
                current = new JSONObject().put("type", dot < 0 ? type : type.substring(dot + 1))
                        .put("value", h.group(2) == null ? "" : h.group(2));
                if (dot > 0) current.put("module", type.substring(0, dot));
                frames = new ArrayList<>();
                chain.add(current);
            }
        }
        if (current != null) close(current, frames);
        Collections.reverse(chain);   // printed outermost first; Sentry wants the cause first
        JSONArray out = new JSONArray();
        for (JSONObject c : chain) out.put(c);
        return out;
    }

    private static void close(JSONObject exception, List<JSONObject> frames) throws JSONException {
        if (frames == null || frames.isEmpty()) return;
        JSONArray f = new JSONArray();
        for (int i = frames.size() - 1; i >= 0; i--) f.put(frames.get(i));   // printed newest first
        exception.put("stacktrace", new JSONObject().put("frames", f));
    }

    // ---- metrics ------------------------------------------------------------------------------------------

    static final long METRIC_MS = TimeUnit.DAYS.toMillis(1);

    /**
     * Counts something that is not a failure of Luch's, so it is never a report a sender sees (PROTOCOL.md 6): a
     * GlitchTip event at level info, one issue per {@code name} and {@code key} ("cannot_decode",
     * "video/x-vnd.on2.vp9|2160p"), at most once a day per device and from the same daily budget as reports: how
     * many TVs a day meet it, not how often one does. Only where reports go by themselves.
     */
    static void metric(Context context, String name, String key, String message, JSONObject tags, JSONObject extra) {
        if (!enabled(context)) return;
        Context app = context.getApplicationContext();
        String pref = "metric_at|" + name + "|" + key;
        try {
            WORKER.execute(() -> {
                ReportUpload.Dsn dsn = ReportUpload.Dsn.parse(BuildConfig.REPORT_DSN);
                long now = System.currentTimeMillis();
                if (dsn == null || !metricDue(prefs(app).getLong(pref, 0), now)) return;
                if (!takeFromDailyBudget(app, now)) return;
                prefs(app).edit().putLong(pref, now).apply();
                try {
                    new ReportUpload(dsn).sendEvent(metricEvent(name, key, message, tags, extra,
                            ReportUpload.newEventId(), new Date(now), BuildConfig.VERSION_NAME,
                            BuildConfig.APPLICATION_ID, BuildConfig.FLAVOR, android.os.Build.MANUFACTURER,
                            android.os.Build.MODEL, android.os.Build.HARDWARE, android.os.Build.VERSION.RELEASE,
                            android.os.Build.VERSION.SDK_INT), BuildConfig.VERSION_NAME);
                    Log.i(LuchService.TAG, "metric sent: " + name + " " + key);
                } catch (ReportUpload.Failure | JSONException | RuntimeException e) {
                    Log.w(LuchService.TAG, "metric not sent: " + e.getMessage());   // a count, not worth a retry
                }
            });
        } catch (RuntimeException ignored) {
            // the process is going
        }
    }

    static boolean metricDue(long last, long now) {
        return last <= 0 || now - last >= METRIC_MS;
    }

    static JSONObject metricEvent(String name, String key, String message, JSONObject tags, JSONObject extra,
            String eventId, Date now, String version, String appId, String flavor, String manufacturer, String model,
            String hardware, String android, int sdk) throws JSONException {
        JSONObject t = new JSONObject()
                .put("kind", "metric")
                .put("metric", name)
                .put("app_id", appId)
                .put("flavor", flavor)
                .put("hardware", hardware)
                .put("sdk", String.valueOf(sdk));
        if (tags != null) {
            for (java.util.Iterator<String> it = tags.keys(); it.hasNext(); ) {
                String k = it.next();
                t.put(k, tags.optString(k));
            }
        }
        return new JSONObject()
                .put("event_id", eventId)
                .put("timestamp", ReportUpload.iso(now))
                .put("level", "info")
                .put("logger", "luch.metric")
                .put("platform", "java")
                .put("release", "luch-android@" + version)
                .put("environment", ReportUpload.ENVIRONMENT)
                .put("fingerprint", new JSONArray().put("metric|" + name + "|" + key))
                .put("tags", t)
                .put("contexts", new JSONObject()
                        .put("os", new JSONObject().put("name", "Android").put("version", android))
                        .put("device", new JSONObject().put("manufacturer", manufacturer).put("model", model)
                                .put("family", hardware)))
                .put("extra", extra == null ? new JSONObject() : extra)
                .put("message", new JSONObject().put("formatted", message));
    }
}
