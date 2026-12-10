// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import org.junit.Test;

/** A quit Luch comes back with the next boot, not with an app update. */
public class BootReceiverTest {
    @Test
    public void aBootBringsLuchBackQuitOrNot() {
        assertTrue(BootReceiver.comesBack(Intent.ACTION_BOOT_COMPLETED, false));
        assertTrue(BootReceiver.comesBack(Intent.ACTION_BOOT_COMPLETED, true));
    }

    @Test
    public void anUpdateLeavesAQuitLuchQuit() {
        assertTrue(BootReceiver.comesBack(Intent.ACTION_MY_PACKAGE_REPLACED, false));
        assertFalse(BootReceiver.comesBack(Intent.ACTION_MY_PACKAGE_REPLACED, true));
    }

    @Test
    public void nothingElseBringsItBack() {
        assertFalse(BootReceiver.comesBack(null, false));
    }
}
