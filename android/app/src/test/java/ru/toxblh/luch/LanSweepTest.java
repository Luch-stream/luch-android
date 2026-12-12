package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Test;

/** PROTOCOL.md 1b on the phone: which interfaces it sweeps (its own hotspot too) and in what order. */
public class LanSweepTest {
    private static LanSweep.Iface up(String name, String cidr) {
        return LanSweep.Iface.of(name, cidr, true, false, false);
    }

    private static List<String> head(List<LanSweep.Target> order, int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(n, order.size()); i++) out.add(LanSweep.text(order.get(i).ip));
        return out;
    }

    private static Map<String, Integer> gw(String iface, String ip) {
        Map<String, Integer> m = new HashMap<>();
        m.put(iface, LanSweep.ip(ip));
        return m;
    }

    @After
    public void forgetReceivers() {
        for (Luch.Receiver r : Luch.receivers()) {
            Luch.receiverGone(r.id);
            Luch.receiverGone(r.name);
            Luch.receiverGone(Luch.SWEPT + r.id);
        }
    }

    @Test
    public void thePhonesOwnHotspotIsSweptAndItsKnownClientFirst() {
        List<LanSweep.Iface> ifs = Arrays.asList(LanSweep.Iface.of("lo", "127.0.0.1/8", true, true, false),
                up("rmnet_data0", "10.112.4.9/30"), up("ap0", "192.168.229.143/24"));
        List<LanSweep.Target> o = LanSweep.order(ifs, gw("rmnet_data0", "10.112.4.10"),
                Collections.singletonList(new LanSweep.Neighbour(LanSweep.ip("192.168.229.20"), "ap0")));
        assertEquals(Arrays.asList("192.168.229.20", "192.168.229.142", "192.168.229.144", "192.168.229.141"), head(o, 4));
        for (LanSweep.Target t : o) assertEquals("ap0", t.via.name);
        assertEquals(253, o.size());
    }

    @Test
    public void aHotspotsClientAsksItsGatewayFirstOnce() {
        List<LanSweep.Target> o = LanSweep.order(Collections.singletonList(up("wlan0", "172.20.31.20/24")),
                gw("wlan0", "172.20.31.143"), Arrays.asList(new LanSweep.Neighbour(LanSweep.ip("172.20.31.88"), "wlan0"),
                        new LanSweep.Neighbour(LanSweep.ip("172.20.31.143"), "wlan0")));
        assertEquals(Arrays.asList("172.20.31.143", "172.20.31.88", "172.20.31.19", "172.20.31.21"), head(o, 4));
        assertEquals(253, o.size());
    }

    @Test
    public void vpnsCellularAndBridgesAreNeverSwept() {
        assertTrue(LanSweep.scannable(up("wlan0", "192.168.1.10/24")));
        assertTrue(LanSweep.scannable(up("swlan0", "192.168.1.10/24")));
        assertTrue(LanSweep.scannable(up("softap0", "192.168.1.10/24")));
        assertTrue(LanSweep.scannable(up("rndis0", "192.168.42.129/24")));
        assertTrue(LanSweep.scannable(up("p2p-wlan0-0", "192.168.49.1/24")));
        for (String n : new String[]{"tun0", "wg0", "ppp0", "ipsec0", "tailscale0", "rmnet_data0", "r_rmnet_data1",
                "v4-rmnet_data0", "clat4", "ccmni1", "pdp0", "seth_lte0", "wwan0", "epdg1", "dummy0", "docker0", "br-1a2b"}) {
            assertFalse(n, LanSweep.scannable(up(n, "10.0.0.2/24")));
        }
        assertFalse("point to point", LanSweep.scannable(LanSweep.Iface.of("anything", "10.0.0.2/24", true, false, true)));
        assertFalse("down", LanSweep.scannable(LanSweep.Iface.of("wlan0", "10.0.0.2/24", false, false, false)));
        assertFalse("loopback", LanSweep.scannable(LanSweep.Iface.of("lo", "127.0.0.1/8", true, true, false)));
    }

    @Test
    public void gatewaysThenNeighboursThenTheRest() {
        List<LanSweep.Target> o = LanSweep.order(Arrays.asList(up("eth0", "192.168.1.10/24"), up("wlan1", "10.42.0.1/24")),
                gw("eth0", "192.168.1.1"), Arrays.asList(new LanSweep.Neighbour(LanSweep.ip("10.42.0.55"), "wlan1"),
                        new LanSweep.Neighbour(LanSweep.ip("10.42.0.56"), "eth0")));
        assertEquals(Arrays.asList("192.168.1.1", "10.42.0.55", "192.168.1.9", "192.168.1.11"), head(o, 4));
        assertEquals(2 * 253, o.size());
    }

    @Test
    public void aGatewayOutsideTheCutGoesFirstOneOffTheSubnetOrOurOwnNot() {
        List<LanSweep.Target> o = LanSweep.order(Collections.singletonList(up("wlan0", "10.20.130.7/16")),
                gw("wlan0", "10.20.0.1"), Collections.emptyList());
        assertEquals(Arrays.asList("10.20.0.1", "10.20.130.6", "10.20.130.8"), head(o, 3));
        assertEquals(1024 - 3 + 1, o.size());
        Map<String, Integer> g = gw("eth0", "192.168.2.1");
        g.put("wlan0", LanSweep.ip("10.0.0.5"));
        o = LanSweep.order(Arrays.asList(up("eth0", "192.168.1.10/24"), up("wlan0", "10.0.0.5/24")), g,
                Collections.emptyList());
        assertEquals(Arrays.asList("192.168.1.9", "192.168.1.11"), head(o, 2));
    }

    @Test
    public void twoInterfacesOnOneSubnetNeverAskThemselves() {
        Map<String, Integer> g = gw("eth0", "192.168.1.1");
        g.put("wlan0", LanSweep.ip("192.168.1.1"));
        List<LanSweep.Target> o = LanSweep.order(Arrays.asList(up("eth0", "192.168.1.10/24"), up("wlan0", "192.168.1.11/24")),
                g, Collections.emptyList());
        assertEquals(Arrays.asList("192.168.1.1", "192.168.1.9", "192.168.1.8", "192.168.1.12"), head(o, 4));
        assertEquals(252, o.size());
    }

    @Test
    public void theKernelsNeighbourTableIsRead() {
        String arp = "IP address       HW type     Flags       HW address            Mask     Device\n"
                + "192.168.43.1     0x1         0x2         aa:bb:cc:dd:ee:01     *        wlan0\n"
                + "192.168.43.9     0x1         0x0         00:00:00:00:00:00     *        wlan0\n"
                + "192.168.229.20   0x1         0x2         aa:bb:cc:dd:ee:02     *        ap0\n";
        List<LanSweep.Neighbour> n = LanSweep.neighbours(arp);
        assertEquals(2, n.size());
        assertEquals("192.168.43.1", LanSweep.text(n.get(0).ip));
        assertEquals("ap0", n.get(1).iface);
    }

    @Test
    public void aReceiverFromAProbesWelcome() throws Exception {
        org.json.JSONObject w = new org.json.JSONObject("{\"t\":\"welcome\",\"v\":0,\"id\":\"tv-1\",\"name\":\"Car\","
                + "\"model\":\"Head unit\",\"tls_port\":47802,\"decoders\":[\"video/avc\",\"video/hevc\"],\"probe\":true}");
        Luch.Receiver r = LanSweep.receiverFrom(w, "192.168.229.20", 47800);
        assertEquals("tv-1", r.id);
        assertEquals("Car", r.name);
        assertEquals(47802, r.tlsPort);
        assertEquals("avc,hevc", r.codecs);
        assertEquals(null, LanSweep.receiverFrom(new org.json.JSONObject("{\"t\":\"welcome\",\"v\":1,\"id\":\"x\"}"),
                "192.168.1.2", 47800));
        assertEquals(null, LanSweep.receiverFrom(new org.json.JSONObject("{\"t\":\"error\"}"), "192.168.1.2", 47800));
    }

    @Test
    public void aSweptReceiverIsListedOnceWhateverFoundItFirst() {
        Luch.Receiver swept = new Luch.Receiver("tv-1", "Car", "", "192.168.229.20", 47800, "avc", 47802);
        Luch.receiverSwept(swept);
        assertEquals(1, Luch.receivers().size());
        // mDNS finds it too: the announcement replaces the sweep's entry
        Luch.receiver("Car", swept);
        assertEquals(1, Luch.receivers().size());
        // and a later sweep does not list it a second time
        Luch.receiverSwept(swept);
        assertEquals(1, Luch.receivers().size());
        Luch.receiverGone("Car");
        assertTrue(Luch.receivers().isEmpty());
    }

    /** The names that are no LAN, as luch-parity's spec/sweep.json has them (copied into the test resources). */
    @Test
    public void notALanAsTheSpec() throws Exception {
        org.json.JSONArray want = new org.json.JSONObject(ReportFilesTest.resource("/parity/not_a_lan.json"))
                .getJSONArray("not_a_lan");
        assertEquals(want.toString(), new org.json.JSONArray(Arrays.asList(LanSweep.NOT_A_LAN)).toString());
        assertTrue(Address.notALan("cni0"));
        assertTrue(Address.notALan("incusbr0"));
        assertFalse(Address.notALan("wlan0"));
    }
}

