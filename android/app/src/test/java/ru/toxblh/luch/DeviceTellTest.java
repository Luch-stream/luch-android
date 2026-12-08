// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * The battery a sender shows next to the TV (PROTOCOL.md 4e): {"t":"device"} goes to the connected senders when the
 * percent or the cable changes, and not for the battery broadcast's other news (voltage, temperature).
 */
public class DeviceTellTest {
    @Test
    public void theFirstReadingIsTold() throws Exception {
        JSONObject m = new DeviceState.Tell().next(80, false);
        assertEquals("device", m.getString("t"));
        assertEquals(80, m.getInt("battery"));
        assertFalse(m.getBoolean("charging"));
    }

    @Test
    public void theSameLevelAgainIsNotTold() {
        DeviceState.Tell tell = new DeviceState.Tell();
        tell.next(80, false);
        // The battery broadcast comes for every change of voltage or temperature too.
        assertNull(tell.next(80, false));
    }

    @Test
    public void everyPercentIsTold() throws Exception {
        DeviceState.Tell tell = new DeviceState.Tell();
        tell.next(80, false);
        assertEquals(79, tell.next(79, false).getInt("battery"));
    }

    @Test
    public void theCableIsToldAtOnce() throws Exception {
        DeviceState.Tell tell = new DeviceState.Tell();
        tell.next(40, false);
        JSONObject m = tell.next(40, true);
        assertTrue(m.getBoolean("charging"));
        assertEquals(40, m.getInt("battery"));
    }

    @Test
    public void aTvWithoutABatteryTellsNoLevel() throws Exception {
        DeviceState.Tell tell = new DeviceState.Tell();
        JSONObject m = tell.next(-1, true);
        assertFalse(m.has("battery"));
        assertTrue(m.getBoolean("charging"));
        assertNull(tell.next(-1, true));
    }
}
