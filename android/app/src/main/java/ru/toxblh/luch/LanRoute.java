package ru.toxblh.luch;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Socket;

/**
 * The way to a TV on this phone's own Wi‑Fi while a VPN is on. A VPN that takes all traffic (WireGuard's 0.0.0.0/0)
 * sends the connection to 192.168.x.y into its tunnel, where no TV answers. A socket to an address on the Wi‑Fi's own
 * subnet is put on the Wi‑Fi network instead; Android allows that only when the VPN lets apps bypass it. When it does
 * not, the connection's failure is told as the VPN's ({@link InTheWay}), with what to change in the VPN app.
 */
final class LanRoute {
    private LanRoute() {
    }

    /** A connection to a TV failed because a VPN that cannot be bypassed takes the phone's local traffic. */
    static final class InTheWay extends IOException {
        InTheWay(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Puts {@code s} on the Wi‑Fi or Ethernet network when a VPN is on and {@code to} is on that network's subnet.
     * True when it had to and could not: a failure of the connection is then the VPN's (its routes take {@code to},
     * VpnPath.inTheWay) or may be (they leave it out, but "Block connections without VPN" blocks the LAN all the same,
     * VpnPath.mayBlock); {@link #explain} tells which. Android 5 is not told: which network it is on needs Android 6.
     */
    static boolean bind(Context context, Socket s, InetAddress to) {
        Network lan = lanFor(context, to);
        if (lan == null) return false;
        try {
            lan.bindSocket(s);
            return false;
        } catch (IOException | RuntimeException e) {
            VpnPath.State v = vpn(context);
            boolean takes = VpnPath.takes(v, to);
            Log.i(LuchService.TAG, (takes ? "a VPN is on and lets no app past it: the TV through it then ("
                    : "a VPN is on and lets no app past it, its routes leave the TV out (") + e + ", bypassable "
                    + v.bypassable + ")");
            return VpnPath.inTheWay(v, true, to) || VpnPath.mayBlock(v, true, to);
        }
    }

    /** As {@link #bind(Context, Socket, InetAddress)}, for the media's datagrams. */
    @android.annotation.TargetApi(23)   // lanFor is null before Android 6
    static void bind(Context context, DatagramSocket s, InetAddress to) {
        Network lan = lanFor(context, to);
        if (lan == null) return;
        try {
            lan.bindSocket(s);
        } catch (IOException | RuntimeException e) {
            Log.i(LuchService.TAG, "a VPN is on and lets no app past it: the media through it then (" + e + ")");
        }
    }

    /**
     * The VPN as Android tells it now: its interface, addresses and routes (LinkProperties), and whether it may be
     * bypassed (Android 14's VpnTransportInfo, told only in its text). VpnPath.NONE without a VPN; Android 5 on.
     */
    @SuppressWarnings("deprecation")   // getAllNetworks: the one way on Android 5
    static VpnPath.State vpn(Context context) {
        ConnectivityManager cm = context == null ? null
                : (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return VpnPath.NONE;
        try {
            // the VPN this app's traffic is on (Android 6+), else the first one (another profile's may be up too)
            java.util.List<Network> all = new java.util.ArrayList<>();
            if (Build.VERSION.SDK_INT >= 23 && cm.getActiveNetwork() != null) all.add(cm.getActiveNetwork());
            all.addAll(java.util.Arrays.asList(cm.getAllNetworks()));
            for (Network n : all) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                LinkProperties lp = cm.getLinkProperties(n);
                java.util.List<InetAddress> own = new java.util.ArrayList<>();
                java.util.List<VpnPath.Route> routes = null;
                if (lp != null) {
                    for (LinkAddress a : lp.getLinkAddresses()) own.add(a.getAddress());
                    routes = new java.util.ArrayList<>();
                    for (RouteInfo r : lp.getRoutes()) {
                        IpPrefix d = r.getDestination();
                        if (d == null) continue;
                        boolean out = Build.VERSION.SDK_INT >= 33 && r.getType() == RouteInfo.RTN_THROW;
                        routes.add(new VpnPath.Route(d.getAddress(), d.getPrefixLength(), out));
                    }
                }
                Boolean bypassable = null;
                if (Build.VERSION.SDK_INT >= 29 && caps.getTransportInfo() != null) {
                    bypassable = VpnPath.bypassable(caps.getTransportInfo().toString());
                }
                return new VpnPath.State(true, lp == null ? null : lp.getInterfaceName(), own, routes, bypassable);
            }
        } catch (RuntimeException e) {
            Log.i(LuchService.TAG, "the VPN's state: " + e);
        }
        return VpnPath.NONE;
    }

    /** The interface the socket's own address {@code local} is on (tun0, wlan0), null when unknown. */
    static String ifaceOf(InetAddress local) {
        if (local == null) return null;
        try {
            java.net.NetworkInterface i = java.net.NetworkInterface.getByInetAddress(local);
            return i == null ? null : i.getName();
        } catch (java.net.SocketException | RuntimeException e) {
            return null;
        }
    }

    /**
     * {@code failure} told as the VPN's when {@link #bind} said Luch could not get past it: for sure when its routes
     * take {@code to}, else as a maybe ("Block connections without VPN"); else itself.
     */
    static IOException explain(Context context, IOException failure, boolean vpnTookIt, InetAddress to) {
        if (!vpnTookIt || failure instanceof InTheWay) return failure;
        boolean takes = VpnPath.takes(vpn(context), to);
        return new InTheWay(context.getString(takes ? R.string.cast_vpn : R.string.cast_vpn_blocked), failure);
    }

    /** The Wi‑Fi or Ethernet network {@code to} is on, when a VPN is the active network; else null. */
    static Network lanFor(Context context, InetAddress to) {
        if (Build.VERSION.SDK_INT < 23 || context == null || to == null || to.isLoopbackAddress()) return null;
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) return null;
        Network active = cm.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null;
        Network lan = StatusActivity.lan(cm);
        if (lan == null || lan.equals(active)) return null;
        LinkProperties lp = cm.getLinkProperties(lan);
        if (lp == null) return null;
        for (LinkAddress a : lp.getLinkAddresses()) {
            if (sameSubnet(a.getAddress(), a.getPrefixLength(), to)) return lan;
        }
        return null;
    }

    /** Whether {@code to} is in {@code own}/{@code prefix}; IPv4 and IPv6 alike, never across the two. */
    static boolean sameSubnet(InetAddress own, int prefix, InetAddress to) {
        if (own == null || to == null || (own instanceof Inet4Address) != (to instanceof Inet4Address)) return false;
        byte[] a = own.getAddress(), b = to.getAddress();
        int bits = Math.max(0, Math.min(prefix, a.length * 8));
        for (int i = 0; i < bits; i++) {
            int mask = 0x80 >> (i % 8);
            if ((a[i / 8] & mask) != (b[i / 8] & mask)) return false;
        }
        return true;
    }
}
