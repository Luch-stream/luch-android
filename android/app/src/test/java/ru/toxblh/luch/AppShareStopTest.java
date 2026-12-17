// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** LUCH-9G: a share the phone ends right after the shared app left the screen is said why, not left to look like a crash. */
public class AppShareStopTest {
    @Test
    public void aStopJustAfterTheAppLeftIsTheAppLeaving() {
        assertTrue(Sender.stoppedWithAppHidden(10_000, 10_600));
        assertTrue(Sender.stoppedWithAppHidden(10_000, 13_000));
        assertFalse("long after: another stop", Sender.stoppedWithAppHidden(10_000, 20_000));
        assertFalse("the app was on screen", Sender.stoppedWithAppHidden(0, 10_600));
    }
}
