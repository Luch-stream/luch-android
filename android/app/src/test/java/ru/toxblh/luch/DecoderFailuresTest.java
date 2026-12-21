// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** LUCH-BF, AQ, 8H, 8T, 8B: only a decoder that keeps failing ends the session. */
public class DecoderFailuresTest {
    @Test
    public void failuresInARowEndTheSessionOnTheOneTooMany() {
        DecoderFailures f = new DecoderFailures();
        for (int i = 0; i < DecoderFailures.MAX; i++) assertFalse("failure " + (i + 1), f.failed(0));
        assertTrue(f.failed(0));
    }

    @Test
    public void aFailureWithHardlyAPictureSinceTheLastStillCounts() {
        // LUCH-99, 9F: Amlogic's HEVC decoder showed nothing at all; LUCH-B2: a few pictures between failures.
        DecoderFailures f = new DecoderFailures();
        long rendered = 0;
        for (int i = 0; i < DecoderFailures.MAX; i++) {
            assertFalse(f.failed(rendered));
            rendered += DecoderFailures.CLEAN_FRAMES - 1;
        }
        assertTrue(f.failed(rendered));
    }

    @Test
    public void picturesShownWellAfterAFailureStartTheCountAgain() {
        DecoderFailures f = new DecoderFailures();
        long rendered = 1000;
        for (int i = 0; i < DecoderFailures.MAX; i++) assertFalse(f.failed(rendered));
        assertEquals(DecoderFailures.MAX, f.count());
        rendered += DecoderFailures.CLEAN_FRAMES;
        assertFalse("well again: a failure now and then over a long session goes on", f.failed(rendered));
        assertEquals(1, f.count());
        // ...and a long session with one failure every few minutes never ends by them.
        for (int i = 0; i < 100; i++) {
            rendered += 10_000;
            assertFalse(f.failed(rendered));
        }
    }
}
