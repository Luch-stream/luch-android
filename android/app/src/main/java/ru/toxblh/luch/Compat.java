// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.nsd.NsdManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.PowerManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/**
 * The few calls whose API is newer than Android 5.0, the oldest Android TV. On Android 6+ (or 8+) they are the
 * platform's own; below that, the older way to the same result. docs/older-android.md lists what still works worse.
 */
final class Compat {
    private Compat() {
    }

    /**
     * The theme of the app's dialogs: the device's dark alert. Its public name came in Android 5.1; on 5.0 that id is
     * nothing (the dialog came out unthemed, stretched over the top of the screen), and the same theme is reached by
     * the older constant.
     */
    @SuppressWarnings("deprecation")   // THEME_DEVICE_DEFAULT_DARK: the way before Android 5.1
    static int alertTheme() {
        // the palette's dark or light (Ui.theme), so a dialog matches the screen under it
        if (!Ui.dark) {
            return Build.VERSION.SDK_INT >= 22 ? android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
                    : android.app.AlertDialog.THEME_DEVICE_DEFAULT_LIGHT;
        }
        return Build.VERSION.SDK_INT >= 22 ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.app.AlertDialog.THEME_DEVICE_DEFAULT_DARK;
    }

    /** {@code context.getSystemService(Class)} (Android 6) for the services Luch uses. */
    @SuppressWarnings("unchecked")
    static <T> T service(Context context, Class<T> type) {
        if (Build.VERSION.SDK_INT >= 23) return context.getSystemService(type);
        String name;
        if (type == AudioManager.class) name = Context.AUDIO_SERVICE;
        else if (type == ConnectivityManager.class) name = Context.CONNECTIVITY_SERVICE;
        else if (type == DisplayManager.class) name = Context.DISPLAY_SERVICE;
        else if (type == NotificationManager.class) name = Context.NOTIFICATION_SERVICE;
        else if (type == NsdManager.class) name = Context.NSD_SERVICE;
        else if (type == PowerManager.class) name = Context.POWER_SERVICE;
        else if (type == WifiManager.class) name = Context.WIFI_SERVICE;
        else if (type == android.view.WindowManager.class) name = Context.WINDOW_SERVICE;
        else if (type == android.telephony.TelephonyManager.class) name = Context.TELEPHONY_SERVICE;
        else if (type == android.telecom.TelecomManager.class) name = Context.TELECOM_SERVICE;
        else if (type == android.bluetooth.BluetoothManager.class) name = Context.BLUETOOTH_SERVICE;
        else throw new IllegalArgumentException("no service name for " + type);
        return (T) context.getSystemService(name);
    }

    /** A foreground service needs startForegroundService from Android 8; before it, startService did the same. */
    static void startForegroundService(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
        else context.startService(intent);
    }

    /** {@code Files.readAllBytes} is Android 8. */
    static byte[] readFile(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(16, f.length()));
            byte[] b = new byte[16 * 1024];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    /** linux/if_addr.h's flags, as LinkAddress.getFlags says them. */
    private static final int IFA_F_TEMPORARY = 0x01, IFA_F_DADFAILED = 0x08, IFA_F_DEPRECATED = 0x20,
            IFA_F_TENTATIVE = 0x40;

    /**
     * The host of this receiver's QR code and its other links (PROTOCOL.md 1e, Address.qrHost): IPv4 on the LAN,
     * else a stable global or unique-local IPv6 in brackets, else the link-local one; "?" for none.
     */
    static String lanHost(Context context) {
        String h = Address.qrHost(ownAddresses(context));
        return h == null ? "?" : h;
    }

    /** As {@link #lanHost}, for a page a phone's browser opens: no link-local IPv6 host (a browser takes no zone). */
    static String browserHost(Context context) {
        String h = Address.browserHost(ownAddresses(context));
        return h == null ? "?" : h;
    }

