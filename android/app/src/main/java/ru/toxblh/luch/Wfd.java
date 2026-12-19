// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Wi-Fi Direct peers the phone's refresh found (WfdScout), and which of them are Miracast screens: luch-proto's
 * wfd::listing (luch-parity spec/wfd.json, `listing`). The phone cannot show anything on one (Android keeps Miracast
 * to the system: CONFIGURE_WIFI_DISPLAY is a signature permission), so they are only named, beside the TVs it can
 * reach another way. Plain Java.
 */
final class Wfd {
    /** No WFD IE (or Android before 11, which does not hand it to apps). */
    static final int NO_IE = -1;
    /** WFD Device Information's role: source, primary sink, secondary sink, dual-role (WifiP2pWfdInfo's types). */
    static final int SOURCE = 0;
    static final int CATEGORY_DISPLAY = 7, CATEGORY_MULTIMEDIA = 8;

    enum Listing { SINK, POSSIBLE, NO }

    private Wfd() {
    }

    static final class Peer {
        final String address, name, maker;
        final int role;
        final Integer category;

        Peer(String address, String name, int role, Integer category, String maker) {
            this.address = address;
            this.name = name == null ? "" : name;
            this.role = role;
            this.category = category;
            this.maker = maker == null ? "" : maker;
        }

        Listing listing() {
            return Wfd.listing(role, category, name, maker);
        }
    }

    /**
     * A peer with a WFD IE is a sink unless it is a source; without one, its WSC category decides (a display or a
     * multimedia device may be a screen); without that, anything but a printer may be.
     */
    static Listing listing(int role, Integer category, String name, String maker) {
        if (role != NO_IE) return role == SOURCE ? Listing.NO : Listing.SINK;
        if (category != null) {
            return category == CATEGORY_DISPLAY || category == CATEGORY_MULTIMEDIA ? Listing.POSSIBLE : Listing.NO;
        }
        return printer(name) || printer(maker) ? Listing.NO : Listing.POSSIBLE;
    }

    private static final List<String> PRINTERS = Arrays.asList("hp", "epson", "canon", "brother", "xerox", "kyocera",
            "ricoh", "lexmark", "officejet", "laserjet", "deskjet");

    /** "print" anywhere, or a printer maker's or line's name as a word of its own. */
    private static boolean printer(String s) {
        String l = s == null ? "" : s.toLowerCase(Locale.ROOT);
        if (l.contains("print")) return true;
        for (String w : l.split("[^a-z0-9]+")) if (PRINTERS.contains(w)) return true;
        return false;
    }

    /** WifiP2pDevice's primaryDeviceType ("7-0050F204-1"): its category, or null. */
    static Integer category(String primaryDeviceType) {
        if (primaryDeviceType == null) return null;
        int dash = primaryDeviceType.indexOf('-');
        try {
            return Integer.valueOf(dash < 0 ? primaryDeviceType : primaryDeviceType.substring(0, dash));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The names of the screens among {@code peers} (sinks, then possible ones) not listed already by another way: a
     * Samsung's or an LG's DLNA renderer and AirPlay receiver carry the name it gives Wi-Fi Direct. Each name once.
     */
    static List<String> unlisted(List<Peer> peers, List<String> listedNames) {
        List<String> listed = new ArrayList<>();
        for (String n : listedNames) listed.add(norm(n));
        List<String> out = new ArrayList<>();
        for (Listing want : new Listing[]{Listing.SINK, Listing.POSSIBLE}) {
            for (Peer p : peers) {
                String n = p.name.trim();
                if (n.isEmpty() || p.listing() != want || listed.contains(norm(n)) || out.contains(n)) continue;
                out.add(n);
            }
        }
        return out;
    }

    /**
     * Whether "Open Cast" goes anywhere: the system's Cast settings exist ({@code resolves}) and the system really has
     * Wi-Fi Display ({@code enabled}: the framework's {@code config_enableWifiDisplay}; null when the build has no
     * such resource, taken as off). A Pixel has the settings but Miracast switched off there: a screen with nothing
     * to pick.
     */
    static boolean castSettingsUseful(Boolean enabled, boolean resolves) {
        return resolves && Boolean.TRUE.equals(enabled);
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
