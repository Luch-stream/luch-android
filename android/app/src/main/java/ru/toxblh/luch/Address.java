// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * An address of either family (PROTOCOL.md 1e, 2): IPv4, or IPv6 with its zone when it is link-local ({@code
 * fe80::1%wlan0}, the interface it is reached on). How a link's host is read and written, which of a receiver's
 * addresses is taken, what limits count a peer by, and whether media came from the control connection's address.
 * Plain Java, never a DNS lookup; luch-parity's spec/addresses.json has the cases (AddressTest, ParityAddresses).
 */
final class Address {
    /** 4 or 16 bytes, network order. */
    private final byte[] bytes;
    /** An IPv6 address's zone: the interface's name or number; empty for none, always for IPv4. */
    final String zone;

    private Address(byte[] bytes, String zone) {
        this.bytes = bytes;
        this.zone = zone == null ? "" : zone;
    }

    byte[] bytes() {
        return bytes.clone();
    }

    boolean isV6() {
        return bytes.length == 16;
    }

    /** 169.254/16, fe80::/10. */
    boolean isLinkLocal() {
        return isV6() ? (bytes[0] & 0xff) == 0xfe && (bytes[1] & 0xc0) == 0x80
                : (bytes[0] & 0xff) == 169 && (bytes[1] & 0xff) == 254;
    }

    boolean isLoopback() {
        if (!isV6()) return (bytes[0] & 0xff) == 127;
        for (int i = 0; i < 15; i++) if (bytes[i] != 0) return false;
        return bytes[15] == 1;
    }

    boolean isUnspecified() {
        for (byte b : bytes) if (b != 0) return false;
        return true;
    }

    boolean isMulticast() {
        return isV6() ? (bytes[0] & 0xff) == 0xff : (bytes[0] & 0xf0) == 0xe0;
    }

