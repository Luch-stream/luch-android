// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * One send per report, watched by whichever form shows it: the one that pressed Send, or the one made again while
 * it was on its way (a turn, a theme change), or one opened after it ended, which takes the result kept for it.
 */
public class ReportSendsTest {
    /** What a form hears. */
    private static final class Form implements ReportSends.Watcher {
        final List<String> heard = new ArrayList<>();
        ReportSends.Outcome outcome;

        @Override
        public void progress(long done, long total) {
            heard.add(done + "/" + total);
        }

        @Override
        public void done(ReportSends.Outcome o) {
            outcome = o;
            heard.add(o.sent != null ? o.sent.number : o.cancelled ? "cancelled" : "not sent");
        }
    }

    private static ReportUpload.Sent sent() {
        return new ReportUpload.Sent("0123456789abcdef0123456789abcdef", "abcdef0123456789");
    }

    @Test
    public void aSecondSendOfTheSameReportIsRefusedWhileOneIsOnItsWay() {
        assertTrue(ReportSends.begin("a1"));
        assertFalse("the form made again sends the same report", ReportSends.begin("a1"));
        assertTrue("another report is another send", ReportSends.begin("a2"));
        Form f = new Form();
        assertTrue(ReportSends.watch("a1", f));
        assertTrue(ReportSends.watch("a2", new Form()));
        ReportSends.end("a1", ReportSends.Outcome.notSent(null, null, "", false));
        ReportSends.end("a2", ReportSends.Outcome.notSent(null, null, "", false));
        assertTrue("over and taken: it may be sent again", ReportSends.begin("a1"));
        ReportSends.watch("a1", new Form());
        ReportSends.end("a1", ReportSends.Outcome.cancelled());
    }

    @Test
    public void theFormMadeAgainHearsTheProgressAndHowItEnded() {
        Form a = new Form(), b = new Form();
        assertFalse("nothing on its way: nothing to watch", ReportSends.watch("b1", a));
        assertTrue(ReportSends.begin("b1"));
        assertTrue(ReportSends.watch("b1", a));
        ReportSends.progress("b1", 1, 4);
        ReportSends.unwatch("b1", a);   // the first form is gone
        assertTrue(ReportSends.watch("b1", b));
        ReportSends.progress("b1", 2, 4);
        ReportUpload.Failure why = new ReportUpload.Failure(ReportUpload.Why.NETWORK, 0, "no route");
        ReportSends.end("b1", ReportSends.Outcome.notSent(why, null, "it froze", true));
        assertEquals("[1/4]", a.heard.toString());
        assertEquals("[2/4, not sent]", b.heard.toString());
        assertSame("the form made again can offer Save and Share", why, b.outcome.failure);
        assertEquals("it froze", b.outcome.what);
        assertFalse(ReportSends.flying("b1"));
    }

    @Test
    public void aResultNobodyHeardIsKeptForTheNextForm() {
        Form gone = new Form(), back = new Form();
        assertTrue(ReportSends.begin("c1"));
        assertTrue(ReportSends.watch("c1", gone));
        ReportSends.unwatch("c1", gone);
        ReportSends.end("c1", ReportSends.Outcome.sent(sent()));
        assertFalse("not sent again while its result waits", ReportSends.begin("c1"));
        assertTrue(ReportSends.watch("c1", back));
        assertEquals("[LUCH-ABCDEF01]", back.heard.toString());
        assertFalse("taken", ReportSends.watch("c1", new Form()));
        assertNull(gone.outcome);
    }

    @Test
    public void cancelReachesTheSendOnItsWay() {
        int[] cancelled = {0};
        assertTrue(ReportSends.begin("d1"));
        ReportSends.cancelWith("d1", () -> cancelled[0]++);
        ReportSends.cancel("d1");
        assertEquals(1, cancelled[0]);
        ReportSends.cancel("nothing");   // nothing on its way: nothing happens
        Form f = new Form();
        ReportSends.watch("d1", f);
        ReportSends.end("d1", ReportSends.Outcome.cancelled());
        assertEquals("[cancelled]", f.heard.toString());
    }
}
