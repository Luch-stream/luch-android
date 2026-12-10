// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * LUCH-3: reports came with nothing written, the log alone. Send with an empty form first asks for a few words (or
 * the voice) once; a second press sends the log as it is, since a report without words still beats none.
 */
public class ReportBlankTest {
    @Test
    public void anEmptyFormAsksOnce() {
        assertTrue(ReportUpload.askFirst("", false, false, false));
        assertTrue(ReportUpload.askFirst("  \n ", false, false, false));
        assertFalse(ReportUpload.askFirst("", false, false, true));
    }

    @Test
    public void wordsAVoiceOrFilesAreEnough() {
        assertFalse(ReportUpload.askFirst("the picture froze", false, false, false));
        assertFalse(ReportUpload.askFirst("", true, false, false));
        assertFalse(ReportUpload.askFirst("", false, true, false));
        assertFalse(ReportUpload.askFirst(null, true, false, false));
        assertTrue(ReportUpload.askFirst(null, false, false, false));
    }
}
