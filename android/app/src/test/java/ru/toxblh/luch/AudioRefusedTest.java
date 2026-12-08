// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;

/**
 * A phone that does not give its sound to apps (LUCH-3O, Xiaomi on Android 16: AudioRecord.Builder.build throws
 * "could not register audio policy"): the screen goes without sound and the person is told; not a fault to report.
 */
public class AudioRefusedTest {
    @Test
    public void theSystemRefusingTheCaptureIsThePhones() {
        assertTrue(AudioFeed.refusedByPhone(new UnsupportedOperationException("Error: could not register audio policy")));
    }

    @Test
    public void anUnsupportedOperationOfOurOwnIsStillReported() {
        // The same exception also wraps a format or buffer of ours the system does not take.
        assertFalse(AudioFeed.refusedByPhone(new UnsupportedOperationException("Cannot create AudioRecord")));
        assertFalse(AudioFeed.refusedByPhone(new UnsupportedOperationException()));
    }

    @Test
    public void anythingElseIsStillReported() {
        assertFalse(AudioFeed.refusedByPhone(new IllegalArgumentException("bad format")));
        assertFalse(AudioFeed.refusedByPhone(new IOException("no encoder")));
        assertFalse(AudioFeed.refusedByPhone(new IllegalStateException("codec")));
    }
}
