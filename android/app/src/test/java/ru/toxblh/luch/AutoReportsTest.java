// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Date;

/** What AutoReports sends a GlitchTip for a kept report, and when it sends it again. */
public class AutoReportsTest {
    private static final Date NOW = new Date(1_800_000_000_123L);

    private static final String CRASH = "java.lang.ExceptionInInitializerError\n"
            + "\tat ru.toxblh.luch.ProblemReport.names(ProblemReport.java:387)\n"
            + "\tat ru.toxblh.luch.ProblemReport.build(ProblemReport.java:288)\n"
            + "\tat java.lang.Thread.run(Thread.java:1012)\n"
            + "Caused by: java.util.regex.PatternSyntaxException: Syntax error U_REGEX_BAD_INTERVAL near index 12\n"
            + "\tat com.android.icu.util.regex.PatternNative.compileImpl(Native Method)\n"
            + "\tat ru.toxblh.luch.Redact.<clinit>(Redact.java:31)\n"
            + "\t... 3 more\n";

    private static JSONObject report(String kind, String what, String stack) throws Exception {
        return new JSONObject()
                .put("id", "55e5e982-d065-427e-bdd3-27829c8bef59")
                .put("kind", kind)
                .put("time", NOW.getTime() - 60_000)
                .put("count", 1)
                .put("what", what)
                .put("thread", "luch-report")
                .put("stack", stack)
                .put("details", new JSONObject().put("codec", "video/avc"))
                .put("app", "0.4")
                .put("android", "14")
                .put("sdk", 34)
                .put("device", "XGIMI XR14A")
                .put("hardware", "mt5896")
                .put("signature", kind + "|" + what + "|first frames");
    }

    @Test
    public void theReleaseIsTheVersionThatMetTheErrorNotTheOneSendingIt() throws Exception {
        JSONObject kept = report("error", "x", "").put("app", "0.5.1");
        JSONObject e = AutoReports.event(kept, "0123456789abcdef0123456789abcdef", NOW, "0.6.1", "ru.toxblh.luch", "github");
        assertEquals("luch-android@0.5.1", e.getString("release"));
        assertEquals("0.6.1", e.getJSONObject("tags").getString("sent_by"));
        assertEquals("0.6.1", AutoReports.recordedBy(report("error", "x", "").put("app", "?"), "0.6.1"));
    }

    @Test
    public void aCrashIsAFatalEventWithItsCauseFirst() throws Exception {
        JSONObject e = AutoReports.event(report("crash", "java.lang.ExceptionInInitializerError", CRASH),
                "0123456789abcdef0123456789abcdef", NOW, "0.4", "ru.toxblh.luch", "github");
        assertEquals("fatal", e.getString("level"));
        assertEquals("luch-android@0.4", e.getString("release"));
        assertEquals("java", e.getString("platform"));
        assertEquals("crash|java.lang.ExceptionInInitializerError|first frames",
                e.getJSONArray("fingerprint").getString(0));
        assertEquals("mt5896", e.getJSONObject("tags").getString("hardware"));
        assertEquals("XGIMI", e.getJSONObject("contexts").getJSONObject("device").getString("manufacturer"));
        assertEquals("XR14A", e.getJSONObject("contexts").getJSONObject("device").getString("model"));
        assertEquals("video/avc", e.getJSONObject("extra").getJSONObject("details").getString("codec"));

        JSONArray values = e.getJSONObject("exception").getJSONArray("values");
        assertEquals(2, values.length());
        JSONObject cause = values.getJSONObject(0), outer = values.getJSONObject(1);
        assertEquals("PatternSyntaxException", cause.getString("type"));
        assertEquals("java.util.regex", cause.getString("module"));
        assertEquals("Syntax error U_REGEX_BAD_INTERVAL near index 12", cause.getString("value"));
        assertEquals("ExceptionInInitializerError", outer.getString("type"));
        assertEquals("", outer.getString("value"));

        // Frames oldest first; ours in_app, the platform's not; "Native Method" has no line.
        JSONArray of = outer.getJSONObject("stacktrace").getJSONArray("frames");
        assertEquals(3, of.length());
        assertEquals("java.lang.Thread", of.getJSONObject(0).getString("module"));
        assertFalse(of.getJSONObject(0).getBoolean("in_app"));
        JSONObject top = of.getJSONObject(2);
        assertEquals("ru.toxblh.luch.ProblemReport", top.getString("module"));
        assertEquals("names", top.getString("function"));
        assertEquals("ProblemReport.java", top.getString("filename"));
        assertEquals(387, top.getInt("lineno"));
        assertTrue(top.getBoolean("in_app"));
        JSONArray cf = cause.getJSONObject("stacktrace").getJSONArray("frames");
        assertEquals("<clinit>", cf.getJSONObject(0).getString("function"));
        assertEquals("Native Method", cf.getJSONObject(1).getString("filename"));
        assertFalse(cf.getJSONObject(1).has("lineno"));
    }

    @Test
    public void aFailureWithoutAStackIsAnErrorMessage() throws Exception {
        JSONObject e = AutoReports.event(report("error", "media: HTTP 410", ""),
                "0123456789abcdef0123456789abcdef", NOW, "0.4-dev", "ru.toxblh.luch.dev", "github");
        assertEquals("error", e.getString("level"));
        assertFalse(e.has("exception"));
        assertEquals("media: HTTP 410", e.getJSONObject("message").getString("formatted"));
        assertEquals("ru.toxblh.luch.dev", e.getJSONObject("tags").getString("app_id"));
    }

