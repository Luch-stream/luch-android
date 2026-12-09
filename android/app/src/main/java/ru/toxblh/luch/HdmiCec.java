// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;

/**
 * Whether this device is a box on a TV's HDMI input (Chromecast with Google TV, Shield, Mi Box, Fire TV) and whether
 * its HDMI-CEC is on, so that a show turns the TV on and switches it to the box, as a Chromecast does.
 *
 * <p>An app cannot send CEC itself: HdmiControlManager and its One Touch Play need HDMI_CEC, a signature permission.
 * The box sends it on its own as it wakes from sleep: from Android 12 AOSP's playback device answers the screen coming
 * on from standby with One Touch Play (Image View On and Active Source) when CEC is on (Android 14: unless its power
 * control is "none"); before 12 AOSP sends none and it is up to the vendor (boxes are said to, not checked here). A box
 * that is awake or only dreaming sends nothing. So a show only has to wake the device ({@link Wake}), and this says
 * when to tell the person their box will not bring the TV with it.
 *
 * <p>The setting is readable only where it is Settings.Global's {@code hdmi_control_enabled}: up to Android 12L. From
 * 13 the system keeps CEC's settings in its own files, and the state is unknown. The logic is plain Java, for JVM tests.
 */
final class HdmiCec {
    private HdmiCec() {
    }

    /** Global.HDMI_CONTROL_ENABLED, a hidden name every version up to 12L stores CEC's switch under. */
    static final String SETTING = "hdmi_control_enabled";
    /** Android 13: CEC's settings move to the system's shared preferences. */
    static final int SETTING_UNTIL_SDK = 32;
    /** The status screen asked once. */
    static final String PREF_HINTED = "cec_hinted";

    /**
     * A playback device and not a TV, from {@code ro.hdmi.device_type} (logical types as numbers, 0 a TV, 4 playback;
     * still read by 12+ where the next is unset) or {@code ro.hdmi.cec_device_types} (12+: by name). A TV with Android inside may list playback
     * too: it is still the screen itself.
     */
    static boolean source(String deviceType, String cecDeviceTypes) {
        boolean playback = false, tv = false;
        for (String t : split(deviceType)) {
            if (t.equals("4")) playback = true;
            if (t.equals("0")) tv = true;
        }
        for (String t : split(cecDeviceTypes)) {
            if (t.equals("playback_device")) playback = true;
            if (t.equals("tv")) tv = true;
        }
        return playback && !tv;
    }

    private static String[] split(String s) {
        if (s == null) return new String[0];
        String[] parts = s.split(",");
        for (int i = 0; i < parts.length; i++) parts[i] = parts[i].trim();
        return parts;
    }

    /** CEC on (true), off (false) or unknown (null), from the setting's value on SDK {@code sdk} (null: never written). */
    static Boolean enabled(int sdk, String value) {
        if (sdk > SETTING_UNTIL_SDK) return null;
        if (value == null) return Boolean.TRUE;   // AOSP's default
        switch (value.trim()) {
            case "1":
                return Boolean.TRUE;
            case "0":
                return Boolean.FALSE;
            default:
                return null;
        }
    }

    /** The status screen's one-time hint: on a box whose CEC is known to be off, once. */
    static boolean hint(boolean source, Boolean enabled, boolean hinted) {
        return source && Boolean.FALSE.equals(enabled) && !hinted;
    }

    // ---- this device ----

    private static volatile Boolean source;

    /** Whether this device is a box on a TV's HDMI input (read once: the properties are fixed). */
    static boolean source() {
        if (source == null) {
            source = source(Sender.getprop("ro.hdmi.device_type"), Sender.getprop("ro.hdmi.cec_device_types"));
        }
        return source;
    }

    /** This box's CEC switch, or null where it cannot be read. */
    static Boolean enabled(Context c) {
        if (Build.VERSION.SDK_INT > SETTING_UNTIL_SDK) return null;
        try {
            return enabled(Build.VERSION.SDK_INT, Settings.Global.getString(c.getContentResolver(), SETTING));
        } catch (RuntimeException e) {   // a SecurityException where the name is not readable
            return null;
        }
    }

    /** "box on HDMI, CEC on|off|unknown" or "not a box on HDMI", for the log (reads the properties: not on the main thread). */
    static String describe(Context c) {
        if (!source()) return "not a box on HDMI";
        Boolean on = enabled(c);
        return "box on HDMI, CEC " + (on == null ? "unknown" : on ? "on" : "off");
    }
}
