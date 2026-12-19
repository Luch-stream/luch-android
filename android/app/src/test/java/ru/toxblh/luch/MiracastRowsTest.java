// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Miracast's two ways as the phone lists and picks them: MS-MICE sinks ({@code _display._tcp}) and Wi-Fi Direct
 * screens as OtherTvs, merged into the TV of their address or name; the screen's ranking (Luch, Cast, Miracast on the
 * network, then over Wi-Fi Direct, AirPlay, browser, DLNA); each way's sink; the failure words with the step codes.
 */
public class MiracastRowsTest {
    @After
    public void noRadio() {
        ScreenSinks.radios = null;
    }

    private static Map<String, String> txt(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static OtherTv mice(String name, String address) {
        return OtherTv.mice(txt("container_id", "{5F1C2E3D-0000-1000-8000-" + Math.abs(name.hashCode()) + "}"), name,
                address, 7250);
    }

    private static OtherTv direct(String name, String mac) {
        return OtherTv.direct(new Wfd.Peer(mac, name, 1, Wfd.CATEGORY_DISPLAY, "Samsung"));
    }

    private static OtherTv cast(String name, String address) {
        return OtherTv.cast(txt("id", "c" + Math.abs(name.hashCode()), "fn", name), name, address, 8009);
    }

    private static OtherTv airplay(String name, String address) {
        // an AirPlay 2 TV that mirrors (bits 0, 7, 38 for HomeKit)
        return OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:" + (10 + Math.abs(name.hashCode()) % 80),
                "features", "0x81,0x40"), name, address, 7000);
    }

    private static OtherTv dlna(String name, String address) {
        String desc = "<root><device><friendlyName>" + name + "</friendlyName><UDN>uuid:" + Math.abs(name.hashCode())
                + address + "</UDN><serviceList><service><serviceType>urn:schemas-upnp-org:service:AVTransport:1"
                + "</serviceType><controlURL>/avt</controlURL></service></serviceList></device></root>";
        return OtherTv.dlna("http://" + address + ":1400/desc.xml", desc);
    }

    private static List<String> ways(OtherTvs.Row r) {
        List<String> out = new ArrayList<>();
        for (OtherTv t : r.ways) out.add(t.way);
        return out;
    }

    @Test
    public void aMiceSinkIsKnownByItsContainerIdAsLuchdKnowsIt() {
        // luchd's wfd::mice a_sink_is_known_by_its_container_id, the prefix the phone's "mice:"
        OtherTv t = OtherTv.mice(txt("container_id", "{5F1C2E3D-0000-1000-8000-0123456789AB}"), "Living room TV",
                "192.168.1.40", 7250);
        assertEquals("mice:5f1c2e3d-0000-1000-8000-0123456789ab", t.id);
        assertEquals(OtherTv.MICE, t.way);
        assertEquals(7250, t.port);
        assertEquals("mice:Office PC@192.168.1.41", OtherTv.mice(txt(), "Office PC", "192.168.1.41", 0).id);
        assertEquals(OtherTv.MICE_PORT, OtherTv.mice(txt(), "Office PC", "192.168.1.41", 0).port);
        assertNull(OtherTv.mice(txt(), "Nowhere", "", 7250));
        assertEquals(Collections.singletonList("mirror"), t.can());
        assertTrue(OtherTvs.isOther(t.id));
        assertEquals("mice", Ways.of("miracast", t.id, null));
    }

    @Test
    public void aWifiDirectScreenIsARowWithoutAnAddress() {
        OtherTv t = direct("[TV] Samsung Q60", "AA:BB:CC:DD:EE:01");
        assertEquals("miracast:aa:bb:cc:dd:ee:01", t.id);
        assertEquals("", t.address);
        assertEquals("AA:BB:CC:DD:EE:01", t.p2pAddress);
        assertTrue(OtherTvs.isOther(t.id));
        // no radio (plain Java): no screen that way
        assertEquals(Collections.emptyList(), t.can());
        ScreenSinks.radios = mac -> new MiracastDirectTest.Radio();
        assertEquals(Collections.singletonList("mirror"), t.can());
        // a source, a printer, a nameless peer: no row
        assertNull(OtherTv.direct(new Wfd.Peer("AA:BB:CC:DD:EE:02", "Pixel 9", Wfd.SOURCE, null, "")));
        assertNull(OtherTv.direct(new Wfd.Peer("AA:BB:CC:DD:EE:03", "HP OfficeJet", Wfd.NO_IE, null, "HP")));
        assertNull(OtherTv.direct(new Wfd.Peer("AA:BB:CC:DD:EE:04", " ", 1, null, "")));
        // two screens without addresses stay two rows
        List<OtherTvs.Row> rows = OtherTvs.rows(Arrays.asList(t, direct("Bedroom", "AA:BB:CC:DD:EE:05")),
                Collections.<Luch.Receiver>emptyList());
        assertEquals(2, rows.size());
        assertEquals("", rows.get(0).receiver.address);
    }

    @Test
    public void miracastJoinsTheTvOfItsAddressOrItsName() {
        ScreenSinks.radios = mac -> new MiracastDirectTest.Radio();
        List<OtherTv> found = Arrays.asList(
                dlna("Samsung Q60", "192.168.1.50"),
                direct("Samsung Q60", "AA:BB:CC:DD:EE:01"),        // the same TV over Wi-Fi Direct, by its name
                cast("Living room", "192.168.1.60"),
                mice("Living room", "192.168.1.60"),               // the same TV's MICE at its address
                mice("Office PC", "192.168.1.70"),                 // a sink of its own
                dlna("Twin", "192.168.1.80"), dlna("Twin", "192.168.1.81"),
                direct("Twin", "AA:BB:CC:DD:EE:09"),               // two TVs of that name: it stays alone
                direct("Luch TV", "AA:BB:CC:DD:EE:0A"));           // a Luch receiver's name: Luch shows the screen
        List<Luch.Receiver> luch = Collections.singletonList(
                new Luch.Receiver("luch-1", "Luch TV", "TV", "192.168.1.90", 47800, ""));
        List<OtherTvs.Row> rows = OtherTvs.rows(found, luch);
        assertEquals(6, rows.size());
        assertEquals(Arrays.asList("dlna", "miracast"), ways(rows.get(0)));
        assertEquals("Samsung Q60", rows.get(0).receiver.name);
        assertEquals("192.168.1.50", rows.get(0).receiver.address);
        assertEquals(Arrays.asList("cast", "mice"), ways(rows.get(1)));
        assertEquals(Collections.singletonList("mice"), ways(rows.get(2)));
        assertEquals("Office PC", rows.get(2).receiver.name);
        assertEquals(Collections.singletonList("miracast"), ways(rows.get(5)));
        // the screen: DLNA before the unproven Wi-Fi Direct, which is picked by hand; Cast before MICE
        assertEquals("dlna", ScreenSinks.pick(rows.get(0).ways, null).way);
        assertEquals("miracast", ScreenSinks.pick(rows.get(0).ways, "miracast").way);
        assertEquals("cast", ScreenSinks.pick(rows.get(1).ways, null).way);
        assertEquals("mice", ScreenSinks.pick(rows.get(1).ways, "mice").way);
        assertEquals("mice", ScreenSinks.pick(rows.get(2).ways, null).way);
    }

    @Test
    public void theScreensRankingIsLuchCastMiceAirPlayBrowserDlnaWifiDirect() {
        List<String> keys = new ArrayList<>(Arrays.asList("dlna", "browser", "airplay", "miracast", "mice", "cast", "luch"));
        Collections.sort(keys, (a, b) -> Ways.screenRank(a) - Ways.screenRank(b));
        assertEquals(Arrays.asList("luch", "cast", "mice", "airplay", "browser", "dlna", "miracast"), keys);
        // the lists' order stays luch-parity's
        assertEquals(Arrays.asList("luch", "cast", "miracast", "mice", "airplay", "browser", "dlna"), Ways.ALL);
        ScreenSinks.radios = mac -> new MiracastDirectTest.Radio();
        // one TV with every way but Cast: MICE, then Wi-Fi Direct, before AirPlay and DLNA
        List<OtherTv> all = new ArrayList<>(Arrays.asList(dlna("Den", "192.168.1.20"), airplay("Den", "192.168.1.20"),
                mice("Den", "192.168.1.20"), direct("Den", "AA:BB:CC:DD:EE:20")));
        List<OtherTvs.Row> rows = OtherTvs.rows(all, Collections.<Luch.Receiver>emptyList());
        assertEquals(1, rows.size());
        // the row is named by a way that plays files; Miracast last
        assertEquals(Arrays.asList("dlna", "airplay", "mice", "miracast"), ways(rows.get(0)));
        assertEquals("mice", ScreenSinks.pick(rows.get(0).ways, null).way);
        List<Ways.Way> w = rows.get(0).asWays();
        assertEquals("mice", Ways.forShow(w, null, "mirror").key);
        assertEquals("miracast", Ways.forShow(w, "miracast", "mirror").key);
        // files never go by Miracast
        assertEquals("dlna", Ways.forShow(w, null, "media").key);
        // without MICE: AirPlay (Wi-Fi Direct only by hand); without either: AirPlay, then DLNA
        all.remove(2);
        assertEquals("airplay", ScreenSinks.pick(OtherTvs.rows(all, Collections.<Luch.Receiver>emptyList()).get(0).ways, null).way);
        all.remove(2);
        assertEquals("airplay", ScreenSinks.pick(OtherTvs.rows(all, Collections.<Luch.Receiver>emptyList()).get(0).ways, null).way);
        all.remove(1);
        assertEquals("dlna", ScreenSinks.pick(OtherTvs.rows(all, Collections.<Luch.Receiver>emptyList()).get(0).ways, null).way);
    }

    @Test
    public void eachMiracastWayMakesItsSink() {
        OtherTv m = mice("Office PC", "127.0.0.1");
        assertTrue(ScreenSinks.make(m, null) instanceof MiceScreen);
        OtherTv d = direct("Samsung Q60", "AA:BB:CC:DD:EE:01");
        assertNull("no radio, no sink", ScreenSinks.make(d, null));
        String[] asked = new String[1];
        ScreenSinks.radios = mac -> {
            asked[0] = mac;
            return new MiracastDirectTest.Radio();
        };
        assertTrue(ScreenSinks.make(d, null) instanceof MiracastDirect);
        assertEquals("AA:BB:CC:DD:EE:01", asked[0]);
    }

    @Test
    public void aWifiDirectFailureIsSaidWithItsStepCodes() throws Exception {
        MiracastDirectTest.Radio radio = new MiracastDirectTest.Radio();
        radio.groupAnswers = new String[] {DirectWays.TIMEOUT, DirectWays.BUSY, DirectWays.FAILED};
        MiracastDirect d = new MiracastDirect(new MiracastDirect.Air(radio, "Living room TV", 0), MiracastMiceTest.quick());
        String why = null;
        try {
            new FakeCapture(d).open(true);
        } catch (java.io.IOException e) {
            why = ScreenCapture.words(e);
        }
        assertEquals(MiracastWords.NO_GROUP, MiracastWords.kind(why));
        assertEquals("Wi-Fi Direct: vendor_ie:denied wfd_info:hidden find:ok tv_go:timeout we_go:busy auto:failed",
                MiracastWords.codes(d.report()));
        assertEquals("", MiracastWords.codes(""));
        // the phone's own group up, or no permission: said before any step
        assertEquals(MiracastWords.BUSY, MiracastWords.kind("Wi-Fi Direct: busy"));
        assertEquals(MiracastWords.CANNOT, MiracastWords.kind("Wi-Fi Direct: no_permission"));
        assertEquals("no_permission", MiracastWords.detail("Wi-Fi Direct: no_permission"));
        assertEquals(MiracastWords.REFUSED, MiracastWords.kind("Office PC " + MiracastMice.REFUSED));
        assertEquals(MiracastWords.UNREACHABLE, MiracastWords.kind("Office PC " + MiracastMice.UNREACHABLE + " (x)"));
        assertEquals(MiracastWords.NO_SESSION, MiracastWords.kind("the sink sent no PLAY (M7)"));
    }
}
