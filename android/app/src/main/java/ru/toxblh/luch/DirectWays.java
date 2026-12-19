// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;

/**
 * The ladder MiracastDirect climbs to show the phone's screen on a Miracast TV over Wi-Fi Direct, though Android keeps
 * Miracast to the system: every way an app might have, in order, each one's outcome kept as a code for the log (no
 * names, no addresses). Plain Java, JVM-tested (DirectWaysTest).
 *
 * 1. Our WFD IE (source, session available, RTSP 7236) in the phone's P2P frames, so a strict TV sees a Miracast
 *    source: {@code WifiP2pManager.setVendorElements} (Android 13; needs OVERRIDE_WIFI_CONFIG, which an app is not
 *    given: expected "denied"), then {@code setWfdInfo} by reflection (needs CONFIGURE_WIFI_DISPLAY, a signature
 *    permission: expected "denied", or "hidden" where the system hides the method).
 * 2. A plain Wi-Fi Direct connection with push-button WPS, the TV as group owner (as Android's own Miracast asks:
 *    intent 0), then the phone as owner (15), then the system's choice; a TV already owning a group is joined.
 *    A lenient TV takes a source without a WFD IE (the research's "maybe").
 * 3. On the group: our RTSP server on 7236 (the TV connects, as luchd's sinks do), and once half the wait has gone
 *    without it, our call to the TV's own 7236 for a sink that waits to be called.
 */
final class DirectWays {
    static final String VENDOR_IE = "vendor_ie", WFD_INFO = "wfd_info", TV_OWNS = "tv_go", WE_OWN = "we_go",
            ANY_OWNER = "auto", JOIN = "join", RTSP = "rtsp";
    static final String OK = "ok", DENIED = "denied", HIDDEN = "hidden", UNSUPPORTED = "unsupported", FAILED = "failed",
            TIMEOUT = "timeout", BUSY = "busy";
    /** setVendorElements came with Android 13. */
    static final int VENDOR_SDK = 33;
    /** WifiP2pWfdInfo's setters are public from Android 11 (setWfdInfo itself stays a system API). */
    static final int WFD_INFO_PUBLIC_SDK = 30;

    private DirectWays() {
    }

    /** The ways to put our WFD IE in the air on this Android, in order. */
    static List<String> announce(int sdk) {
        List<String> out = new ArrayList<>();
        if (sdk >= VENDOR_SDK) out.add(VENDOR_IE);
        out.add(WFD_INFO);
        return out;
    }

    /** One try at a group: which owner, and the group owner intent it asks with (-1: the system's). */
    static final class Group {
        final String code;
        final int intent;

        Group(String code, int intent) {
            this.code = code;
            this.intent = intent;
        }
    }

    /** The group tries: a TV that owns a group already is joined; else the TV as owner, the phone as owner, either. */
    static List<Group> groups(boolean tvOwnsAGroup) {
        List<Group> out = new ArrayList<>();
        if (tvOwnsAGroup) out.add(new Group(JOIN, 0));
        out.add(new Group(TV_OWNS, 0));
        out.add(new Group(WE_OWN, 15));
        out.add(new Group(ANY_OWNER, -1));
        return out;
    }

    /** How long a try may take: the first gives the TV's person time to answer "Allow?", the rest less. */
    static long waitMs(int attempt) {
        return attempt == 0 ? 60_000 : 25_000;
    }

    /** What a refused call means as a code: a permission, a method the system hides or lacks, anything else. */
    static String outcome(Throwable t) {
        Throwable c = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
        if (c instanceof SecurityException) return DENIED;
        if (c instanceof NoSuchMethodException || c instanceof ClassNotFoundException || c instanceof IllegalAccessException) {
            return HIDDEN;
        }
        if (c instanceof UnsupportedOperationException || c instanceof IllegalArgumentException || c instanceof NoSuchMethodError) {
            return UNSUPPORTED;
        }
        return FAILED;
    }

    /** WifiP2pManager's failure reasons (ERROR 0, P2P_UNSUPPORTED 1, BUSY 2, NO_SERVICE_REQUESTS 3) as codes. */
    static String reason(int r) {
        switch (r) {
            case 1: return UNSUPPORTED;
            case 2: return BUSY;
            default: return FAILED;
        }
    }

    /** The outcomes in order, "vendor_ie:denied wfd_info:hidden tv_go:timeout we_go:ok rtsp:accepted": for the log. */
    static final class Report {
        private final List<String> steps = new ArrayList<>();

        synchronized void add(String step, String outcome) {
            steps.add(step + ":" + outcome);
        }

        /** Whether any announcing way worked: our WFD IE is in the air. */
        synchronized boolean announced() {
            for (String s : steps) if (s.equals(VENDOR_IE + ":" + OK) || s.equals(WFD_INFO + ":" + OK)) return true;
            return false;
        }

        /** The group try that made the group, or null. */
        synchronized String grouped() {
            for (String s : steps) {
                for (String g : new String[] {JOIN, TV_OWNS, WE_OWN, ANY_OWNER}) if (s.equals(g + ":" + OK)) return g;
            }
            return null;
        }

        @Override
        public synchronized String toString() {
            StringBuilder b = new StringBuilder();
            for (String s : steps) b.append(b.length() == 0 ? "" : " ").append(s);
            return b.toString();
        }
    }

    /** Our top rate in the WFD IE (luchd's p2p MAX_MBPS). */
    static final int MAX_MBPS = 200;

    /**
     * The WFD device information subelement of a source (luch-proto's wfd::source): id 0, length 6, device info
     * 0x0010 (source, session available), the RTSP port, the top rate in Mbps.
     */
    static byte[] wfdSource(int rtspPort, int maxMbps) {
        return new byte[] {0, 0, 6, 0, 0x10, (byte) (rtspPort >> 8), (byte) rtspPort, (byte) (maxMbps >> 8), (byte) maxMbps};
    }

    /** The whole vendor IE the radio sends: {@code dd}, length, the WFA's WFD OUI {@code 50 6f 9a 0a}, the subelements. */
    static byte[] wfdIe(int rtspPort) {
        byte[] sub = wfdSource(rtspPort, MAX_MBPS);
        byte[] ie = new byte[6 + sub.length];
        ie[0] = (byte) 0xdd;
        ie[1] = (byte) (4 + sub.length);
        ie[2] = 0x50;
        ie[3] = 0x6f;
        ie[4] = (byte) 0x9a;
        ie[5] = 0x0a;
        System.arraycopy(sub, 0, ie, 6, sub.length);
        return ie;
    }

    /** Whether {@code a} and {@code b} are on one IPv4 /24 (a Wi-Fi Direct group's 192.168.49.x). */
    static boolean sameGroup(byte[] a, byte[] b) {
        return a != null && b != null && a.length == 4 && b.length == 4 && a[0] == b[0] && a[1] == b[1] && a[2] == b[2];
    }
}
