// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** The dialer's notification title as who is calling: a number when it is one, else a name. */
public class CallerLineTest {
    @Test
    public void aNumberOrAName() {
        assertEquals("+15550100", CallerLine.of("+1 555-0100").number);
        assertNull(CallerLine.of("+1 555-0100").name);
        assertEquals("5550100", CallerLine.of("‪(555) 0100‬").number);
        assertEquals("Alice Example", CallerLine.of(" Alice Example ").name);
        assertNull(CallerLine.of("Alice Example").number);
        // A name with digits in it is a name; too few digits are no number.
        assertEquals("Flat 12", CallerLine.of("Flat 12").name);
        assertNull(CallerLine.of("--").number);
        assertNull(CallerLine.of("--").name);
        assertNull(CallerLine.of(null).name);
        assertNull(CallerLine.of("  ").name);
    }
}
