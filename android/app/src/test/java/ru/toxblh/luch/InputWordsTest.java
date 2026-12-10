// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Why a TV cannot control this phone, and the words the person reads (PROTOCOL.md 4i, the Android sender). */
public class InputWordsTest {
    @Test
    public void theReason() {
        assertEquals(InputWords.Reason.ANDROID_TOO_OLD, InputWords.reason(23, true));
        assertEquals(InputWords.Reason.ANDROID_TOO_OLD, InputWords.reason(21, false));
        assertEquals(InputWords.Reason.SERVICE_OFF, InputWords.reason(24, false));
        assertEquals(InputWords.Reason.SERVICE_OFF, InputWords.reason(36, false));
        assertNull(InputWords.reason(24, true));
        assertNull(InputWords.reason(36, true));
    }

    @Test
    public void theWords() {
        assertArrayEquals(new String[] {"Living room TV cannot control this phone",
                "Turn on “Luch: control from a TV” in Settings › Accessibility, then show the screen again."},
                InputWords.cannot(InputWords.Reason.SERVICE_OFF, "Living room TV"));
        assertArrayEquals(new String[] {"Living room TV cannot control this phone",
                "This phone has Android older than 7, where no app can tap or swipe on the screen: it cannot be"
                        + " controlled from a TV."},
                InputWords.cannot(InputWords.Reason.ANDROID_TOO_OLD, " Living room TV "));
        assertEquals("The TV cannot control this phone", InputWords.cannot(InputWords.Reason.SERVICE_OFF, "")[0]);
        assertEquals("The TV cannot control this phone", InputWords.cannot(InputWords.Reason.SERVICE_OFF, null)[0]);
    }
}
