// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * What a Miracast show that failed before or during its start is said as: one plain sentence (its kind here, the
 * words in strings.xml), and for Wi-Fi Direct the line of step codes (MiracastDirect.report: "vendor_ie:denied
 * wfd_info:hidden tv_go:timeout ..."), so the owner of a TV can tell what happened on it. The codes name no TV and no
 * address. Plain Java.
 */
final class MiracastWords {
    /** The kinds of failure. */
    static final int OTHER = 0, BUSY = 1, CANNOT = 2, NO_GROUP = 3, NO_SESSION = 4, NO_PIN = 5, WRONG_PIN = 6,
            REFUSED = 7, UNREACHABLE = 8;

    private MiracastWords() {
    }

    /** The kind of {@code why} (ScreenCapture's words of the failure) from a Miracast sink. */
    static int kind(String why) {
        if (why == null) return OTHER;
        if (why.startsWith("Wi-Fi Direct: busy")) return BUSY;
        if (why.startsWith("Wi-Fi Direct: ")) return CANNOT;
        if (why.contains(MiracastDirect.NO_GROUP)) return NO_GROUP;
        if (why.contains(MiceScreen.NO_PIN)) return NO_PIN;
        if (why.contains(MiceScreen.WRONG_PINS) || why.contains("wrong PIN")) return WRONG_PIN;
        if (why.contains(MiracastMice.REFUSED)) return REFUSED;
        if (why.contains(MiracastMice.UNREACHABLE)) return UNREACHABLE;
        return NO_SESSION;
    }

    /** What follows the sentence: the codes for Wi-Fi Direct ("" when none were made). */
    static String codes(String report) {
        return report == null || report.trim().isEmpty() ? "" : "Wi-Fi Direct: " + report.trim();
    }

    /** What "Wi-Fi Direct: …" says after the prefix, for a phone that cannot try ({@link #CANNOT}). */
    static String detail(String why) {
        return why != null && why.startsWith("Wi-Fi Direct: ") ? why.substring("Wi-Fi Direct: ".length()) : "";
    }
}
