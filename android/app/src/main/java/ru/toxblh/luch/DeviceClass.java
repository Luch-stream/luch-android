// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.res.Configuration;

/**
 * Which screen the app is on, which decides its whole look: a TV (a remote, read from the sofa, the receiver first),
 * a phone (touch, one hand, the phone as a sender first) or a tablet (the phone's layout, wider).
 *
 * <p>A TV says so in its configuration (UI_MODE_TYPE_TELEVISION). Some projectors and sticks run Android TV's
 * launcher without saying it: Android TV's leanback feature and no touch screen is a TV too. A phone with leanback
 * (some have it for casting) keeps its touch screen and stays a phone. Plain Java, for JVM tests.
 */
final class DeviceClass {
    enum Kind { PHONE, TABLET, TV }

    /** Material's line between a phone and a tablet: the shorter side of the window in dp. */
    static final int TABLET_DP = 600;

    private static Boolean leanback, touch;

    private DeviceClass() {
    }

    static Kind of(int uiModeType, boolean leanback, boolean touchscreen, int smallestWidthDp) {
        if (uiModeType == Configuration.UI_MODE_TYPE_TELEVISION) return Kind.TV;
        if (leanback && !touchscreen) return Kind.TV;
        return smallestWidthDp >= TABLET_DP ? Kind.TABLET : Kind.PHONE;
    }

    /** This device's class; any context, attached or not (it reads the configuration, not a system service). */
    static Kind of(Context c) {
        Configuration conf = c.getResources().getConfiguration();
        if (leanback == null) {
            leanback = c.getPackageManager().hasSystemFeature("android.software.leanback");
            touch = c.getPackageManager().hasSystemFeature("android.hardware.touchscreen");
        }
        return of(conf.uiMode & Configuration.UI_MODE_TYPE_MASK, leanback, touch, conf.smallestScreenWidthDp);
    }

    static boolean tv(Context c) {
        return of(c) == Kind.TV;
    }
}
