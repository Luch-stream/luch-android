// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** One send per report at a time, also across the form being made again (a turn, a theme change). */
public class ReportSendsTest {
    @Test
    public void aSecondSendOfTheSameReportWaitsForTheFirst() {
        assertTrue(ReportSends.begin("r1"));
        assertFalse("the form made again sends the same report", ReportSends.begin("r1"));
        assertTrue("another report is another send", ReportSends.begin("r2"));
        ReportSends.end("r1", null);
        assertTrue(ReportSends.begin("r1"));
        ReportSends.end("r1", null);
        ReportSends.end("r2", null);
    }

    @Test
    public void theFormMadeAgainHearsHowTheSendEnded() {
        List<String> heard = new ArrayList<>();
        assertFalse("nothing flying: nothing to wait for", ReportSends.whenDone("r3", s -> heard.add("x")));
        assertTrue(ReportSends.begin("r3"));
        assertTrue(ReportSends.flying("r3"));
        assertTrue(ReportSends.whenDone("r3", s -> heard.add(s == null ? "not sent" : s.number)));
        ReportSends.end("r3", new ReportUpload.Sent("0123456789abcdef0123456789abcdef", "abcdef0123456789"));
        assertEquals(1, heard.size());
        assertEquals("LUCH-ABCDEF01", heard.get(0));
        assertFalse(ReportSends.flying("r3"));
        ReportSends.end("r3", null);   // a second end is nothing
        assertEquals(1, heard.size());
    }
}
