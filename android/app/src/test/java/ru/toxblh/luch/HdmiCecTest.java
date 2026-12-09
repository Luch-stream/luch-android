// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HdmiCecTest {
    @Test
    public void aBoxIsAPlaybackDeviceAndNotATv() {
        // Android 9-11: ro.hdmi.device_type, CEC's logical device types as numbers (4 playback, 0 TV, 5 audio)
        assertTrue(HdmiCec.source("4", ""));
        assertTrue(HdmiCec.source("4,5", ""));
        // Android 12+: ro.hdmi.cec_device_types by name
        assertTrue(HdmiCec.source("", "playback_device"));
        assertTrue(HdmiCec.source("", "playback_device,audio_system"));
    }

    @Test
    public void aTvWithAndroidInsideIsNotASourceEvenWithPlaybackToo() {
        // A TV (or a projector) is the screen itself: waking the device is all it takes
        assertFalse(HdmiCec.source("0", ""));
        assertFalse(HdmiCec.source("0,4", ""));
        assertFalse(HdmiCec.source("", "tv"));
        assertFalse(HdmiCec.source("", "tv,playback_device"));
        assertFalse(HdmiCec.source("4", "tv"));
    }

    @Test
    public void noPropertiesIsNoBox() {
        // phones, emulators, projectors without CEC: nothing to say about a TV
        assertFalse(HdmiCec.source("", ""));
        assertFalse(HdmiCec.source(null, null));
        assertFalse(HdmiCec.source("5", ""));   // an audio system alone (a soundbar)
        assertFalse(HdmiCec.source(" , ", "audio_system"));
        assertFalse(HdmiCec.source("14", ""));  // not 4: numbers are whole
    }

    @Test
    public void theSettingIsReadOnlyWhereItLivesInGlobalSettings() {
        // up to Android 12L hdmi_control_enabled is the setting itself
        assertEquals(Boolean.TRUE, HdmiCec.enabled(28, "1"));
        assertEquals(Boolean.FALSE, HdmiCec.enabled(30, "0"));
        assertEquals(Boolean.FALSE, HdmiCec.enabled(32, " 0 "));
        // never written: AOSP's default is on
        assertEquals(Boolean.TRUE, HdmiCec.enabled(29, null));
        assertNull("unreadable is unknown", HdmiCec.enabled(31, "garbage"));
        // from Android 13 the system keeps it in its own files: a value left in Global says nothing
        assertNull(HdmiCec.enabled(33, "0"));
        assertNull(HdmiCec.enabled(34, "1"));
    }

    @Test
    public void theHintOnceOnABoxWhoseCecIsKnownOff() {
        assertTrue(HdmiCec.hint(true, Boolean.FALSE, false));
        assertFalse("said once", HdmiCec.hint(true, Boolean.FALSE, true));
        assertFalse("on: the TV comes on by itself", HdmiCec.hint(true, Boolean.TRUE, false));
        assertFalse("unknown: no nagging", HdmiCec.hint(true, null, false));
        assertFalse("not a box: the screen is the device's own", HdmiCec.hint(false, Boolean.FALSE, false));
    }
}
