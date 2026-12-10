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
    }
}
