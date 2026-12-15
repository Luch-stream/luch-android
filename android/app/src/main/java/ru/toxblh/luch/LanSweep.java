// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.wifi.WifiManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Asking every address of the phone's LANs for a receiver (PROTOCOL.md 1b), for networks where mDNS finds nothing.
 * The phone's own hotspot is one of them: a car's head unit on it is a client the phone sweeps, and Android lists
 * no hotspot among ConnectivityManager's networks, so the interfaces are read themselves. On a hotspot's client the
 * gateway (the phone sharing it) is asked first. The rule is plain Java (luch-parity's spec/sweep.json drives it).
 */
final class LanSweep {
    private LanSweep() {
    }

    /** Names that are never a LAN with a TV on it (PROTOCOL.md 1b, one list on every platform). */
    static final String[] NOT_A_LAN = {"tun", "tap", "wg", "ppp", "ipsec", "utun", "gif", "stf", "tailscale", "zt",
            "nordlynx", "proton", "docker", "br-", "veth", "virbr", "lxc", "podman", "vmnet", "vboxnet", "awdl", "llw",
            "anpi", "rmnet", "r_rmnet", "rev_rmnet", "v4-", "clat", "ccmni", "pdp", "seth_lte", "wwan", "epdg", "dummy", "sit", "ip6tnl",
            "cni", "flannel", "cali", "cilium", "kube-", "vxlan", "weave", "lxdbr", "incusbr"};
    /** At most this many addresses per interface: the /22 around ours. */
    static final int MAX_HOSTS = 1024;
    /** Connections in flight (the protocol allows at most 128; an old head unit is better off with fewer threads). */
    static final int IN_FLIGHT = 64;
    static final int CONNECT_MS = 400, WELCOME_MS = 2000, ALL_MS = 20000;
    /** How often the list is asked again while it is on screen: a receiver that stops answering leaves it. */
    static final long AGAIN_MS = 120_000;

    /** An IPv4 interface: its name, address (an int, big-endian as written) and prefix, and its flags. */
    static final class Iface {
        final String name;
        final int addr;
        final int prefix;
        final boolean up, loopback, pointToPoint;

        Iface(String name, int addr, int prefix, boolean up, boolean loopback, boolean pointToPoint) {
            this.name = name;
            this.addr = addr;
            this.prefix = prefix;
            this.up = up;
            this.loopback = loopback;
            this.pointToPoint = pointToPoint;
        }

        /** From "a.b.c.d/p". */
        static Iface of(String name, String cidr, boolean up, boolean loopback, boolean pointToPoint) {
            String[] p = cidr.split("/");
            return new Iface(name, ip(p[0]), Integer.parseInt(p[1]), up, loopback, pointToPoint);
        }

        int mask() {
            return prefix == 0 ? 0 : -1 << (32 - prefix);
        }

        boolean holds(int a) {
            return (addr & mask()) == (a & mask());
        }
    }

    /** A complete entry of the neighbour table: a host known to be up. */
    static final class Neighbour {
        final int ip;
        final String iface;

        Neighbour(int ip, String iface) {
            this.ip = ip;
            this.iface = iface;
        }
    }

    /** One address to ask, and the interface it is asked on. */
    static final class Target {
        final int ip;
        final Iface via;

        Target(int ip, Iface via) {
            this.ip = ip;
            this.via = via;
        }
    }

    /** Never through a VPN (section 2), nor a cellular link or a bridge: up, not loopback or point-to-point, by name. */
    static boolean scannable(Iface i) {
        if (!i.up || i.loopback || i.pointToPoint || i.prefix < 8) return false;
        for (String p : NOT_A_LAN) if (i.name.startsWith(p)) return false;
        return true;
    }

    /** The addresses of {@code i}'s subnet (cut to the /22 around ours) nearest to ours first, without ours. */
    static List<Integer> targets(Iface i) {
        int prefix = Math.max(i.prefix, 32 - Integer.numberOfTrailingZeros(MAX_HOSTS));
        List<Integer> out = new ArrayList<>();
        if (prefix >= 31) return out;
        long me = i.addr & 0xffffffffL;
        long mask = (0xffffffffL << (32 - prefix)) & 0xffffffffL;
        long net = me & mask, last = net | (~mask & 0xffffffffL);
        // Outward from ours: one below, one above, and so on (ties: the lower first).
        for (long d = 1; d <= last - net; d++) {
            if (me - d > net) out.add((int) (me - d));
            if (me + d < last) out.add((int) (me + d));
        }
        return out;
    }

    /**
     * The order of the sweep (PROTOCOL.md 1b): every swept interface's gateway (on its subnet, not ours), then the
     * known neighbours, then the rest of each subnet nearest first; never an address of this phone. {@code gateways}:
     * the default gateway by interface.
     */
    static List<Target> order(List<Iface> ifaces, Map<String, Integer> gateways, List<Neighbour> arp) {
        List<Iface> swept = new ArrayList<>();
        for (Iface i : ifaces) if (scannable(i)) swept.add(i);
        List<Target> first = new ArrayList<>(), near = new ArrayList<>(), rest = new ArrayList<>();
        Set<Integer> taken = new HashSet<>();
        for (Iface i : ifaces) taken.add(i.addr);   // never an address of this phone (two on one subnet)
        for (Iface i : swept) {
            Integer g = gateways.get(i.name);
            int host = g == null ? 0 : g & ~i.mask();
            if (g != null && i.holds(g) && host != 0 && host != ~i.mask() && taken.add(g)) {
                first.add(new Target(g, i));
            }
        }
        Map<Iface, List<Integer>> plans = new HashMap<>();
        for (Iface i : swept) plans.put(i, targets(i));
        for (Iface i : swept) {
            Set<Integer> mine = new HashSet<>(plans.get(i));
            for (Neighbour n : arp) {
                if (n.iface.equals(i.name) && mine.contains(n.ip) && taken.add(n.ip)) near.add(new Target(n.ip, i));
            }
        }
        for (Iface i : swept) for (int a : plans.get(i)) if (taken.add(a)) rest.add(new Target(a, i));
        first.addAll(near);
        first.addAll(rest);
        return first;
    }

    /** Complete entries of /proc/net/arp (unreadable from Android 10 on: then none, and the sweep goes on). */
    static List<Neighbour> neighbours(String arp) {
        List<Neighbour> out = new ArrayList<>();
        String[] lines = arp.split("\n");
        for (int k = 1; k < lines.length; k++) {
            String[] f = lines[k].trim().split("\\s+");
            if (f.length < 6 || f[2].equals("0x0")) continue;
            try {
                out.add(new Neighbour(ip(f[0]), f[5]));
            } catch (IllegalArgumentException ignored) {
                // not an address
            }
        }
        return out;
    }

    /** The receiver a probe's welcome tells of: only a welcome of the plain port's version with an id. */
    static Luch.Receiver receiverFrom(JSONObject w, String address, int port) {
        if (w == null || !"welcome".equals(w.optString("t")) || w.optInt("v", -1) != Luch.VERSION) return null;
        String id = w.optString("id", "");
        if (id.isEmpty()) return null;
        StringBuilder dec = new StringBuilder();
        JSONArray d = w.optJSONArray("decoders");
        for (int k = 0; d != null && k < d.length(); k++) {
            if (dec.length() > 0) dec.append(',');
            dec.append(d.optString(k).replace("video/", ""));
        }
        return new Luch.Receiver(id, w.optString("name", id), w.optString("model", ""), address, port, dec.toString(),
                w.optInt("tls_port", 0));
    }

    static int ip(String dotted) {
        String[] p = dotted.trim().split("\\.");
        if (p.length != 4) throw new IllegalArgumentException(dotted);
        int out = 0;
        for (String s : p) {
            int v = Integer.parseInt(s);
            if (v < 0 || v > 255) throw new IllegalArgumentException(dotted);
            out = out << 8 | v;
        }
        return out;
    }

    static String text(int ip) {
        return (ip >>> 24) + "." + (ip >>> 16 & 255) + "." + (ip >>> 8 & 255) + "." + (ip & 255);
    }

    // ---- the Android part ----

    /** This phone's IPv4 interfaces, its hotspot's too (no ConnectivityManager network). */
    static List<Iface> interfaces() {
        List<Iface> out = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                try {
                    // isUp is IFF_UP alone on Android 5 and 6, IFF_UP and IFF_RUNNING later: the best there is.
                    boolean up = n.isUp(), lo = n.isLoopback(), p2p = n.isPointToPoint();
                    for (InterfaceAddress a : n.getInterfaceAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        byte[] b = a.getAddress().getAddress();
                        int addr = (b[0] & 255) << 24 | (b[1] & 255) << 16 | (b[2] & 255) << 8 | (b[3] & 255);
                        out.add(new Iface(n.getName(), addr, a.getNetworkPrefixLength(), up, lo, p2p));
                    }
                } catch (IOException | RuntimeException gone) {
                    // this one went away while it was read: the others still count
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.w(LuchService.TAG, "sweep: no interfaces (" + e + ")");
        }
        return out;
    }

    /**
     * The default gateway of each interface: from every network's routes, and the Wi-Fi's DHCP answer for a device
     * whose routes say none (put on the interface whose subnet holds it).
     */
    @SuppressWarnings("deprecation")   // getAllNetworks, getDhcpInfo: their replacements need API 31 and do the same
    static Map<String, Integer> gateways(Context context, List<Iface> ifaces) {
        Map<String, Integer> out = new HashMap<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network n : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp == null) continue;
                for (RouteInfo r : lp.getRoutes()) {
                    InetAddress g = r.getGateway();
                    if (!r.isDefaultRoute() || !(g instanceof Inet4Address)) continue;
                    String name = r.getInterface() != null ? r.getInterface() : lp.getInterfaceName();
                    if (name != null) out.put(name, ip(g.getHostAddress()));
                }
            }
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "sweep: no routes (" + e + ")");
        }
        try {
            WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int g = wifi == null || wifi.getDhcpInfo() == null ? 0 : Integer.reverseBytes(wifi.getDhcpInfo().gateway);
            if (g != 0) {
                for (Iface i : ifaces) if (!out.containsKey(i.name) && i.holds(g) && scannable(i)) out.put(i.name, g);
            }
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "sweep: no DHCP answer (" + e + ")");
        }
        return out;
    }

    static List<Neighbour> neighbours() {
        // Android 10 and later keep it from apps (SELinux denies the read and logs it): not tried there.
        if (android.os.Build.VERSION.SDK_INT >= 29) return Collections.emptyList();
        StringBuilder s = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/net/arp"))) {
            for (String l; (l = r.readLine()) != null; ) s.append(l).append('\n');
        } catch (IOException | RuntimeException e) {
            return Collections.emptyList();   // a vendor that keeps it from apps sooner
        }
        return neighbours(s.toString());
    }

    /**
     * The networks the phone knows, by interface name, VPNs left out: a probe on one is bound to it, so it goes there
     * whatever the default network is (mobile data while the Wi-Fi has no internet) and past a VPN that lets apps by.
     * A hotspot has none.
     */
    @SuppressWarnings("deprecation")   // getAllNetworks: its replacement needs API 31 and does the same
    static Map<String, Network> networks(Context context, boolean[] vpn, Set<String> cellular) {
        Map<String, Network> out = new HashMap<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                LinkProperties lp = cm.getLinkProperties(n);
                String name = lp == null ? null : lp.getInterfaceName();
                if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpn[0] = true;
                } else if (name != null && c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    cellular.add(name);   // mobile data under any name (an emulator's is eth0): never a LAN
                } else if (name != null) {
                    out.put(name, n);
                }
            }
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "sweep: no networks (" + e + ")");
        }
        return out;
    }

    private static Thread running;
    private static java.util.concurrent.atomic.AtomicBoolean alive;
    private static int holders;
    /** When the last sweep began: screens coming and going do not start one sooner than {@link #MIN_GAP_MS}. */
    private static volatile long lastStart;
    static final long MIN_GAP_MS = 30_000;

    /** Sweeps now and every {@link #AGAIN_MS} while some screen holds it; the first holder starts it. */
    static synchronized void hold(Context context) {
        if (holders++ > 0) return;
        Context app = context.getApplicationContext();
        java.util.concurrent.atomic.AtomicBoolean on = new java.util.concurrent.atomic.AtomicBoolean(true);
        alive = on;
        Thread t = new Thread(() -> {
            // What an earlier hold left listed (a show started from it) leaves when it no longer answers.
            Set<String> listed = Luch.sweptIds();
            try {
                Thread.sleep(Math.max(0, lastStart + MIN_GAP_MS - System.currentTimeMillis()));
                while (on.get() && !Thread.currentThread().isInterrupted()) {
                    lastStart = System.currentTimeMillis();
                    Set<String> now = sweep(app, on);
                    if (!on.get() || Thread.currentThread().isInterrupted()) break;
                    if (now != null) {   // null: cut short, so not answering says nothing
                        for (String id : listed) if (!now.contains(id)) Luch.receiverGone(Luch.SWEPT + id);
                        listed = now;
                    }
                    Thread.sleep(AGAIN_MS);
                }
            } catch (InterruptedException stopped) {
                // released
            }
        }, "luch-sweep");
        t.setDaemon(true);
        running = t;
        t.start();
    }

    /**
     * A refresh's sweep (source "sweep"), at once and beside the one {@link #hold} repeats: whole when every address
     * was asked (what it listed and did not hear then leaves, Recheck), not when cut short (20 s) or a network refused.
     */
    static Refresh.Scan scan(Context context) {
        Context app = context.getApplicationContext();
        java.util.concurrent.atomic.AtomicBoolean on = new java.util.concurrent.atomic.AtomicBoolean(true);
        return new Refresh.Scan() {
            private Thread t;

            @Override
            public String source() {
                return "sweep";
            }

            @Override
            public Refresh.Start start(Refresh.Done done) {
                t = new Thread(() -> {
                    lastStart = System.currentTimeMillis();
                    Set<String> found = sweep(app, on);
                    if (on.get()) done.done(found != null);
                }, "luch-sweep-refresh");
                t.setDaemon(true);
                t.start();
                return Refresh.Start.OK;
            }

            @Override
            public void cancel() {
                on.set(false);   // a probe still in flight lists nothing now
                if (t != null) t.interrupt();   // its pool stops asking (sweep's awaitTermination)
            }
        };
    }

    /** Lets go of {@link #hold}; the last stops the sweep, {@code forget}: what it found leaves the list. */
    static synchronized void release(boolean forget) {
        if (holders == 0 || --holders > 0) return;
        if (running != null) running.interrupt();
        if (alive != null) alive.set(false);   // a probe still in flight lists nothing now
        running = null;
        if (forget) Luch.forgetSwept();
    }

    /**
     * The probe of PROTOCOL.md 1b on {@code s}: 400 ms to connect (an empty address costs no more), 2 s for the
     * welcome, then bye. Null when nothing there speaks Luch.
     */
    static JSONObject ask(Socket s, InetSocketAddress at, JSONObject hello) throws IOException, org.json.JSONException {
        return ask(s, at, hello, CONNECT_MS);
    }

    /** {@link #ask} with its own time to connect (a routed network's address, ByAddress). */
    static JSONObject ask(Socket s, InetSocketAddress at, JSONObject hello, int connectMs)
            throws IOException, org.json.JSONException {
        s.connect(at, connectMs);
        Link l = new Link(s, null, null);
        l.send(hello.put("v", Luch.VERSION).put("probe", true));
        JSONObject w = l.next(WELCOME_MS);
        try {
            l.send(new JSONObject().put("t", "bye"));
        } catch (IOException ignored) {
            // gone already
        }
        return w;
    }

    /**
     * One sweep of every LAN, its finds listed while {@code alive}; the ids it found, or null when it was cut short
     * (20 s in all) before every address was asked. Never through a VPN (PROTOCOL.md 2): a probe goes on its
     * interface's network; an interface with none (a hotspot) is swept from its own address only while no VPN is up,
     * as Android's VPN rules may come before the hotspot's routes.
     */
    static Set<String> sweep(Context context, java.util.concurrent.atomic.AtomicBoolean alive) {
        List<Iface> ifaces = interfaces();
        boolean[] vpn = {false};
        Set<String> cellular = new HashSet<>();
        Map<String, Network> networks = networks(context, vpn, cellular);
        // A cellular network is out before the order is made: its addresses stay this phone's own, never asked.
        List<Iface> lans = new ArrayList<>();
        for (Iface i : ifaces) {
            lans.add(cellular.contains(i.name)
                    ? new Iface(i.name, i.addr, i.prefix, false, i.loopback, i.pointToPoint) : i);
        }
        List<Target> order = new ArrayList<>();
        Set<String> skipped = new LinkedHashSet<>();
        for (Target t : order(lans, gateways(context, ifaces), neighbours())) {
            if (networks.get(t.via.name) == null && vpn[0]) skipped.add(t.via.name);
            else order.add(t);
        }
        if (!skipped.isEmpty()) Log.i(LuchService.TAG, "sweep: a VPN is on, not asked on " + skipped);
        Set<String> found = Collections.synchronizedSet(new LinkedHashSet<>());
        // The receivers added by their address, on any network this phone has a route to (ByAddress).
        List<ByAddress.Kept> kept = ByAddress.kept(context);
        if (order.isEmpty() && kept.isEmpty()) return found;
        JSONObject hello;
        try {
            hello = Link.helloFrom(context);
        } catch (org.json.JSONException e) {
            return found;
        }
        String own = Luch.id(context);
        String helloText = hello.toString();
        ExecutorService pool = Executors.newFixedThreadPool(IN_FLIGHT, r -> {
            Thread t = new Thread(r, "luch-sweep-ask");
            t.setDaemon(true);
            return t;
        });
        Set<String> nets = new LinkedHashSet<>();
        // An interface whose network refused a socket (a VPN that lets no app by) is not asked any further.
        Set<String> refused = Collections.synchronizedSet(new HashSet<>());
        for (Target t : order) {
            nets.add(t.via.name);
            Network on = networks.get(t.via.name);
            pool.execute(() -> {
                if (refused.contains(t.via.name)) return;
                String to = text(t.ip);
                Socket s = new Socket();
                try {
                    if (on != null) {
                        try {
                            on.bindSocket(s);
                        } catch (IOException | RuntimeException e) {
                            // With no VPN up the interface's own address does as well; with one it might not.
                            if (vpn[0]) {
                                if (refused.add(t.via.name)) {
                                    Log.i(LuchService.TAG, "sweep: " + t.via.name + " refused a socket (" + e + ")");
                                }
                                return;
                            }
                            s.close();
                            s = new Socket();
                            s.bind(new InetSocketAddress(InetAddress.getByName(text(t.via.addr)), 0));
                        }
                    } else {
                        s.bind(new InetSocketAddress(InetAddress.getByName(text(t.via.addr)), 0));
                    }
                    Luch.Receiver r = receiverFrom(ask(s, new InetSocketAddress(to, Luch.PORT),
                            new JSONObject(helloText)), to, Luch.PORT);
                    if (r != null && !r.id.equals(own)) {
                        found.add(r.id);
                        synchronized (LanSweep.class) {
                            if (alive.get()) Luch.receiverSwept(r);
                        }
                    }
                } catch (IOException | org.json.JSONException | RuntimeException ignored) {
                    // nobody there
                } finally {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                        // closed
                    }
                }
            });
        }
        for (ByAddress.Kept k : kept) {
            pool.execute(() -> {
                Luch.Receiver r = ByAddress.probe(context, k.host, k.port);
                if (r == null) return;
                found.add(r.id);
                synchronized (LanSweep.class) {
                    if (alive.get()) Luch.receiverSwept(r);
                }
            });
        }
        pool.shutdown();
        boolean whole;
        try {
            whole = pool.awaitTermination(ALL_MS, TimeUnit.MILLISECONDS);
            if (!whole) pool.shutdownNow();
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
            whole = false;
        }
        Log.i(LuchService.TAG, "sweep: asked " + order.size() + " addresses on " + nets
                + (kept.isEmpty() ? "" : " and " + kept.size() + " added by address") + (whole ? "" : " (cut short)")
                + ", found " + found.size());
        return whole && refused.isEmpty() ? found : null;
    }
}
