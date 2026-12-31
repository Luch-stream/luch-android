// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Report a problem" by luch-parity's spec/report_send.json (copied into the test resources): where a build sends,
 * the environment of every event and the words on every language the app ships.
 */
public class ReportSendTest {
    private static final Date NOW = new Date(1767225600000L);
    private static final String ID = "0123456789abcdef0123456789abcdef";

    private static JSONObject spec() throws Exception {
        return new JSONObject(ReportFilesTest.resource("/parity/report_send.json"));
    }

    @Test
    public void theFallbackIsTheSpecsAndParses() throws Exception {
        JSONObject dsn = spec().getJSONObject("dsn");
        String fallback = dsn.getString("fallback");
        ReportUpload.Dsn d = ReportUpload.Dsn.parse(fallback);
        assertNotNull(d);
        assertTrue(d.envelope, d.envelope.startsWith("https://" + dsn.getString("host") + "/"));
        String gradle = new String(Files.readAllBytes(new File("build.gradle").toPath()), StandardCharsets.UTF_8);
        assertTrue("app/build.gradle falls back to the spec's DSN", gradle.contains("'" + fallback + "'"));
    }

    /** Under the instrumented tests (AndroidX Test loaded into the app) a build sends nowhere, whatever its DSN. */
    @Test
    public void theInstrumentedTestsSendNothing() throws Exception {
        String fallback = spec().getJSONObject("dsn").getString("fallback");
        assertNotNull(ReportUpload.dsn(fallback, false));
        assertNull(ReportUpload.dsn(fallback, true));
        assertNull(ReportUpload.dsn("", false));
        assertTrue(ReportUpload.loads("org.json.JSONObject"));
        assertFalse("no AndroidX Test in the JVM tests",
                ReportUpload.loads("androidx.test.platform.app.InstrumentationRegistry"));
    }

    @Test
    public void everyEventSaysItsEnvironment() throws Exception {
        JSONObject env = spec().getJSONObject("dsn").getJSONObject("environment");
        assertTrue(ReportUpload.ENVIRONMENT, ReportUpload.ENVIRONMENT.equals(env.getString("given_at_build"))
                || ReportUpload.ENVIRONMENT.equals(env.getString("fallback")));
        ReportUpload.Report r = new ReportUpload.Report();
        r.what = "It froze";
        r.about = "Luch problem report";
        r.version = "0.7.6";
        r.osVersion = "14";
        r.manufacturer = "Google";
        r.model = "Pixel 8";
        r.family = "phone";
        assertEquals(ReportUpload.ENVIRONMENT, ReportUpload.event(r, ID, NOW).getString("environment"));
        JSONObject kept = new JSONObject().put("kind", "crash").put("what", "boom").put("time", NOW.getTime());
        assertEquals(ReportUpload.ENVIRONMENT,
                AutoReports.event(kept, ID, NOW, "0.7.6", "ru.toxblh.luch", "github").getString("environment"));
        assertEquals(ReportUpload.ENVIRONMENT, AutoReports.metricEvent("m", "k", "msg", null, null, ID, NOW, "0.7.6",
                "ru.toxblh.luch", "github", "Google", "Pixel 8", "tensor", "14", 34).getString("environment"));
    }

    @Test
    public void theWordsAreTheSpecsInEveryLanguage() throws Exception {
        JSONObject strings = spec().getJSONObject("strings");
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("send", "report_send");
        keys.put("thanks", "report_thanks");
        keys.put("thanks_number", "report_thanks_number");
        keys.put("thanks_later", "report_thanks_later");
        keys.put("close", "report_close");
        keys.put("cannot_send", "report_cannot_send");
        String[][] langs = {{"en", "values"}, {"zh", "values-zh-rCN"}, {"ru", "values-ru"}, {"uk", "values-uk"}, {"it", "values-it"}};
        for (String[] l : langs) {
            String xml = new String(Files.readAllBytes(new File("src/main/res/" + l[1] + "/strings.xml").toPath()),
                    StandardCharsets.UTF_8);
            for (Map.Entry<String, String> k : keys.entrySet()) {
                String want = strings.getJSONObject(k.getKey()).getString(l[0]).replace("{number}", "%s");
                assertEquals(l[1] + " " + k.getValue(), want, string(xml, k.getValue()));
            }
        }
    }

    private static String string(String xml, String name) {
        Matcher m = Pattern.compile("<string name=\"" + name + "\">(.*?)</string>").matcher(xml);
        if (!m.find()) return null;
        return m.group(1).replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n");
    }
}
