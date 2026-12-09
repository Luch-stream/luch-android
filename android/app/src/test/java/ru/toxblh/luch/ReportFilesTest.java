// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * A report's files (PROTOCOL.md 6b) by luch-parity's spec/report_files.json (copied into the test resources): where
 * each file goes, under which name, and what each answer of luch-files leads to.
 */
public class ReportFilesTest {
    @Test
    public void thePlanIsTheTables() throws Exception {
        JSONArray cases = new JSONObject(resource("/parity/report_files.json")).getJSONArray("plan");
        File dir = Files.createTempDirectory("luch-plan").toFile();
        try {
            for (int i = 0; i < cases.length(); i++) {
                JSONObject c = cases.getJSONObject(i);
                List<ReportUpload.Attachment> files = new ArrayList<>();
                JSONArray fs = c.getJSONArray("files");
                for (int j = 0; j < fs.length(); j++) {
                    File f = new File(dir, i + "-" + j);
                    try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
                        r.setLength(fs.getJSONArray(j).getLong(1));   // sparse: no 200 MiB written
                    }
                    files.add(new ReportUpload.Attachment(fs.getJSONArray(j).getString(0), "video/mp4", f, ""));
                }
                List<ReportFiles.Placed> placed = ReportFiles.plan(files);
                JSONArray want = c.getJSONArray("want");
                assertEquals(c.getString("id"), want.length(), placed.size());
                for (int j = 0; j < want.length(); j++) {
                    String id = c.getString("id") + " #" + j;
                    assertEquals(id, want.getJSONArray(j).getString(0), placed.get(j).where.name().toLowerCase());
                    assertEquals(id, want.getJSONArray(j).getString(1), placed.get(j).name);
                }
            }
        } finally {
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    @Test
    public void theAnswersAreTheTables() throws Exception {
        JSONArray cases = new JSONObject(resource("/parity/report_files.json")).getJSONArray("answers");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            JSONArray replies = c.getJSONArray("replies");
            List<Integer> pauses = new ArrayList<>();
            String outcome = null;
            boolean stopRest = false;
            for (int retries = 0; retries < replies.length(); retries++) {
                JSONArray a = replies.getJSONArray(retries);
                boolean network = "network".equals(a.opt(0));
                int status = network ? 0 : a.getInt(0);
                String error = network ? "network" : a.length() > 1 ? a.getString(1) : "";
                String retryAfter = a.length() > 2 && !a.isNull(2) ? String.valueOf(a.getInt(2)) : null;
                boolean sameSha = a.length() > 3 && a.getBoolean(3);
                ReportFiles.Step s = ReportFiles.next(retries, status, error, retryAfter, sameSha);
                if (s.done) {
                    outcome = "done";
                    break;
                }
                if (!s.retry) {
                    outcome = "failed";
                    stopRest = s.stopRest;
                    break;
                }
                pauses.add(s.pauseS);
            }
            JSONObject want = c.getJSONObject("want");
            String id = c.getString("id");
            assertEquals(id, want.getString("outcome"), outcome);
            assertEquals(id, want.getJSONArray("pauses").toString(), new JSONArray(pauses).toString());
            assertEquals(id, want.getBoolean("stop_rest"), stopRest);
        }
    }

    @Test
    public void aTakenNameWithAnOddExtensionStaysANameOf80() {
        java.util.Set<String> taken = new java.util.HashSet<>();
        StringBuilder ext = new StringBuilder("a.");
        for (int i = 0; i < 78; i++) ext.append('x');
        String first = ReportFiles.unique(ReportFiles.safeName(ext.toString()), taken);
        String second = ReportFiles.unique(ReportFiles.safeName(ext.toString()), taken);
        assertEquals(80, first.length());
        org.junit.Assert.assertNotEquals(first, second);
        org.junit.Assert.assertTrue(second, second.length() <= 80 && !second.startsWith("."));
    }

    @Test
    public void theBaseIsTheDsnsHost() {
        assertEquals("https://glitch.example.org/luch-files/",
                ReportFiles.base(ReportUpload.Dsn.parse("https://k@glitch.example.org/1")));
        assertEquals("http://127.0.0.1:8000/luch-files/",
                ReportFiles.base(ReportUpload.Dsn.parse("http://k@127.0.0.1:8000/glitchtip/3")));
    }

    static String resource(String name) throws Exception {
        try (InputStream in = ReportFilesTest.class.getResourceAsStream(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
