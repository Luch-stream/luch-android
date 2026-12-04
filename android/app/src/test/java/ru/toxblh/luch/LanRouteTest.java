package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;

import org.junit.Test;

public class LanRouteTest {
    private static InetAddress ip(String s) throws Exception {
        return InetAddress.getByName(s);
    }

    @Test
    public void aTvOnTheWifisSubnetIsOnIt() throws Exception {
        assertTrue(LanRoute.sameSubnet(ip("192.168.1.20"), 24, ip("192.168.1.148")));
        assertTrue(LanRoute.sameSubnet(ip("10.0.0.5"), 8, ip("10.200.1.1")));
        assertTrue(LanRoute.sameSubnet(ip("172.16.5.1"), 20, ip("172.16.15.254")));
    }

    @Test
    public void anotherSubnetIsNot() throws Exception {
        assertFalse(LanRoute.sameSubnet(ip("192.168.1.20"), 24, ip("192.168.2.1")));
        // Wi-Fi Direct's group is a subnet of its own: it never goes on the Wi-Fi network
        assertFalse(LanRoute.sameSubnet(ip("192.168.1.20"), 24, ip("192.168.49.1")));
        assertFalse(LanRoute.sameSubnet(ip("172.16.5.1"), 20, ip("172.16.16.1")));
    }

    @Test
    public void ipv4AndIpv6AreNeverMixed() throws Exception {
        assertFalse(LanRoute.sameSubnet(ip("fe80::1"), 64, ip("192.168.1.1")));
        assertTrue(LanRoute.sameSubnet(ip("fe80::1"), 64, ip("fe80::abcd")));
        assertFalse(LanRoute.sameSubnet(ip("fe80::1"), 64, ip("fe81::1")));
    }
}