    /** The address alone, without a zone: dotted for IPv4, RFC 5952 for IPv6 (lower case, the longest zero run ::). */
    String bare() {
        if (!isV6()) return (bytes[0] & 0xff) + "." + (bytes[1] & 0xff) + "." + (bytes[2] & 0xff) + "." + (bytes[3] & 0xff);
        int[] g = new int[8];
        for (int i = 0; i < 8; i++) g[i] = (bytes[2 * i] & 0xff) << 8 | (bytes[2 * i + 1] & 0xff);
        int bestAt = -1, bestLen = 1;
        for (int i = 0; i < 8; ) {
            if (g[i] != 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < 8 && g[j] == 0) j++;
            if (j - i > bestLen) {
                bestAt = i;
                bestLen = j - i;
            }
            i = j;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestAt) {
                sb.append("::");
                i += bestLen - 1;
                continue;
            }
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ':') sb.append(':');
            sb.append(Integer.toHexString(g[i]));
        }
        return sb.toString();
    }

    /** With the zone: what is kept as a peer's address and connected to. */
    @Override
    public String toString() {
        return zone.isEmpty() ? bare() : bare() + "%" + zone;
    }

    /** How a URL or the QR code names it (RFC 3986): brackets around IPv6, never the zone. */
    String urlHost() {
        return isV6() ? "[" + bare() + "]" : bare();
    }

    /** The same address with another zone ("" for none). */
    Address zoned(String zone) {
        return new Address(bytes, zone);
    }

    /**
     * What limits and bans count a peer by (PROTOCOL.md 2): IPv4 and link-local IPv6 by the address (no zone), another
     * IPv6 address by its /64, which one device has whole and changes addresses in (RFC 4941).
     */
    String peerKey() {
        if (!isV6() || isLinkLocal()) return bare();
        byte[] b = Arrays.copyOf(bytes, 16);
        Arrays.fill(b, 8, 16, (byte) 0);
        return new Address(b, "").bare() + "/64";
    }

    // ---- reading ----

    /**
     * {@code 192.168.1.20}, {@code 2001:db8::20}, {@code fe80::1%wlan0}, the same in brackets; an IPv4-mapped IPv6
     * address is the IPv4 one. Null for a name or anything else.
     */
    static Address parse(String text) {
        if (text == null) return null;
        String t = text;
        if (t.startsWith("[") || t.endsWith("]")) {
            if (!t.startsWith("[") || !t.endsWith("]") || t.length() < 3) return null;
            t = t.substring(1, t.length() - 1);
        }
        String zone = "";
        int pct = t.indexOf('%');
        if (pct >= 0) {
            zone = t.substring(pct + 1);
            t = t.substring(0, pct);
        }
        if (t.indexOf(':') < 0) {
            byte[] v4 = v4(t);
            return v4 == null ? null : new Address(v4, "");
        }
        byte[] v6 = v6(t);
        if (v6 == null) return null;
        if (mapped(v6)) return new Address(Arrays.copyOfRange(v6, 12, 16), "");
        return new Address(v6, zone);
    }

    /** What a socket said (accept, receive, getLocalAddress): mapped IPv4 as IPv4; a link-local scope as the zone. */
    static Address of(InetAddress a) {
        if (a == null) return null;
        byte[] b = a.getAddress();
        if (b.length == 16 && mapped(b)) return new Address(Arrays.copyOfRange(b, 12, 16), "");
        String zone = "";
        if (a instanceof Inet6Address && (b[0] & 0xff) == 0xfe && (b[1] & 0xc0) == 0x80) {
            Inet6Address six = (Inet6Address) a;
            NetworkInterface nif = six.getScopedInterface();
            if (nif == null && six.getScopeId() != 0) {
                try {
                    nif = NetworkInterface.getByIndex(six.getScopeId());
                } catch (java.net.SocketException | RuntimeException gone) {
                    nif = null;
                }
            }
            if (nif != null) zone = nif.getName();
            else if (six.getScopeId() != 0) zone = String.valueOf(six.getScopeId());
        }
        return new Address(b, zone);
    }

    /** {@link #of}'s text: what a connection's peer is kept as ({@code 2001:db8::20}, not the JDK's long form). */
    static String text(InetAddress a) {
        Address x = of(a);
        return x == null ? null : x.toString();
    }

    private static boolean mapped(byte[] b) {
        for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
        return (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
    }

    /** A dotted quad: four numbers 0-255 without leading zeros. */
    private static byte[] v4(String t) {
        String[] p = t.split("\\.", -1);
        if (p.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String s = p[i];
            if (s.isEmpty() || s.length() > 3 || (s.length() > 1 && s.charAt(0) == '0')) return null;
            int v = 0;
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                if (c < '0' || c > '9') return null;
                v = v * 10 + (c - '0');
            }
            if (v > 255) return null;
            out[i] = (byte) v;
        }
        return out;
    }

    /** RFC 4291 text: groups of 1-4 hex digits, one {@code ::} at most, a dotted quad as the last 32 bits. */
    private static byte[] v6(String t) {
        int dc = t.indexOf("::");
        if (dc >= 0 && t.indexOf("::", dc + 1) >= 0) return null;
        String head = dc >= 0 ? t.substring(0, dc) : t, tail = dc >= 0 ? t.substring(dc + 2) : "";
        // a dotted quad only as the last 32 bits: at the end of the tail, or of the whole without ::
        int[] h = groups(head, dc < 0), tl = groups(tail, true);
        if (h == null || tl == null) return null;
        int n = h.length + tl.length;
        if (dc < 0 ? n != 8 : n > 7) return null;
        byte[] out = new byte[16];
        for (int i = 0; i < h.length; i++) {
            out[2 * i] = (byte) (h[i] >> 8);
            out[2 * i + 1] = (byte) h[i];
        }
        for (int i = 0; i < tl.length; i++) {
            int at = 8 - tl.length + i;
            out[2 * at] = (byte) (tl[i] >> 8);
            out[2 * at + 1] = (byte) tl[i];
        }
        return out;
    }

    /**
     * 16-bit groups of {@code s} ("" is none); a dotted quad at the end is two where {@code dottedLast} allows it.
     * Hex digits in ASCII only. Null when malformed.
     */
    private static int[] groups(String s, boolean dottedLast) {
        if (s.isEmpty()) return new int[0];
        String[] p = s.split(":", -1);
        int extra = p[p.length - 1].indexOf('.') >= 0 ? 1 : 0;
        if (extra == 1 && !dottedLast) return null;
        int[] out = new int[p.length + extra];
        for (int i = 0; i < p.length; i++) {
            String g = p[i];
            if (i == p.length - 1 && extra == 1) {
                byte[] q = v4(g);
                if (q == null) return null;
                out[i] = (q[0] & 0xff) << 8 | (q[1] & 0xff);
                out[i + 1] = (q[2] & 0xff) << 8 | (q[3] & 0xff);
                break;
            }
            if (g.isEmpty() || g.length() > 4) return null;
            int v = 0;
            for (int k = 0; k < g.length(); k++) {
                char c = g.charAt(k);
                int d = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10
                        : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
                if (d < 0) return null;
                v = v << 4 | d;
            }
            out[i] = v;
        }
        return out;
    }

    // ---- links (PROTOCOL.md 1e) ----

    /** What a link names: an address without a zone, a port, the pairing token (null when none). */
    static final class Link {
        final String host;
        final int port;
        final String token;

        Link(String host, int port, String token) {
            this.host = host;
            this.port = port;
            this.token = token;
        }
    }

    /** A link's host: an address of either family, its zone dropped (it names the receiver's interface); else null. */
    private static String linkAddress(String text) {
        if (text.startsWith("[") != text.endsWith("]")) return null;
        Address a = parse(text);
        return a == null || a.isUnspecified() ? null : a.bare();
    }

    /**
     * A receiver's QR code ({@code luch://connect?host=…&port=…&t=…}) or what a person typed ({@code 192.168.1.20},
     * {@code 192.168.1.20:47800}, {@code 2001:db8::20}, {@code [2001:db8::20]:47800}); null when it names no address.
     */
    static Link readLink(String text, int defaultPort) {
        if (text == null) return null;
        text = text.trim();
        int port = defaultPort;
        String token = null, host = null;
        String prefix = "luch://connect?";
        if (text.startsWith(prefix)) {
            for (String kv : text.substring(prefix.length()).split("&", -1)) {
                int eq = kv.indexOf('=');
                String k = eq < 0 ? kv : kv.substring(0, eq), v = eq < 0 ? "" : kv.substring(eq + 1);
                if (k.equals("host")) {
                    String h = unquote(v);
                    host = h == null ? null : linkAddress(h);
                } else if (k.equals("port")) {
                    port = digits(v);
                    if (port < 0) return null;
                } else if (k.equals("t")) {
                    token = v.length() == 8 && v.matches("[0-9a-fA-F]{8}") ? v.toLowerCase(Locale.ROOT) : null;
                }
            }
        } else if (text.startsWith("[")) {
            int close = text.indexOf(']');
            if (close < 0) return null;
            host = linkAddress(text.substring(0, close + 1));
            String rest = text.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) return null;
                port = digits(rest.substring(1));
                if (port < 0) return null;
            }
        } else if (text.indexOf(':') >= 0 && text.indexOf(':') == text.lastIndexOf(':')) {
            int c = text.indexOf(':');
            port = digits(text.substring(c + 1));
            if (port < 0) return null;
            host = linkAddress(text.substring(0, c));
        } else {
            host = linkAddress(text);
        }
        if (host == null || port <= 0 || port >= 65536) return null;
        return new Link(host, port, token);
    }

    /** ASCII digits alone (no sign, no space) as a number; -1 otherwise, 65536 for any larger. */
    private static int digits(String s) {
        if (s.isEmpty()) return -1;
        long v = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            v = Math.min(65536, v * 10 + (c - '0'));
        }
        return (int) v;
    }

    /** %XX decoded as UTF-8 ({@code +} stays: a query's host is no form); a broken escape kept as it is (Python's unquote). */
    private static String unquote(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < b.length; i++) {
            int hi = b[i] == '%' && i + 2 < b.length ? hex(b[i + 1]) : -1, lo = hi < 0 ? -1 : hex(b[i + 2]);
            if (lo >= 0) {
                out.write(hi << 4 | lo);
                i += 2;
            } else {
                out.write(b[i]);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int hex(byte c) {
        return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    }

    /** What a receiver writes as its link's {@code host=} for one of its addresses: IPv6 in brackets, never a zone. */
    static String linkHost(String address) {
        Address a = parse(address);
        return a == null ? null : a.urlHost();
    }

    /** {@code host:port} for a log or a person: {@code [2001:db8::20]:47800}, a zone kept. */
    static String hostPort(String host, int port) {
        return (host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + port;
    }

    // ---- which address (PROTOCOL.md 2) ----

    /** Apple's peer-to-peer Wi-Fi: no LAN, but a service mDNS found on it is reached by its link-local IPv6 address. */
    static final String[] PEER_TO_PEER = {"awdl", "llw"};

    static boolean peerToPeer(String iface) {
        for (String p : PEER_TO_PEER) if (iface.startsWith(p)) return true;
        return false;
    }

    static boolean notALan(String iface) {
        for (String p : LanSweep.NOT_A_LAN) if (iface.startsWith(p)) return true;
        return false;
    }

    /** One of a receiver's addresses as mDNS resolved it, with the interface it came on ("" when not known). */
    static final class Found {
        final String addr, iface;

        Found(String addr, String iface) {
            this.addr = addr;
            this.iface = iface == null ? "" : iface;
        }
    }

    /**
     * Which of {@code found} to connect to (spec/addresses.json {@code pick}): IPv4 outside 169.254/16 first; else a
     * global or unique-local IPv6 one; else IPv6 link-local, written with its interface as the zone; IPv4 link-local
     * last. Never an interface that is not a LAN, but the peer-to-peer Wi-Fi's link-local IPv6 after a LAN's of the
     * same rank. Ties: the order found. Null: nothing usable. The first of {@link #order} with none of
     * this device's own addresses.
     */
    static String pick(List<Found> found) {
        List<String> all = order(found, java.util.Collections.<Net>emptyList());
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * {@link #pick} over what a resolve gave ({@code all}), all found on {@code iface} ("" when not known: each
     * address's own scope is its zone then). Null: nothing the rule takes (a VPN's alone), never the raw address.
     */
    static String pickOf(List<InetAddress> all, String iface) {
        List<Found> found = new java.util.ArrayList<>();
        for (InetAddress a : all) {
            Address x = of(a);
            if (x != null) found.add(new Found(x.toString(), iface == null || iface.isEmpty() ? x.zone : iface));
        }
        return pick(found);
    }

    /** One of this device's own addresses with its prefix ({@code 192.168.0.10/24}) and its interface. */
    static final class Net {
        final Address addr;
        final int prefix;
        final String iface;

        Net(Address addr, int prefix, String iface) {
            this.addr = addr;
            this.prefix = prefix;
            this.iface = iface == null ? "" : iface;
        }

        /** {@code 192.168.0.10/24} on {@code iface}; null for anything else. */
        static Net of(String cidr, String iface) {
            int slash = cidr.indexOf('/');
            Address a = parse(slash < 0 ? cidr : cidr.substring(0, slash));
            if (a == null) return null;
            int max = a.isV6() ? 128 : 32, p = max;
            if (slash >= 0) {
                p = digits(cidr.substring(slash + 1));
                if (p < 0 || p > max) return null;
            }
            return new Net(a, p, iface);
        }

        boolean holds(Address x) {
            if (x.isV6() != addr.isV6()) return false;
            byte[] a = addr.bytes, b = x.bytes;
            int whole = prefix / 8, rest = prefix % 8;
            for (int i = 0; i < whole; i++) if (a[i] != b[i]) return false;
            if (rest == 0) return true;
            int mask = (0xff << (8 - rest)) & 0xff;
            return (a[whole] & mask) == (b[whole] & mask);
        }
    }

    /** This device's own addresses on interfaces that are up, with their prefixes (for {@link #order}). */
    static List<Net> ownNets() {
        List<Net> out = new java.util.ArrayList<>();
        try {
            java.util.Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            if (all == null) return out;
            for (NetworkInterface i : java.util.Collections.list(all)) {
                if (!i.isUp() || i.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : i.getInterfaceAddresses()) {
                    Address a = of(ia.getAddress());
                    if (a != null) out.add(new Net(a.zoned(""), ia.getNetworkPrefixLength(), i.getName()));
                }
            }
        } catch (java.net.SocketException | RuntimeException e) {
            // no interfaces to say: no address is on one of ours then
        }
        return out;
    }

    /** A container's or VM's bridge, a tunnel: not a LAN, but Apple's peer-to-peer Wi-Fi, which is ranked of its own. */
    private static boolean virtual(String iface) {
        return notALan(iface) && !peerToPeer(iface);
    }

    /**
     * Every one of {@code found} worth trying, in the order tried (spec/addresses.json {@code order}, PROTOCOL.md 2):
     * IPv4 on a subnet of one of {@code own}'s LAN interfaces first; other IPv4 outside 169.254/16; global or
     * unique-local IPv6; IPv6 link-local with the zone of the interface it was heard on; IPv4 link-local last.
     * Left out: what was heard on an interface that is not a LAN (but the peer-to-peer Wi-Fi's link-local IPv6,
     * after a LAN's of the same rank), an address whose most specific subnet among {@code own} is a container's or
     * VM's bridge's (it would go into this device's own bridge), the same address twice. Ties: the order found.
     * {@link #pick} is its first with no {@code own}.
     */
    static List<String> order(List<Found> found, List<Net> own) {
        final class Ranked {
            final int rank, at;
            final String text;

            Ranked(int rank, int at, String text) {
                this.rank = rank;
                this.at = at;
                this.text = text;
            }
        }
        List<Ranked> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < found.size(); i++) {
            Found f = found.get(i);
            Address a = parse(f.addr);
            if (a == null || a.isUnspecified()) continue;
            boolean p2p = peerToPeer(f.iface);
            if (p2p) {
                if (!a.isV6() || !a.isLinkLocal()) continue;
            } else if (notALan(f.iface)) {
                continue;
            }
            boolean lanV4 = false;
            if (!a.isLinkLocal()) {
                Net holding = null;
                for (Net n : own) if (n.holds(a) && (holding == null || n.prefix > holding.prefix)) holding = n;
                if (holding != null && virtual(holding.iface)) continue;
                lanV4 = !a.isV6() && holding != null;
            }
            int rank = !a.isV6() ? (a.isLinkLocal() ? 4 : lanV4 ? 0 : 1) : a.isLinkLocal() ? 3 : 2;
            String text;
            if (a.isV6() && a.isLinkLocal()) text = (f.iface.isEmpty() ? a : a.zoned(f.iface)).toString();
            else text = a.bare();
            if (!seen.add(text)) continue;
            out.add(new Ranked(rank * 2 + (p2p ? 1 : 0), i, text));
        }
        java.util.Collections.sort(out, (x, y) -> x.rank != y.rank ? Integer.compare(x.rank, y.rank)
                : Integer.compare(x.at, y.at));
        List<String> texts = new java.util.ArrayList<>();
        for (Ranked r : out) texts.add(r.text);
        return texts;
    }

    /** {@link #order} over what a resolve gave, as {@link #pickOf} takes it. */
    static List<String> orderOf(List<InetAddress> all, String iface, List<Net> own) {
        List<Found> found = new java.util.ArrayList<>();
        for (InetAddress a : all) {
            Address x = of(a);
            if (x != null) found.add(new Found(x.toString(), iface == null || iface.isEmpty() ? x.zone : iface));
        }
        return order(found, own);
    }

    /** One of this device's interfaces as {@link #announce} weighs it. */
    static final class Iface {
        final String name;
        /** Its addresses with their prefixes ({@code 192.168.0.26/24}). */
        final List<String> addrs;
        final boolean up, loopback, defaultRoute;

        Iface(String name, List<String> addrs, boolean up, boolean loopback, boolean defaultRoute) {
            this.name = name;
            this.addrs = addrs;
            this.up = up;
            this.loopback = loopback;
            this.defaultRoute = defaultRoute;
        }
    }

    /**
     * Which of its own addresses a receiver announces, and on which interface (spec/addresses.json {@code announce},
     * PROTOCOL.md 2): only the families it listens on ({@code listens}: "both", "ipv4" or "ipv6"), only on
     * interfaces that are up, not loopback and LANs (Apple's peer-to-peer Wi-Fi with its link-local IPv6 alone,
     * last); with no LAN address, every interface up and not loopback (a VPN that is the only network). The one with
     * the default route first. {@code only}: the interface a person chose, that alone while it is up with an address.
     * Each {@link Found} is an address and its interface.
     */
    static List<Found> announce(List<Iface> ifaces, String listens, String only) {
        boolean v4 = !"ipv6".equals(listens), v6 = !"ipv4".equals(listens);
        List<Iface> up = new java.util.ArrayList<>();
        for (Iface i : ifaces) if (i.up && !i.loopback) up.add(i);
        if (only != null && !only.isEmpty()) {
            for (Iface i : up) {
                if (!i.name.equals(only)) continue;
                List<Found> chosen = announced(i, false, v4, v6);
                if (!chosen.isEmpty()) return chosen;
                break;
            }
        }
        List<Iface> first = new java.util.ArrayList<>();
        for (Iface i : up) if (i.defaultRoute) first.add(i);
        for (Iface i : up) if (!i.defaultRoute) first.add(i);
        List<Found> out = new java.util.ArrayList<>();
        for (Iface i : first) if (!notALan(i.name)) out.addAll(announced(i, false, v4, v6));
        if (out.isEmpty()) for (Iface i : first) if (!peerToPeer(i.name)) out.addAll(announced(i, false, v4, v6));
        for (Iface i : up) if (peerToPeer(i.name)) out.addAll(announced(i, true, v4, v6));
        return out;
    }

    private static List<Found> announced(Iface i, boolean p2p, boolean v4, boolean v6) {
        List<Found> out = new java.util.ArrayList<>();
        for (String c : i.addrs) {
            Net n = Net.of(c, i.name);
            if (n == null) continue;
            Address a = n.addr.zoned("");
            if (a.isV6() ? !v6 : !v4) continue;
            if (a.isLoopback() || a.isMulticast() || a.isUnspecified()) continue;
            if (p2p && !(a.isV6() && a.isLinkLocal())) continue;
            out.add(new Found(a.bare(), i.name));
        }
        return out;
    }

    // ---- this device's own (PROTOCOL.md 1e) ----

    /** One of this device's addresses, its interface, and whether it is a temporary one (RFC 4941). */
    static final class Own {
        final String addr, iface;
        final boolean temporary;

        Own(String addr, String iface, boolean temporary) {
            this.addr = addr;
            this.iface = iface == null ? "" : iface;
            this.temporary = temporary;
        }
    }

    /**
     * The QR code's {@code host=} (PROTOCOL.md 1e): an IPv4 address on a LAN; only without one a stable global or
     * unique-local IPv6 (never a temporary one, it rotates), else the IPv6 link-local one; IPv4 link-local last. Never
     * a VPN's, loopback, or a Wi-Fi Direct group's (only the sender that joined it reaches that). Null: none.
     */
    static String qrHost(List<Own> own) {
        return host(own, true);
    }

    /**
     * As {@link #qrHost}, for a page a phone's browser opens (the report page): no link-local IPv6 host, which a
     * browser cannot be given a zone for. Null: none.
     */
    static String browserHost(List<Own> own) {
        return host(own, false);
    }

    private static String host(List<Own> own, boolean linkLocal6) {
        Address best = null;
        int bestRank = Integer.MAX_VALUE;
        for (Own o : own) {
            if (notALan(o.iface) || o.iface.startsWith("p2p") || o.iface.startsWith("lo")) continue;
            Address a = parse(o.addr);
            if (a == null || a.isUnspecified() || a.isLoopback() || a.isMulticast()) continue;
            if (a.isV6() && !a.isLinkLocal() && o.temporary) continue;
            if (a.isV6() && a.isLinkLocal() && !linkLocal6) continue;
            int rank = a.isV6() ? (a.isLinkLocal() ? 2 : 1) : (a.isLinkLocal() ? 3 : 0);
            if (rank < bestRank) {
                best = a;
                bestRank = rank;
            }
        }
        return best == null ? null : best.urlHost();
    }

    // ---- peers ----

    /** {@link #peerKey()} of a text address; a text that is no address (a Bluetooth device) as it is. */
    static String peerKey(String address) {
        if (address == null) return null;
        Address a = parse(address);
        return a == null ? address : a.peerKey();
    }

    /** The same peer for a limit or a share: the same IPv4 or link-local address, or the same IPv6 /64. */
    static boolean samePeer(String a, String b) {
        return a != null && b != null && peerKey(a).equals(peerKey(b));
    }

    static boolean samePeer(InetAddress a, InetAddress b) {
        Address x = of(a), y = of(b);
        return x != null && y != null && x.peerKey().equals(y.peerKey());
    }

    /** Whether two texts are the same address, spelling and zone left out; a name is never the same as anything. */
    static boolean sameHost(String a, String b) {
        Address x = parse(a), y = parse(b);
        return x != null && y != null && Arrays.equals(x.bytes, y.bytes);
    }

    /**
     * Whether a datagram from {@code media} is the control connection's {@code control} peer's (PROTOCOL.md 4): the same
     * family and address (an IPv4-mapped one is IPv4), a link-local one on the same interface (scope).
     */
    static boolean sameSource(InetAddress control, InetAddress media) {
        if (control == null || media == null) return false;
        // Per datagram: InetAddress.equals compares the bytes without a copy. A scope is never "any": a sender's
        // link-local address is the same one only on the interface its control connection came on (the receiver's
        // own sockets always give one; two without one are the same unscoped address).
        if (control.getClass() == media.getClass()) {
            if (!control.equals(media)) return false;
            return !(control instanceof Inet6Address) || !control.isLinkLocalAddress()
                    || ((Inet6Address) control).getScopeId() == ((Inet6Address) media).getScopeId();
        }
        // An IPv4-mapped IPv6 address against the IPv4 one (Java says them as Inet4Address already: rare)
        byte[] a = control.getAddress(), b = media.getAddress();
        if (a.length == 16 && mapped(a)) a = Arrays.copyOfRange(a, 12, 16);
        if (b.length == 16 && mapped(b)) b = Arrays.copyOfRange(b, 12, 16);
        return a.length == 4 && Arrays.equals(a, b);
    }

    // ---- sockets ----

    /** The InetAddress of a text address, its zone as the scope; null for a name (no DNS) or an unknown interface. */
    static InetAddress inet(String text) {
        Address a = parse(text);
        if (a == null) return null;
        try {
            if (!a.isV6() || a.zone.isEmpty()) return InetAddress.getByAddress(a.bytes);
            if (a.zone.matches("[0-9]+")) return Inet6Address.getByAddress(null, a.bytes, Integer.parseInt(a.zone));
            NetworkInterface nif = NetworkInterface.getByName(a.zone);
            return nif == null ? null : Inet6Address.getByAddress(null, a.bytes, nif);
        } catch (UnknownHostException | java.net.SocketException | NumberFormatException e) {
            return null;
        }
    }

    /** Where to connect: an address with its scope as it is, a name as the system resolves it (an older peer's). */
    static InetSocketAddress socketAddress(String host, int port) {
        InetAddress a = inet(host);
        return a != null ? new InetSocketAddress(a, port) : new InetSocketAddress(host, port);
    }

    /**
     * A link's host (no zone in it, PROTOCOL.md 2) as this device reaches it: a link-local IPv6 one through the
     * interface {@code peer} (the control connection's) came on. Null for a name.
     */
    static Address scoped(String host, InetAddress peer) {
        Address a = parse(host);
        if (a == null || !a.isV6() || !a.isLinkLocal()) return a;
        Address p = of(peer);
        if (p == null || !p.isV6() || !p.isLinkLocal() || p.zone.isEmpty()) return a.zoned("");
        return a.zoned(p.zone);
    }

    /** As {@link #inet(String)}, of an Address. */
    InetAddress inet() {
        return inet(toString());
    }
}
