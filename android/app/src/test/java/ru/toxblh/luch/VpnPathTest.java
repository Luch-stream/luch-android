// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * A VPN between the phone and the TV, from what Android tells of it (faked here): its routes, its own addresses, whether
 * it may be bypassed, and what the socket to the TV is on. The Pixel 10 Pro XL of 0.7.3: WireGuard always on with
 * "Block connections without VPN", 0.0.0.0/0 on tun0, the bind to Wi-Fi refused (EPERM), the TV 192.168.5.82.
 */
public class VpnPathTest {
    private static InetAddress ip(String s) throws Exception {
        return InetAddress.getByName(s);
    }

    private static VpnPath.Route route(String dst, int prefix) throws Exception {
        return new VpnPath.Route(ip(dst), prefix, false);
    }

    private static VpnPath.State vpn(Boolean bypassable, VpnPath.Route... routes) throws Exception {
        return new VpnPath.State(true, "tun0", Collections.singletonList(ip("10.66.66.2")), Arrays.asList(routes),
                bypassable);
    }

    /** WireGuard's "Exclude private IPs": AllowedIPs of every public range, none of 192.168.0.0/16 among them. */
    private static VpnPath.State excludingPrivate() throws Exception {
        return vpn(false, route("0.0.0.0", 5), route("8.0.0.0", 7), route("11.0.0.0", 8), route("12.0.0.0", 6),
                route("16.0.0.0", 4), route("32.0.0.0", 3), route("64.0.0.0", 2), route("128.0.0.0", 3),
                route("160.0.0.0", 5), route("168.0.0.0", 6), route("172.0.0.0", 12), route("172.32.0.0", 11),
                route("172.64.0.0", 10), route("172.128.0.0", 9), route("173.0.0.0", 8), route("174.0.0.0", 7),
                route("176.0.0.0", 4), route("192.0.0.0", 9), route("192.128.0.0", 11), route("192.160.0.0", 13),
                route("192.169.0.0", 16), route("192.170.0.0", 15), route("192.172.0.0", 14), route("192.176.0.0", 12),
                route("192.192.0.0", 10), route("193.0.0.0", 8), route("194.0.0.0", 7), route("196.0.0.0", 6),
                route("200.0.0.0", 5), route("208.0.0.0", 4));
    }

    @Test
    public void aFullTunnelTakesTheTv() throws Exception {
        VpnPath.State s = vpn(false, route("0.0.0.0", 0));
        assertTrue(VpnPath.takes(s, ip("192.168.5.82")));
        // the Pixel's case: the bind refused, the TV in the tunnel's routes
        assertTrue(VpnPath.inTheWay(s, true, ip("192.168.5.82")));
    }

    @Test
    public void excludingPrivateAddressesLeavesTheTvOut() throws Exception {
        VpnPath.State s = excludingPrivate();
        assertFalse(VpnPath.takes(s, ip("192.168.5.82")));
        assertTrue(VpnPath.takes(s, ip("1.1.1.1")));
        // the bind is refused all the same, but the connection goes to the Wi-Fi by the routes: a failure is not the VPN's
        assertFalse(VpnPath.inTheWay(s, true, ip("192.168.5.82")));
    }

    @Test
    public void aRefusedBindUnderRoutesThatLeaveTheTvOutMayStillBlockIt() throws Exception {
        // "Block connections without VPN" blocks the LAN even when the VPN's routes leave it out: the bind refused
        // and the TV not answering may be that, said as maybe (the TV may be off)
        assertTrue(VpnPath.mayBlock(excludingPrivate(), true, ip("192.168.5.82")));
        // a bind that worked, a VPN that takes the TV (that is inTheWay, said for sure), or none: not a maybe
        assertFalse(VpnPath.mayBlock(excludingPrivate(), false, ip("192.168.5.82")));
        assertFalse(VpnPath.mayBlock(vpn(false, route("0.0.0.0", 0)), true, ip("192.168.5.82")));
        assertFalse(VpnPath.mayBlock(VpnPath.NONE, true, ip("192.168.5.82")));
    }

    @Test
    public void theMostSpecificRouteDecides() throws Exception {
        // a route that throws the LAN out of the VPN's table (VpnService.Builder.excludeRoute, Android 13+)
        VpnPath.State s = vpn(false, route("0.0.0.0", 0), new VpnPath.Route(ip("192.168.5.0"), 24, true));
        assertFalse(VpnPath.takes(s, ip("192.168.5.82")));
        assertTrue(VpnPath.takes(s, ip("192.168.6.1")));
        // and the other way: a /24 into the tunnel under a thrown /16
        VpnPath.State t = vpn(null, new VpnPath.Route(ip("192.168.0.0"), 16, true), route("192.168.5.0", 24));
        assertTrue(VpnPath.takes(t, ip("192.168.5.82")));
    }

    @Test
    public void routesUnknownCountAsTheTunnels() throws Exception {
        // a VPN whose routes Android did not give: it is the default network, so the connection is its
        VpnPath.State s = new VpnPath.State(true, "tun0", Collections.emptyList(), null, null);
        assertTrue(VpnPath.takes(s, ip("192.168.5.82")));
    }

    @Test
    public void ipv6RoutesNeverTakeAnIpv4Tv() throws Exception {
        VpnPath.State s = vpn(null, route("::", 0));
        assertFalse(VpnPath.takes(s, ip("192.168.5.82")));
        assertTrue(VpnPath.takes(s, ip("fd00::5")));
    }