    @Test
    public void anErrorWithAStackKeepsItsWordsToo() throws Exception {
        JSONObject e = AutoReports.event(report("error", "audio feed stopped",
                        "java.lang.IllegalStateException\n\tat android.media.MediaCodec.dequeueOutputBuffer(MediaCodec.java:3)\n"),
                "0123456789abcdef0123456789abcdef", NOW, "0.4", "ru.toxblh.luch", "fdroid");
        assertEquals("IllegalStateException",
                e.getJSONObject("exception").getJSONArray("values").getJSONObject(0).getString("type"));
        assertEquals("audio feed stopped", e.getJSONObject("message").getString("formatted"));
    }

    @Test
    public void aRepeatGoesAgainAtMostOnceAnHour() throws Exception {
        long now = NOW.getTime();
        JSONObject r = report("error", "render", "");
        assertTrue("new: due", AutoReports.due(r, now));
        r.put("auto_sent_count", 1).put("auto_sent_at", now);
        assertFalse("sent, nothing new", AutoReports.due(r, now + 1));
        r.put("count", 5);
        assertFalse("repeats within the hour wait", AutoReports.due(r, now + AutoReports.REPEAT_MS - 1));
        assertTrue("and go after it", AutoReports.due(r, now + AutoReports.REPEAT_MS));
    }

    /** R8's short class names have no capital: the exception was dropped and only "sender failed" reached GlitchTip. */
    @Test
    public void anObfuscatedExceptionKeepsItsType() throws Exception {
        JSONArray v = AutoReports.exceptions("y0.q1: timeout\n\tat y0.n2.i(SourceFile:15)\n\tat y0.i2.run(SourceFile:335)\n");
        assertEquals(1, v.length());
        assertEquals("q1", v.getJSONObject(0).getString("type"));
        assertEquals("timeout", v.getJSONObject(0).getString("value"));
        assertEquals(2, v.getJSONObject(0).getJSONObject("stacktrace").getJSONArray("frames").length());
        JSONArray plain = AutoReports.exceptions("java.net.SocketTimeoutException: failed to connect\n\tat java.net.Socket.connect(Socket.java:646)\n");
        assertEquals("SocketTimeoutException", plain.getJSONObject(0).getString("type"));
    }

    @Test
    public void aMetricIsAnInfoEventGroupedByItsNameNotAnError() throws Exception {
        JSONObject e = AutoReports.metricEvent("cannot_decode", "video/x-vnd.on2.vp9|2160p", "cannot decode: VP9 2160p",
                new JSONObject().put("codec", "video/x-vnd.on2.vp9").put("size", "2160p"),
                new JSONObject().put("play", new JSONObject().put("v", 1)),
                "0123456789abcdef0123456789abcdef", NOW, "0.6.3", "ru.toxblh.luch", "github",
                "HUAWEI", "SLG-W09", "KirinT92C", "12", 31);
        assertEquals("info", e.getString("level"));
        assertEquals("luch.metric", e.getString("logger"));
        assertEquals("metric|cannot_decode|video/x-vnd.on2.vp9|2160p", e.getJSONArray("fingerprint").getString(0));
        assertEquals("metric", e.getJSONObject("tags").getString("kind"));
        assertEquals("2160p", e.getJSONObject("tags").getString("size"));
        assertEquals("SLG-W09", e.getJSONObject("contexts").getJSONObject("device").getString("model"));
        assertEquals("luch-android@0.6.3", e.getString("release"));
        assertEquals("cannot decode: VP9 2160p", e.getJSONObject("message").getString("formatted"));
        assertFalse(e.has("exception"));
        assertEquals(1, e.getJSONObject("extra").getJSONObject("play").getInt("v"));
    }

    @Test
    public void aReportCarriesWhatTheTvPlaysAndWhatTheLastPlaybackDid() throws Exception {
        JSONObject play = new JSONObject().put("criteria", "VP9 1080p60 hw")
                .put("last", new JSONObject().put("decoder", "c2.android.vp9.decoder").put("dropped", 180));
        JSONObject e = AutoReports.event(report("error", "media: ERROR_CODE_DECODING_FAILED", "").put("play", play),
                "0123456789abcdef0123456789abcdef", NOW, "0.6.3", "ru.toxblh.luch", "github");
        assertEquals("VP9 1080p60 hw", e.getJSONObject("extra").getJSONObject("play").getString("criteria"));
        assertEquals(180, e.getJSONObject("extra").getJSONObject("play").getJSONObject("last").getInt("dropped"));
        assertFalse(AutoReports.event(report("error", "x", ""), "0123456789abcdef0123456789abcdef", NOW, "0.6.3",
                "ru.toxblh.luch", "github").getJSONObject("extra").has("play"));
    }

    @Test
    public void theSameMetricGoesAtMostOnceADay() {
        long day = 24L * 3600 * 1000;
        assertTrue(AutoReports.metricDue(0, NOW.getTime()));
        assertFalse(AutoReports.metricDue(NOW.getTime() - day + 1000, NOW.getTime()));
        assertTrue(AutoReports.metricDue(NOW.getTime() - day, NOW.getTime()));
    }
}
