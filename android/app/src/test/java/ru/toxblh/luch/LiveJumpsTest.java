// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LiveJumpsTest {
    @Test
    public void aFewJumpsAMinuteAndNoMore() {
        LiveJumps j = new LiveJumps();
        for (int i = 0; i < LiveJumps.MOST; i++) assertTrue(j.allowed(1_000 + i * 1_000));
        assertFalse("one that keeps falling behind is an error", j.allowed(5_000));
        assertTrue("the first is a minute old", j.allowed(1_000 + LiveJumps.WITHIN_MS));
        assertFalse(j.allowed(1_500 + LiveJumps.WITHIN_MS));
    }
}
