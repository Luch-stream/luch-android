// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import android.net.wifi.WifiManager;

import org.junit.Test;

import java.net.DatagramSocket;

/** The phone's media go out marked for Wi-Fi's queues, and the radio is held out of power save the best way it can be. */
public class NetPriorityTest {
    @Test
    public void soundAndPictureAreMarkedApart() throws Exception {
        try (DatagramSocket video = Sender.media(Sender.TOS_VIDEO); DatagramSocket sound = Sender.media(Sender.TOS_AUDIO)) {
            assertEquals(0xA0, video.getTrafficClass());   // CS5: AC_VI
            assertEquals(0xC0, sound.getTrafficClass());   // CS6: AC_VO
        }
    }

    @Test
    public void theLowLatencyLockFromAndroid10() {
        assertEquals(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiHold.mode(29));
        assertEquals(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiHold.mode(34));
        assertEquals(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WifiHold.mode(28));
        assertEquals(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WifiHold.mode(21));
    }
}
