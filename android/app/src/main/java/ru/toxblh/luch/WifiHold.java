// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;

/**
 * Keeps the Wi-Fi radio awake for as long as a session streams, whichever screen is up. In power save the access point
 * holds this device's packets until the next beacon (about 100 ms), which is a stall in the sound. Android 10 and later
 * have a low-latency lock for this (it takes effect while the app is in front with the screen on, which a session is);
 * older ones the high-performance lock.
 */
final class WifiHold {
    private final WifiManager.WifiLock lock;

    private WifiHold(WifiManager.WifiLock lock) {
        this.lock = lock;
    }

    /** The lock a device with this API level takes. */
    static int mode(int sdk) {
        return sdk >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
    }

    /** Takes the lock; null where there is no Wi-Fi or it is refused (the session goes on without it). */
    static WifiHold take(Context context, String tag) {
        try {
            WifiManager wifi = Compat.service(context.getApplicationContext(), WifiManager.class);
            if (wifi == null) return null;
            WifiManager.WifiLock lock = wifi.createWifiLock(mode(Build.VERSION.SDK_INT), tag);
            lock.setReferenceCounted(false);
            lock.acquire();
            return new WifiHold(lock);
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "no Wi-Fi lock: " + e);
            return null;
        }
    }

    void release() {
        try {
            if (lock.isHeld()) lock.release();
        } catch (RuntimeException ignored) {
        }
    }
}
