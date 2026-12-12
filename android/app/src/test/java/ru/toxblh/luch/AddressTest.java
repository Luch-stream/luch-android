// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Addresses of both families (PROTOCOL.md 1e, 2) against luch-parity's spec/addresses.json, copied into the resources. */
public class AddressTest {
    private static JSONObject spec() throws Exception {
        return new JSONObject(ReportFilesTest.resource("/parity/addresses.json"));
    }

    static JSONObject linkJson(Address.Link l) throws Exception {
        if (l == null) return null;
        return new JSONObject().put("host", l.host).put("port", l.port).put("token", l.token == null ? JSONObject.NULL : l.token);
    }

    private static String same(JSONObject o) {
        return o == null ? "null" : o.opt("host") + " " + o.opt("port") + " " + o.opt("token");
    }

    static List<Address.Found> found(JSONArray a) throws Exception {
        List<Address.Found> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            out.add(new Address.Found(a.getJSONObject(i).getString("addr"), a.getJSONObject(i).getString("iface")));
        }
        return out;
    }

    @Test
    public void linksAsTheSpec() throws Exception {
        JSONArray rows = spec().getJSONArray("links");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            JSONObject got = linkJson(Address.readLink(r.getString("text"), 47800));
            Object want = r.get("want");
            if (want == JSONObject.NULL) assertNull(r.getString("id"), got);
            else assertEquals(r.getString("id"), same((JSONObject) want), same(got));
        }
    }

    @Test
    public void hostsAsTheSpec() throws Exception {
        JSONArray rows = spec().getJSONArray("hosts");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            assertEquals(r.getString("id"), r.getString("want"), Address.linkHost(r.getString("address")));
        }
    }

    @Test
    public void pickAsTheSpec() throws Exception {
        JSONArray rows = spec().getJSONArray("pick");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            Object want = r.get("want");
            assertEquals(r.getString("id"), want == JSONObject.NULL ? null : want, Address.pick(found(r.getJSONArray("found"))));
        }
    }

    @Test
    public void textOfBothFamilies() {
        assertEquals("2001:db8::20", Address.parse("2001:DB8:0:0:0:0:0:20").bare());
        assertEquals("2001:db8:0:1::", Address.parse("2001:db8:0:1:0:0:0:0").bare());
        assertEquals("2001:0:0:1::1", Address.parse("2001:0:0:1:0:0:0:1").bare());   // the longer run is ::
        assertEquals("2001:db8:0:1:1:1:1:1", Address.parse("2001:db8::1:1:1:1:1").bare());   // one zero is no ::
        assertEquals("::1", Address.parse("::1").bare());
        assertEquals("::", Address.parse("::").bare());
        assertEquals("fe80::1%wlan0", Address.parse("fe80::1%wlan0").toString());
        assertEquals("192.168.1.20", Address.parse("::ffff:192.168.1.20").toString());
        assertEquals("192.168.1.20", Address.parse("[::ffff:c0a8:114]").toString());
        assertNull(Address.parse("tv.local"));
        assertNull(Address.parse("192.168.1.256"));
        assertNull(Address.parse("192.168.01.2"));
        assertNull(Address.parse("1:2:3:4:5:6:7:8:9"));
        assertNull(Address.parse("1::2::3"));
        assertNull(Address.parse("12345::1"));
        assertNull(Address.parse("[2001:db8::20"));
        assertNull(Address.parse("AA:BB:CC:DD:EE:FF"));   // a Bluetooth device, as BleLink names a connection
        assertNull(Address.parse(""));
        assertNull(Address.parse(null));
        assertEquals("[2001:db8::20]:47800", Address.hostPort("2001:db8::20", 47800));
        assertEquals("192.168.1.20:47800", Address.hostPort("192.168.1.20", 47800));
    }

    /** As Python's ipaddress: a dotted quad only as the last 32 bits, hex digits only in ASCII. */
    @Test
    public void strictIpv6Text() {
        assertEquals("::102:304", Address.parse("::1.2.3.4").bare());
        assertEquals("1::102:304", Address.parse("1::1.2.3.4").bare());
        assertNull(Address.parse("1.2.3.4::"));
        assertNull(Address.parse("1:2.3.4.5::1"));
        assertNull(Address.parse("1:2:3:4:5:6:1.2.3.4:8"));
        assertNull(Address.parse("fe80::\u0661"));   // ARABIC-INDIC DIGIT ONE
        assertNull(Address.parse("fe80::\uff11"));   // FULLWIDTH DIGIT ONE
        assertNull(Address.parse("\u0661.2.3.4"));
    }

    /** A broken escape in a link's host is kept as Python's unquote keeps it, so the zone after it is dropped. */
    @Test
    public void aBrokenEscapeIsKept() {
        assertEquals("fe80::1", Address.readLink("luch://connect?host=fe80::1%wlan0&port=47800", 47800).host);
        assertEquals("fe80::1", Address.readLink("luch://connect?host=[fe80::1%wlan0]", 47800).host);
        assertEquals("fe80::1", Address.readLink("luch://connect?host=[fe80::1%25en0]", 47800).host);
        assertEquals("192.168.1.20", Address.readLink("luch://connect?host=192.168.1.20%2", 47800).host);
    }

    /** Limits and bans count a global IPv6 address by its /64 (PROTOCOL.md 2, 3a), the rest by the address. */
    @Test
    public void peerKeyIsTheSlash64() {
        assertEquals("2001:db8:0:1::/64", Address.peerKey("2001:db8:0:1:a:b:c:d"));
        assertEquals(Address.peerKey("2001:db8:0:1::5"), Address.peerKey("2001:db8:0:1:1c2b:3cff:fe4d:5e6f"));
        assertFalse(Address.peerKey("2001:db8:0:1::5").equals(Address.peerKey("2001:db8:0:2::5")));
        assertEquals("fd12:3456:789a:1::/64", Address.peerKey("fd12:3456:789a:1::20"));
        assertEquals("fe80::1", Address.peerKey("fe80::1%wlan0"));
        assertEquals("192.168.1.20", Address.peerKey("::ffff:192.168.1.20"));
        assertEquals("192.168.1.20", Address.peerKey("192.168.1.20"));
        assertEquals("AA:BB:CC:DD:EE:FF", Address.peerKey("AA:BB:CC:DD:EE:FF"));
        assertNull(Address.peerKey(null));
        assertTrue(Address.samePeer("2001:db8::5", "2001:db8::77"));
        assertFalse(Address.samePeer("fe80::5", "fe80::77"));
    }

    @Test
    public void sameHostLeavesTheZoneAndTheSpellingOut() {
        assertTrue(Address.sameHost("fe80::1", "fe80::1%wlan0"));
        assertTrue(Address.sameHost("[2001:db8::20]", "2001:DB8:0:0:0:0:0:20"));
        assertTrue(Address.sameHost("192.168.1.20", "::ffff:192.168.1.20"));
        assertFalse(Address.sameHost("192.168.1.20", "192.168.1.21"));
        assertFalse(Address.sameHost("tv.local", "tv.local"));   // names are not compared
    }

    /** Media only from the control connection's address, the same family; a link-local one with the same scope. */
    @Test
    public void mediaFromTheControlAddress() throws Exception {
        InetAddress v4 = InetAddress.getByName("192.168.1.20");
        InetAddress mapped = InetAddress.getByAddress(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, (byte) 192, (byte) 168, 1, 20});
        assertTrue(Address.sameSource(v4, mapped));
        assertTrue(Address.sameSource(v4, InetAddress.getByName("192.168.1.20")));
        assertFalse(Address.sameSource(v4, InetAddress.getByName("192.168.1.21")));
        byte[] ll = Address.parse("fe80::1").bytes();
        Inet6Address scope3 = Inet6Address.getByAddress(null, ll, 993), scope4 = Inet6Address.getByAddress(null, ll, 994);
        assertTrue(Address.sameSource(scope3, Inet6Address.getByAddress(null, ll, 993)));
        assertFalse(Address.sameSource(scope3, scope4));
        // a link-local address is the same only on the same interface: no scope is not any scope
        Inet6Address none = Inet6Address.getByAddress(null, ll, 0);
        assertFalse(Address.sameSource(scope3, none));
        assertFalse(Address.sameSource(none, scope3));
        assertTrue(Address.sameSource(none, Inet6Address.getByAddress(null, ll, 0)));
        assertTrue(Address.sameSource(mapped, v4));
        assertTrue(Address.sameSource(InetAddress.getByName("2001:db8::20"), InetAddress.getByName("2001:db8:0:0::20")));
        assertFalse(Address.sameSource(InetAddress.getByName("2001:db8::20"), InetAddress.getByName("2001:db8::21")));
        assertFalse(Address.sameSource(null, v4));
        // what the socket says becomes text without the JDK's long form, with the scope as the zone
        assertEquals("2001:db8::20", Address.text(InetAddress.getByName("2001:db8:0:0:0:0:0:20")));
        assertEquals("fe80::1%993", Address.text(scope3));
        assertEquals("192.168.1.20", Address.text(mapped));
    }

    @Test
    public void inetWithoutAskingDns() throws Exception {
        assertEquals("192.168.1.20", Address.inet("192.168.1.20").getHostAddress());
        InetAddress a = Address.inet("fe80::1%7");
        assertTrue(a instanceof Inet6Address);
        assertEquals(7, ((Inet6Address) a).getScopeId());
        assertEquals("2001:db8::20", Address.text(Address.inet("[2001:db8::20]")));
        assertNull(Address.inet("tv.local"));
    }

    /** A link-local address a link names (no zone in it) gets the zone of the control connection's peer. */
    @Test
    public void aLinkLocalLinkTakesTheControlConnectionsScope() throws Exception {
        Inet6Address peer = Inet6Address.getByAddress(null, Address.parse("fe80::1").bytes(), 5);
        assertEquals("fe80::2%5", Address.scoped("fe80::2", peer).toString());
        assertEquals("2001:db8::20", Address.scoped("[2001:db8::20]", peer).toString());
        assertEquals("192.168.1.20", Address.scoped("192.168.1.20", peer).toString());
        assertEquals("fe80::2", Address.scoped("fe80::2", InetAddress.getByName("192.168.1.20")).toString());
    }

    /** What NsdManager resolved, with the interface it found the service on: the pick rule, never a VPN's. */
    @Test
    public void pickOfResolved() throws Exception {
        List<InetAddress> all = Arrays.asList(InetAddress.getByName("2001:db8::20"), InetAddress.getByName("192.168.1.20"));
        assertEquals("192.168.1.20", Address.pickOf(all, "wlan0"));
        assertNull(Address.pickOf(all, "tun0"));
        assertNull(Address.pickOf(all, "wg0"));
        Inet6Address ll = Inet6Address.getByAddress(null, Address.parse("fe80::1").bytes(), 993);
        assertEquals("fe80::1%wlan0", Address.pickOf(Arrays.<InetAddress>asList(ll), "wlan0"));
        assertEquals("fe80::1%993", Address.pickOf(Arrays.<InetAddress>asList(ll), ""));   // no interface named: its scope
        assertNull(Address.pickOf(new ArrayList<InetAddress>(), "wlan0"));
    }

    /** Host headers and a person's lines name an IPv6 address in brackets. */
    @Test
    public void hostHeaders() {
        assertEquals("[2001:db8::20]:7000", AirPlayConn.hostHeader("2001:db8::20", 7000));
        assertEquals("[fe80::1]:7000", AirPlayConn.hostHeader("fe80::1%wlan0", 7000));
        assertEquals("192.168.1.20:7000", AirPlayConn.hostHeader("192.168.1.20", 7000));
    }

    /** The QR code's host (PROTOCOL.md 1e): IPv4 first, else a stable global or ULA IPv6, else link-local; no zone. */
    @Test
    public void qrHost() {
        assertEquals("192.168.1.20", Address.qrHost(Arrays.asList(
                new Address.Own("fe80::1%wlan0", "wlan0", false), new Address.Own("2001:db8::20", "wlan0", false),
                new Address.Own("192.168.1.20", "wlan0", false))));
        assertEquals("[2001:db8::20]", Address.qrHost(Arrays.asList(
                new Address.Own("fe80::1%wlan0", "wlan0", false), new Address.Own("2001:db8::a:b:c:d", "wlan0", true),
                new Address.Own("2001:db8::20", "wlan0", false))));
        assertEquals("[fd12:3456:789a::20]", Address.qrHost(Arrays.asList(
                new Address.Own("fe80::1%eth0", "eth0", false), new Address.Own("fd12:3456:789a::20", "eth0", false))));
        // only a temporary one: the link-local address, which stays
        assertEquals("[fe80::1]", Address.qrHost(Arrays.asList(
                new Address.Own("2001:db8::a:b:c:d", "wlan0", true), new Address.Own("fe80::1%wlan0", "wlan0", false))));
        // a VPN's, a Wi-Fi Direct group's, loopback: never
        assertNull(Address.qrHost(Arrays.asList(new Address.Own("10.8.0.5", "tun0", false),
                new Address.Own("192.168.49.1", "p2p-wlan0-0", false), new Address.Own("127.0.0.1", "lo", false),
                new Address.Own("::1", "lo", false))));
        assertEquals("169.254.3.4", Address.qrHost(Arrays.asList(new Address.Own("169.254.3.4", "eth0", false))));
        // a page a phone's browser opens (the report page): never a link-local IPv6 host, which needs a zone there
        List<Address.Own> llOnly = Arrays.asList(new Address.Own("fe80::1%wlan0", "wlan0", false));
        assertEquals("[fe80::1]", Address.qrHost(llOnly));
        assertNull(Address.browserHost(llOnly));
        assertEquals("[2001:db8::20]", Address.browserHost(Arrays.asList(new Address.Own("fe80::1%wlan0", "wlan0", false),
                new Address.Own("2001:db8::20", "wlan0", false))));
    }

    static List<Address.Net> own(JSONArray a) throws Exception {
        List<Address.Net> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            out.add(Address.Net.of(a.getJSONObject(i).getString("addr"), a.getJSONObject(i).getString("iface")));
        }
        return out;
    }

    static List<Address.Iface> ifaces(JSONArray a) throws Exception {
        List<Address.Iface> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            List<String> addrs = new ArrayList<>();
            for (int k = 0; k < o.getJSONArray("addrs").length(); k++) addrs.add(o.getJSONArray("addrs").getString(k));
            out.add(new Address.Iface(o.getString("name"), addrs, o.getBoolean("up"), o.getBoolean("loopback"),
                    o.getBoolean("default_route")));
        }
        return out;
    }

    static JSONArray json(List<Address.Found> found) throws Exception {
        JSONArray out = new JSONArray();
        for (Address.Found f : found) out.put(new JSONObject().put("iface", f.iface).put("addr", f.addr));
        return out;
    }

    @Test
    public void orderAsTheSpec() throws Exception {
        JSONArray rows = spec().getJSONArray("order");
        assertTrue(rows.length() >= 13);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            List<String> got = Address.order(found(r.getJSONArray("found")), own(r.getJSONArray("own")));
            assertEquals(r.getString("id"), r.getJSONArray("want").toString(), new JSONArray(got).toString());
            // pick is order with no own addresses, its first
            if (r.getJSONArray("own").length() == 0) {
                assertEquals(r.getString("id"), got.isEmpty() ? null : got.get(0), Address.pick(found(r.getJSONArray("found"))));
            }
        }
    }

    @Test
    public void announceAsTheSpec() throws Exception {
        JSONArray rows = spec().getJSONArray("announce");
        assertTrue(rows.length() >= 11);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            String only = r.isNull("only") ? null : r.optString("only", null);
            List<Address.Found> got = Address.announce(ifaces(r.getJSONArray("ifaces")), r.getString("listens"), only);
            assertEquals(r.getString("id"), r.getJSONArray("want").toString(), json(got).toString());
        }
    }

    /** The field report: a receiver's Docker bridge address and its IPv6 one after the Wi-Fi's IPv4 one, never first. */
    @Test
    public void dockerBridgeNeverFirst() {
        List<Address.Found> found = Arrays.asList(new Address.Found("fe80::42:acff:fe11:1", "wlan0"),
                new Address.Found("172.17.0.1", "wlan0"), new Address.Found("2001:db8::26", "wlan0"),
                new Address.Found("192.168.1.26", "wlan0"));
        // the sender has Docker too: 172.17.0.1 is its own bridge's, left out
        List<Address.Net> own = Arrays.asList(Address.Net.of("192.168.1.10/24", "wlan0"),
                Address.Net.of("172.17.0.1/16", "docker0"));
        assertEquals(Arrays.asList("192.168.1.26", "2001:db8::26", "fe80::42:acff:fe11:1%wlan0"), Address.order(found, own));
        // without Docker here, 172.17.0.1 is only another IPv4, after the one on our subnet
        assertEquals(Arrays.asList("192.168.1.26", "172.17.0.1", "2001:db8::26", "fe80::42:acff:fe11:1%wlan0"),
                Address.order(found, Arrays.asList(Address.Net.of("192.168.1.10/24", "wlan0"))));
        // heard on a bridge itself: nothing from there
        assertTrue(Address.order(Arrays.asList(new Address.Found("172.18.0.2", "br-3f2a9c"),
                new Address.Found("fe80::1", "veth12ab34")), own).isEmpty());
    }

    /** The most specific subnet decides: a /24 of the Wi-Fi inside a wider bridge's /8 is the Wi-Fi's. */
    @Test
    public void mostSpecificSubnetDecides() {
        List<Address.Net> own = Arrays.asList(Address.Net.of("10.0.0.1/8", "docker0"), Address.Net.of("10.1.2.5/24", "eth0"));
        assertEquals(Arrays.asList("10.1.2.9"), Address.order(Arrays.asList(new Address.Found("10.1.2.9", "eth0")), own));
        assertTrue(Address.order(Arrays.asList(new Address.Found("10.9.9.9", "eth0")), own).isEmpty());
        assertTrue(Address.Net.of("192.168.1.0/23", "x").holds(Address.parse("192.168.0.200")));
        assertFalse(Address.Net.of("192.168.2.0/23", "x").holds(Address.parse("192.168.1.200")));
        assertNull(Address.Net.of("192.168.1.1/33", "x"));
    }

    /** An IPv4-only receiver announces no IPv6 address, and nothing on its bridges. */
    @Test
    public void announceOnlyWhatItListensOn() {
        List<Address.Iface> ifaces = Arrays.asList(
                new Address.Iface("lo", Arrays.asList("127.0.0.1/8", "::1/128"), true, true, false),
                new Address.Iface("docker0", Arrays.asList("172.17.0.1/16", "fe80::42:1/64"), true, false, false),
                new Address.Iface("wlan0", Arrays.asList("192.168.1.26/24", "fe80::1/64"), true, false, true));
        List<Address.Found> got = Address.announce(ifaces, "ipv4", null);
        assertEquals(1, got.size());
        assertEquals("192.168.1.26", got.get(0).addr);
        assertEquals("wlan0", got.get(0).iface);
        // a chosen interface that is gone is as if none was chosen
        assertEquals(2, Address.announce(ifaces, "both", "eth9").size());
    }
}