    /**
     * This device's addresses on the Wi-Fi and Ethernet networks, with whether each is a temporary IPv6 one (RFC
     * 4941: it rotates, so no QR code names it). LinkProperties' flags say that (Android 5.0); NetworkInterface, the
     * fallback, cannot.
     */
    static java.util.List<Address.Own> ownAddresses(Context context) {
        java.util.List<Address.Own> out = new java.util.ArrayList<>();
        ConnectivityManager cm = context == null ? null : service(context, ConnectivityManager.class);
        if (cm != null) {
            try {
                for (android.net.Network n : cm.getAllNetworks()) {
                    android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
                    if (c == null || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                            || !(c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                            || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))) {
                        continue;
                    }
                    android.net.LinkProperties lp = cm.getLinkProperties(n);
                    if (lp == null) continue;
                    String iface = lp.getInterfaceName();
                    for (android.net.LinkAddress a : lp.getLinkAddresses()) {
                        // not yet usable (duplicate address detection under way) or refused by it: nobody reaches it
                        if ((a.getFlags() & (IFA_F_TENTATIVE | IFA_F_DADFAILED)) != 0) continue;
                        boolean temporary = (a.getFlags() & (IFA_F_TEMPORARY | IFA_F_DEPRECATED)) != 0;
                        out.add(new Address.Own(Address.text(a.getAddress()), iface, temporary));
                    }
                }
            } catch (RuntimeException e) {
                out.clear();   // a system that refuses: the interfaces then
            }
        }
        if (!out.isEmpty()) return out;
        try {
            for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!i.isUp() || i.isLoopback() || tunnel(i.getName())) continue;
                for (InetAddress a : Collections.list(i.getInetAddresses())) {
                    out.add(new Address.Own(Address.text(a), i.getName(), false));
                }
            }
        } catch (Exception ignored) {
            // no network
        }
        return out;
    }

    /**
     * A link-local {@code host} (a QR code's, without a zone) with the zone of the LAN interface it answers on: each of
     * this device's LAN interfaces in turn (PROTOCOL.md 1e), the first when none answers within a second and a half.
     * Null when this device has no link-local address on a LAN: nothing reaches it from here.
     */
    static String reachLinkLocal(Context context, String host, int port) {
        java.util.List<String> ifaces = new java.util.ArrayList<>();
        for (Address.Own o : ownAddresses(context)) {
            Address a = Address.parse(o.addr);
            if (a != null && a.isV6() && a.isLinkLocal() && !o.iface.isEmpty() && !ifaces.contains(o.iface)
                    && !Address.notALan(o.iface) && !o.iface.startsWith("p2p")) {
                ifaces.add(o.iface);
            }
        }
        Address h = Address.parse(host);
        if (h == null) return host;
        if (ifaces.isEmpty()) return null;
        if (ifaces.size() > 1) {
            for (String i : ifaces) {
                java.net.InetAddress at = Address.inet(h.zoned(i).toString());
                if (at == null) continue;
                try (java.net.Socket s = new java.net.Socket()) {
                    s.connect(new java.net.InetSocketAddress(at, port), 1500);
                    return h.zoned(i).toString();
                } catch (IOException | RuntimeException none) {
                    // not on this one
                }
            }
        }
        return h.zoned(ifaces.get(0)).toString();
    }

    /**
     * The first of {@link #nsdHosts}: which of a resolved service's addresses comes first (PROTOCOL.md 2), a
     * link-local IPv6 one with its zone. "" for none: the caller leaves the service out.
     */
    static String nsdHost(Context context, android.net.nsd.NsdServiceInfo s) {
        java.util.List<String> all = nsdHosts(context, s);
        return all.isEmpty() ? "" : all.get(0);
    }

    /**
     * Every one of a resolved service's addresses worth trying, in the order tried (PROTOCOL.md 2, Address.order):
     * all that Android 14's getHostAddresses gave (else the one address resolved), weighed against this device's own
     * subnets, so that an IPv4 one on ours comes first and one in a container's bridge is left out. Empty for none.
     */
    @android.annotation.SuppressLint("NewApi")   // each newer call behind its SDK_INT check
    static java.util.List<String> nsdHosts(Context context, android.net.nsd.NsdServiceInfo s) {
        String iface = "";
        if (Build.VERSION.SDK_INT >= 33 && s.getNetwork() != null) {
            ConnectivityManager cm = service(context, ConnectivityManager.class);
            android.net.LinkProperties lp = cm == null ? null : cm.getLinkProperties(s.getNetwork());
            if (lp != null && lp.getInterfaceName() != null) iface = lp.getInterfaceName();
        }
        java.util.List<InetAddress> all = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 34) all.addAll(s.getHostAddresses());
        else if (s.getHost() != null) all.add(s.getHost());
        // the interface the service was found on, else the scope its address came with; nothing the rule takes (a
        // VPN's alone) is nothing, not the raw address
        return Address.orderOf(all, iface, Address.ownNets());
    }

    /** A VPN's or the mobile network's interface: not where senders on the LAN find us. */
    static boolean tunnel(String name) {
        return name != null && name.matches("(tun|tap|ppp|wg|ipsec|rmnet|ccmni|clat).*");
    }

    /**
     * The first IPv4 address on a LAN interface (ConnectivityManager.getActiveNetwork is Android 6). Not a Wi-Fi
     * Direct group's (p2p-*): only the sender that joined it reaches that one.
     */
    static String ipv4() {
        try {
            for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!i.isUp() || i.isLoopback() || tunnel(i.getName()) || i.getName().startsWith("p2p")) continue;
                for (InetAddress a : Collections.list(i.getInetAddresses())) {
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
            // no network
        }
        return "?";
    }
}