    @Test
    public void noVpnIsNeverInTheWay() throws Exception {
        assertFalse(VpnPath.takes(VpnPath.NONE, ip("192.168.5.82")));
        assertFalse(VpnPath.inTheWay(VpnPath.NONE, true, ip("192.168.5.82")));
    }

    @Test
    public void aBypassableVpnIsInTheWayOnlyWhenTheBindFailed() throws Exception {
        VpnPath.State s = vpn(true, route("0.0.0.0", 0));
        assertFalse(VpnPath.inTheWay(s, false, ip("192.168.5.82")));
        assertTrue(VpnPath.inTheWay(s, true, ip("192.168.5.82")));
        // one Android says cannot be bypassed is in the way without a bind (Android 5, which binds no socket)
        assertTrue(VpnPath.inTheWay(vpn(false, route("0.0.0.0", 0)), false, ip("192.168.5.82")));
        assertFalse(VpnPath.inTheWay(vpn(null, route("0.0.0.0", 0)), false, ip("192.168.5.82")));
    }

    @Test
    public void bypassableFromAndroidsTransportInfo() {
        // NetworkCapabilities.getTransportInfo().toString() of a VPN (VpnTransportInfo is not public API)
        assertEquals(Boolean.FALSE, VpnPath.bypassable(
                "VpnTransportInfo{type=1, sessionId=null, bypassable=false, longLivedTcpConnectionsExpensive=false}"));
        assertEquals(Boolean.TRUE, VpnPath.bypassable("VpnTransportInfo{type=1, sessionId=wg0, bypassable=true}"));
        // an older Android's, which says nothing of it
        assertNull(VpnPath.bypassable("VpnTransportInfo{type=1, sessionId=null}"));
        assertNull(VpnPath.bypassable(null));
        assertNull(VpnPath.bypassable("WifiInfo{bypassable=false}"));
    }

    @Test
    public void aSocketOnTheTunnelsAddressWentThroughIt() throws Exception {
        VpnPath.State s = vpn(false, route("0.0.0.0", 0));
        assertTrue(VpnPath.through(s, ip("10.66.66.2"), null));
        assertTrue(VpnPath.through(s, ip("192.168.5.138"), "tun0"));
        // on the Wi-Fi's address: Luch got past it, or the VPN leaves the LAN out
        assertFalse(VpnPath.through(s, ip("192.168.5.138"), "wlan0"));
        assertFalse(VpnPath.through(s, ip("192.168.5.138"), null));
        assertFalse(VpnPath.through(VpnPath.NONE, ip("10.66.66.2"), "tun0"));
        assertFalse(VpnPath.through(s, null, null));
    }

    @Test
    public void afterAShowThroughTheTunnelOnceForThatVpn() throws Exception {
        VpnPath.State s = vpn(false, route("0.0.0.0", 0));
        VpnPath.Note n = VpnPath.afterShow(s, true, Arrays.asList(40.0, 38.0, 90.0), 6.0, null);
        assertEquals(40, n.rttMs);
        assertEquals(6, n.lanMs);
        // the same VPN the next time: said once
        assertNull(VpnPath.afterShow(s, true, Arrays.asList(40.0), -1, n.key));
        // another VPN state (another tunnel address): said again
        VpnPath.State other = new VpnPath.State(true, "tun0", Collections.singletonList(ip("10.8.0.3")),
                Collections.singletonList(route("0.0.0.0", 0)), false);
        assertNotEquals(n.key, other.key());
        VpnPath.Note again = VpnPath.afterShow(other, true, new ArrayList<>(), -1, n.key);
        assertEquals(-1, again.rttMs);
        assertEquals(-1, again.lanMs);
    }

    @Test
    public void nothingAfterAShowPastTheVpn() throws Exception {
        VpnPath.State s = vpn(true, route("0.0.0.0", 0));
        assertNull(VpnPath.afterShow(s, false, Arrays.asList(5.0), -1, null));
        assertNull(VpnPath.afterShow(VpnPath.NONE, true, Arrays.asList(5.0), -1, null));
    }

    @Test
    public void theLansTimeOnlyWhenItWasMeasured() throws Exception {
        VpnPath.State s = vpn(false, route("0.0.0.0", 0));
        VpnPath.Note n = VpnPath.afterShow(s, true, Arrays.asList(30.0, 32.0), -1, null);
        assertEquals(31, n.rttMs);
        assertEquals(-1, n.lanMs);
        // a LAN time no shorter than the tunnel's says nothing of the VPN's delay
        assertEquals(-1, VpnPath.afterShow(s, true, Arrays.asList(30.0), 35, null).lanMs);
    }

    @Test
    public void medianOfTheRoundTrips() {
        assertEquals(-1, VpnPath.median(new ArrayList<>()), 0);
        assertEquals(7, VpnPath.median(Arrays.asList(9.0, 7.0, 1.0)), 0);
        assertEquals(5, VpnPath.median(Arrays.asList(4.0, 6.0)), 0);
        List<Double> zeros = Arrays.asList(0.0, 0.0, 12.0);   // no pong yet is 0: not a round trip
        assertEquals(12, VpnPath.median(zeros), 0);
    }
}
