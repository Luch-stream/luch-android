// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;

/** MiracastDirect's ladder and its WFD IE (bytes as luch-proto's wfd::source and its tests' IEs). */
public class DirectWaysTest {
    @Test
    public void ourWfdIeIsASourceThatIsAvailable() {
        // luch-proto: source(7236, 200); its parse() reads 0x0010 as Role::Source, available
        assertArrayEquals(MpegTsTest.unhex("00000600101c4400c8"), DirectWays.wfdSource(7236, 200));
        assertArrayEquals(MpegTsTest.unhex("dd0d506f9a0a00000600101c4400c8"), DirectWays.wfdIe(7236));
        // the same shape as the beacons in luch-proto's tests ("dd0d506f9a0a00000601111c440032": a sink)
        assertEquals(DirectWays.wfdIe(7236).length, MpegTsTest.unhex("dd0d506f9a0a00000601111c440032").length);
    }

    @Test
    public void theLadderIsInOrder() {
        assertEquals(Arrays.asList(DirectWays.WFD_INFO), DirectWays.announce(30));
        assertEquals(Arrays.asList(DirectWays.VENDOR_IE, DirectWays.WFD_INFO), DirectWays.announce(33));
        assertEquals(DirectWays.TV_OWNS, DirectWays.groups(false).get(0).code);
        assertEquals(0, DirectWays.groups(false).get(0).intent);
        assertEquals(15, DirectWays.groups(false).get(1).intent);
        assertEquals(-1, DirectWays.groups(false).get(2).intent);
        assertEquals(DirectWays.JOIN, DirectWays.groups(true).get(0).code);
        assertTrue(DirectWays.waitMs(0) > DirectWays.waitMs(1));
    }

    @Test
    public void refusalsBecomeCodes() {
        assertEquals(DirectWays.DENIED, DirectWays.outcome(new SecurityException("x")));
        assertEquals(DirectWays.DENIED, DirectWays.outcome(new InvocationTargetException(new SecurityException("x"))));
        assertEquals(DirectWays.HIDDEN, DirectWays.outcome(new NoSuchMethodException("setWfdInfo")));
        assertEquals(DirectWays.UNSUPPORTED, DirectWays.outcome(new UnsupportedOperationException()));
        assertEquals(DirectWays.FAILED, DirectWays.outcome(new RuntimeException()));
        assertEquals(DirectWays.BUSY, DirectWays.reason(2));
        assertEquals(DirectWays.UNSUPPORTED, DirectWays.reason(1));
        assertEquals(DirectWays.FAILED, DirectWays.reason(0));
    }

    @Test
    public void theReportSaysWhatWorkedInCodesOnly() {
        DirectWays.Report r = new DirectWays.Report();
        r.add(DirectWays.VENDOR_IE, DirectWays.DENIED);
        r.add(DirectWays.WFD_INFO, DirectWays.HIDDEN);
        assertFalse(r.announced());
        assertNull(r.grouped());
        r.add(DirectWays.TV_OWNS, DirectWays.TIMEOUT);
        r.add(DirectWays.WE_OWN, DirectWays.OK);
        assertEquals(DirectWays.WE_OWN, r.grouped());
        assertEquals("vendor_ie:denied wfd_info:hidden tv_go:timeout we_go:ok", r.toString());
        assertTrue(DirectWays.sameGroup(new byte[] {(byte) 192, (byte) 168, 49, 1}, new byte[] {(byte) 192, (byte) 168, 49, 7}));
        assertFalse(DirectWays.sameGroup(new byte[] {(byte) 192, (byte) 168, 49, 1}, new byte[] {10, 0, 0, 7}));
    }
}
