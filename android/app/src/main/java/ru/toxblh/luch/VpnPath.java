// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A VPN between this phone and a TV, judged from what Android tells of it (LanRoute.vpn reads it): the VPN's routes,
 * its own addresses, whether it lets apps past it, and what the socket to the TV ended up on. Plain Java, so the JVM
 * tests and luch-parity fake the network.
 *
 * <ul>
 *   <li>{@link #inTheWay}: a failed connection is the VPN's when Luch could not get past it (the bind to Wi-Fi refused,
 *   or Android says it cannot be bypassed) and the VPN's routes take the TV's address (WireGuard's 0.0.0.0/0; not with
 *   "Exclude private IPs", whose routes leave the LAN out).</li>
 *   <li>{@link #through}: a show went through the tunnel when its socket is on the VPN's address or interface: what
 *   the socket is on, not a guess from the settings.</li>
 * </ul>
 */
final class VpnPath {
    private VpnPath() {
    }

    /** One of the VPN's routes: {@code dst}/{@code prefix}; {@code out}: a route that throws it out of the tunnel. */
    static final class Route {
        final InetAddress dst;
        final int prefix;
        final boolean out;

        Route(InetAddress dst, int prefix, boolean out) {
            this.dst = dst;
            this.prefix = prefix;
            this.out = out;
        }
    }

    /** The VPN as Android tells it: {@code routes} null when it gave none, {@code bypassable} null when unknown. */
    static final class State {
        final boolean on;
        final String iface;
        final List<InetAddress> addresses;
        final List<Route> routes;
        final Boolean bypassable;

        State(boolean on, String iface, List<InetAddress> addresses, List<Route> routes, Boolean bypassable) {
            this.on = on;
            this.iface = iface;
            this.addresses = addresses == null ? Collections.emptyList() : addresses;
            this.routes = routes;
            this.bypassable = bypassable;
        }

        /** What tells one VPN from another for "said once" (its interface and addresses). */
        String key() {
            StringBuilder b = new StringBuilder(String.valueOf(iface));
            for (InetAddress a : addresses) b.append(' ').append(a.getHostAddress());
            return b.toString();
        }
    }

    static final State NONE = new State(false, null, null, Collections.emptyList(), null);

    /** Whether a connection to {@code to} goes into the tunnel: the VPN's most specific route for it decides. */
    static boolean takes(State s, InetAddress to) {
        if (s == null || !s.on || to == null) return false;
        if (s.routes == null) return true;   // the VPN is the default network and told no routes: it takes it
        Route best = null;
        for (Route r : s.routes) {
            if (!LanRoute.sameSubnet(r.dst, r.prefix, to)) continue;
            if (best == null || r.prefix > best.prefix) best = r;
        }
        return best != null && !best.out;
    }

    /**
     * Whether a failed connection to {@code to} is the VPN's: Luch could not get past it ({@code bindRefused}, or
     * Android says it cannot be bypassed) and it takes the TV's address.
     */
    static boolean inTheWay(State s, boolean bindRefused, InetAddress to) {
        if (s == null || !s.on) return false;
        return (bindRefused || Boolean.FALSE.equals(s.bypassable)) && takes(s, to);
    }

    /**
     * Whether a failed connection to {@code to} may be the VPN's though its routes leave the TV out: the bind past it
     * was refused, and Android's "Block connections without VPN" blocks the local network even then (it cannot be
     * told apart from a TV that is off, so it is said as a maybe).
     */
    static boolean mayBlock(State s, boolean bindRefused, InetAddress to) {
        return s != null && s.on && bindRefused && to != null && !takes(s, to);
    }

    /** Whether a socket on {@code local} (on interface {@code localIface}, null unknown) is on the VPN's tunnel. */
    static boolean through(State s, InetAddress local, String localIface) {
        if (s == null || !s.on || local == null) return false;
        if (localIface != null && localIface.equals(s.iface)) return true;
        for (InetAddress a : s.addresses) if (a.equals(local)) return true;
        return false;
    }

    /**
     * "bypassable=" in the text of a VPN's transport info (NetworkCapabilities.getTransportInfo, Android 10+; the
     * field from Android 14): VpnTransportInfo is no public API, its text is all an app is given. Null when it is not
     * a VPN's or does not say.
     */
    static Boolean bypassable(String transportInfo) {
        if (transportInfo == null || !transportInfo.startsWith("VpnTransportInfo")) return null;
        if (transportInfo.contains("bypassable=false")) return Boolean.FALSE;
        if (transportInfo.contains("bypassable=true")) return Boolean.TRUE;
        return null;
    }

    /** What is said after a show that went through the tunnel: its round trip and the LAN's, ms (-1: not measured). */
    static final class Note {
        final long rttMs, lanMs;
        final String key;

        Note(long rttMs, long lanMs, String key) {
            this.rttMs = rttMs;
            this.lanMs = lanMs;
            this.key = key;
        }
    }

    /**
     * The note after a show, or null: said only when the show's socket was on the tunnel ({@code through}), and once
     * for one VPN ({@code saidFor}: the key it was last said for). {@code rtts}: the show's round trips, ms, measured
     * by its pings; {@code lanMs}: this TV's last show's median off the VPN, -1 none (said only when shorter).
     */
    static Note afterShow(State s, boolean through, List<Double> rtts, double lanMs, String saidFor) {
        if (s == null || !s.on || !through) return null;
        String key = s.key();
        if (key.equals(saidFor)) return null;
        double rtt = median(rtts);
        long r = rtt < 0 ? -1 : Math.round(rtt);
        long lan = r >= 0 && lanMs > 0 && Math.round(lanMs) < r ? Math.round(lanMs) : -1;
        return new Note(r, lan, key);
    }

    /** The median of the round trips that were measured (above 0), -1 for none. */
    static double median(List<Double> rtts) {
        List<Double> got = new ArrayList<>();
        if (rtts != null) for (Double d : rtts) if (d != null && d > 0) got.add(d);
        if (got.isEmpty()) return -1;
        Collections.sort(got);
        int n = got.size();
        return n % 2 == 1 ? got.get(n / 2) : (got.get(n / 2 - 1) + got.get(n / 2)) / 2;
    }
}
