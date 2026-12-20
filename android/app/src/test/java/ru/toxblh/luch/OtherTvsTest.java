// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** What discovery's announcements make (as luchd reads them), and how the TVs are listed: one row per TV. */
public class OtherTvsTest {
    private static Map<String, String> txt(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static final String DESCRIPTION = "<?xml version=\"1.0\"?><root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
            + "<device><friendlyName>Living room TV</friendlyName><manufacturer>Parity</manufacturer>"
            + "<modelName>Renderer &amp; more</modelName><UDN>uuid:abc-1</UDN><serviceList>"
            + "<service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType><controlURL>/cm</controlURL></service>"
            + "<service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/upnp/avt</controlURL></service>"
            + "<service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>rc/control</controlURL></service>"
            + "</serviceList></device></root>";

    @Test
    public void aCastDeviceIsNamedByItsTxt() {
        OtherTv t = OtherTv.cast(txt("id", "0123abcd", "fn", "Living room TV", "md", "Chromecast"), "Chromecast-0123",
                "192.168.1.40", 8009);
        assertEquals("cast:0123abcd", t.id);
        assertEquals("Living room TV", t.name);
        assertEquals("Chromecast", t.model);
        assertEquals(8009, t.port);
        assertTrue(t.can().contains("media"));
        assertTrue(t.can().contains("photo"));
        assertNull(OtherTv.cast(txt("fn", "No id"), "x", "192.168.1.40", 8009));
    }

    @Test
    public void anAirPlayTvPlaysByLinkOnlyWithVideoBitAndNoSpeakers() {
        OtherTv tv = OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:22", "features", "0x527FFFF7,0x1E", "model", "AppleTV3,2"),
                "Living room TV", "192.168.1.41", 7000);
        assertEquals("airplay:aa:bb:cc:00:11:22", tv.id);
        // an Apple TV 3: videos by /play, and its screen the old way with FairPlay (bits 7 and 14)
        assertEquals(Arrays.asList("mirror", "media"), tv.can());
        assertFalse(tv.homekit());
        // a speaker (sound only, no bit 0) is not listed: the phone sends it nothing
        assertNull(OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:23", "features", "0x200,0x0"), "Kitchen", "192.168.1.42", 7000));
        OtherTv apple = OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:24", "features", "0x4A7FCFD5,0x38174FDE"),
                "Apple TV", "192.168.1.43", 7000);
        assertTrue(apple.homekit());
    }

    @Test
    public void featuresAreTwoWordsLowFirst() {
        assertEquals(0x38174FDE4A7FCFD5L, OtherTv.features("0x4A7FCFD5,0x38174FDE"));
        assertEquals(0x527FFFF7L, OtherTv.features("0x527FFFF7"));
        assertEquals(0, OtherTv.features("junk"));
    }

    @Test
    public void aDescriptionGivesAbsoluteControlUrls() {
        OtherTv t = OtherTv.dlna("http://192.168.1.40:9197/dmr/desc.xml", DESCRIPTION);
        assertNotNull(t);
        assertEquals("dlna:abc-1", t.id);
        assertEquals("Living room TV", t.name);
        assertEquals("Parity Renderer & more", t.model);
        assertEquals("192.168.1.40", t.address);
        assertEquals(9197, t.port);
        assertEquals("http://192.168.1.40:9197/upnp/avt", t.avTransport);
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", t.avType);
        assertEquals("http://192.168.1.40:9197/dmr/rc/control", t.rendering);
        // URLBase wins over the location
        OtherTv b = OtherTv.dlna("http://192.168.1.40:9197/d.xml",
                DESCRIPTION.replace("<device>", "<URLBase>http://192.168.1.40:8080/</URLBase><device>"));
        assertEquals("http://192.168.1.40:8080/upnp/avt", b.avTransport);
        // no AVTransport: not a renderer the phone drives
        assertNull(OtherTv.dlna("http://192.168.1.40/d.xml", DESCRIPTION.replace("AVTransport", "Other")));
    }

    @Test
    public void oneRowPerTvBestWayFirstLuchHidesTheRest() {
        OtherTv cast = OtherTv.cast(txt("id", "c1", "fn", "Living room TV"), "x", "192.168.1.40", 8009);
        OtherTv dlna = OtherTv.dlna("http://192.168.1.40:9197/d.xml", DESCRIPTION);
        OtherTv air = OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:22", "features", "0x527FFFF7,0x1E"),
                "Living room TV", "192.168.1.40", 7000);
        OtherTv bedroom = OtherTv.dlna("http://192.168.1.50:9197/d.xml", DESCRIPTION.replace("abc-1", "abc-2"));
        List<OtherTvs.Row> rows = OtherTvs.rows(Arrays.asList(air, dlna, bedroom, cast), Collections.emptyList());
        assertEquals(2, rows.size());
        OtherTvs.Row living = rows.get(0);
        assertEquals(Arrays.asList("cast", "dlna", "airplay"), Arrays.asList(living.ways.get(0).way, living.ways.get(1).way,
                living.ways.get(2).way));
        // named after its best way, known by the way found first (which stays as better ways turn up)
        assertEquals("airplay:aa:bb:cc:00:11:22", living.receiver.id);
        assertEquals("Living room TV", living.receiver.name);
        assertEquals(8009, living.receiver.port);
        assertEquals("cast", living.way(null).way);
        assertEquals("dlna", living.way("dlna").way);
        assertEquals("cast", living.way("miracast").way);
        assertEquals("cast", living.levels().way);
        assertEquals("dlna", rows.get(1).levels().way);
        // a TV that runs Luch is listed as Luch alone
        Luch.Receiver luch = new Luch.Receiver("r1", "Living room TV", "", "192.168.1.40", Luch.PORT, "");
        List<OtherTvs.Row> withLuch = OtherTvs.rows(Arrays.asList(cast, dlna, bedroom), Collections.singletonList(luch));
        assertEquals(1, withLuch.size());
        assertEquals("dlna:abc-2", withLuch.get(0).receiver.id);
    }

    /**
     * A TV that runs Luch keeps its other ways (luch-parity spec/ways.json): the row stays Luch's, and its AirPlay,
     * Cast and DLNA found at the same address are its ways beside Luch, best first, each once.
     */
    @Test
    public void aLuchReceiversTvKeepsItsOtherWays() {
        OtherTv cast = OtherTv.cast(txt("id", "c1", "fn", "Living room TV"), "x", "192.168.1.40", 8009);
        OtherTv dlna = OtherTv.dlna("http://192.168.1.40:9197/d.xml", DESCRIPTION);
        OtherTv air = OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:22", "features", "0x527FFFF7,0x1E"),
                "Living room TV", "192.168.1.40", 7000);
        OtherTv air6 = OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:22", "features", "0x527FFFF7,0x1E"),
                "Living room TV", "fe80::1", 7000);
        OtherTv bedroom = OtherTv.dlna("http://192.168.1.50:9197/d.xml", DESCRIPTION.replace("abc-1", "abc-2"));
        Luch.Receiver luch = new Luch.Receiver("r1", "Living room TV", "", "192.168.1.40", Luch.PORT, "");
        List<OtherTv> found = Arrays.asList(air, air6, dlna, bedroom, cast);
        List<OtherTv> beside = OtherTvs.beside(luch, found);
        assertEquals(3, beside.size());
        assertEquals(Arrays.asList("cast", "dlna", "airplay"),
                Arrays.asList(beside.get(0).way, beside.get(1).way, beside.get(2).way));
        // still one row for the TV: Luch's (the others' list has the bedroom alone)
        assertEquals(1, OtherTvs.rows(found, Collections.singletonList(luch)).size());
        // the ways as the TV's "ways" list shows them: Luch first, then the others; Luch is the automatic one
        List<Ways.Way> ways = Ways.ofLuch(luch, beside);
        assertEquals(Arrays.asList("luch", "cast", "dlna", "airplay"),
                Arrays.asList(ways.get(0).key, ways.get(1).key, ways.get(2).key, ways.get(3).key));
        assertEquals("r1", ways.get(0).id);
        assertEquals("airplay:aa:bb:cc:00:11:22", ways.get(3).id);
        assertEquals("luch", Ways.chosen(ways, null).key);
        assertEquals("airplay", Ways.chosen(ways, "airplay").key);
        // a receiver with nothing else at its address has Luch alone
        Luch.Receiver alone = new Luch.Receiver("r2", "Kitchen TV", "", "192.168.1.60", Luch.PORT, "");
        assertTrue(OtherTvs.beside(alone, found).isEmpty());
        assertEquals(1, Ways.ofLuch(alone, OtherTvs.beside(alone, found)).size());
        // the AirPlay seen on IPv6 too is kept by its IPv4 sighting: nothing beside a receiver at that IPv6 address
        Luch.Receiver six = new Luch.Receiver("r6", "Living room TV", "", "fe80::1%wlan0", Luch.PORT, "");
        assertTrue(OtherTvs.beside(six, found).isEmpty());
        // a TV on IPv6 alone, its address compared as an address (the zone left out)
        OtherTv cast6 = OtherTv.cast(txt("id", "c6", "fn", "Study TV"), "x", "FE80::0:2", 8009);
        Luch.Receiver study = new Luch.Receiver("r7", "Study TV", "", "fe80::2%wlan0", Luch.PORT, "");
        assertEquals("cast", OtherTvs.beside(study, Collections.singletonList(cast6)).get(0).way);
    }

    /**
     * The way a show takes to a TV (CastService): on a Luch receiver, Luch unless a way beside it was picked and does
     * the show (an old-way AirPlay plays videos, shows no photos); on a TV without Luch, the pick when it does it.
     */
    @Test
    public void aShowGoesByThePickBesideLuchWhenThePickDoesIt() {
        OtherTv air = OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:22", "features", "0x527FFFF7,0x1E"),
                "Living room TV", "192.168.1.40", 7000);
        OtherTv dlna = OtherTv.dlna("http://192.168.1.40:9197/d.xml", DESCRIPTION);
        Luch.Receiver luch = new Luch.Receiver("r1", "Living room TV", "", "192.168.1.40", Luch.PORT, "");
        List<OtherTv> beside = OtherTvs.beside(luch, Arrays.asList(air, dlna));
        assertNull(OtherTvs.forShow(luch, beside, null, "media"));
        assertNull(OtherTvs.forShow(luch, beside, "luch", "media"));
        assertEquals("airplay", OtherTvs.forShow(luch, beside, "airplay", "media").way);
        assertNull(OtherTvs.forShow(luch, beside, "airplay", "photo"));
        assertEquals("dlna", OtherTvs.forShow(luch, beside, "dlna", "photo").way);
        assertNull(OtherTvs.forShow(luch, beside, "airplay", "apps"));
        assertNull(OtherTvs.forShow(luch, Collections.<OtherTv>emptyList(), "airplay", "media"));
        // a TV without Luch, known by its AirPlay's id
        Luch.Receiver tv = air.receiver();
        List<OtherTv> ways = OtherTvs.rows(Arrays.asList(air, dlna), Collections.<Luch.Receiver>emptyList()).get(0).ways;
        assertEquals("dlna", OtherTvs.forShow(tv, ways, null, "media").way);
        assertEquals("airplay", OtherTvs.forShow(tv, ways, "airplay", "media").way);
        assertEquals("dlna", OtherTvs.forShow(tv, ways, "airplay", "photo").way);
        assertNull(OtherTvs.forShow(tv, Collections.<OtherTv>emptyList(), "airplay", "media"));
    }

    /** An IPv6 address is compared as an address: a Luch receiver at its link-local one with a zone hides the TV. */
    @Test
    public void aLuchReceiverOverIpv6HidesTheTv() {
        OtherTv cast = OtherTv.cast(txt("id", "c6", "fn", "Living room TV"), "x", "fe80::1c2b:3cff:fe4d:5e6f", 8009);
        Luch.Receiver luch = new Luch.Receiver("r6", "Living room TV", "", "fe80::1c2b:3cff:fe4d:5e6f%wlan0", Luch.PORT, "");
        assertTrue(OtherTvs.rows(Collections.singletonList(cast), Collections.singletonList(luch)).isEmpty());
        assertEquals(1, OtherTvs.rows(Collections.singletonList(cast), Collections.<Luch.Receiver>emptyList()).size());
    }

    /** A Cast device without a screen ("ca" bit 0 off: a speaker, a speaker group) is no TV, as luchd reads it. */
    @Test
    public void castSpeakersAndGroupsAreNotListed() {
        assertNull(OtherTv.cast(txt("id", "g1", "fn", "Kitchen speakers", "ca", "2052"), "x", "192.168.1.41", 32187));
        assertNotNull(OtherTv.cast(txt("id", "c1", "fn", "Living room TV", "ca", "201221"), "x", "192.168.1.40", 8009));
        assertNotNull(OtherTv.cast(txt("id", "c2", "fn", "Old TV"), "x", "192.168.1.42", 8009));
    }

    /** A find is listed only once it settled: the TV's Luch receiver, which hides it, has the time to turn up. */
    @Test
    public void aFindIsListedOnceItSettled() throws Exception {
        OtherTvs.goneAll("");
        OtherTv cast = OtherTv.cast(txt("id", "c9", "fn", "Living room TV"), "x", "192.168.1.49", 8009);
        OtherTvs.found("test:c9", cast);
        assertTrue(OtherTvs.rows(Collections.emptyList()).isEmpty());
        Thread.sleep(OtherTvs.SETTLE_MS + 100);
        assertEquals(1, OtherTvs.rows(Collections.emptyList()).size());
        OtherTvs.goneAll("test:");
        assertTrue(OtherTvs.rows(Collections.emptyList()).isEmpty());
    }

    /** A sink announced again under another name and port (restarted) is reached at the latest; the old one is gone. */
    @Test
    public void aTvAnnouncedAgainIsReachedAtItsLatestPort() {
        java.util.Map<String, String> t = txt("container_id", "{3f2504e0-4f89-11d3-9a0c-0305e82c3301}");
        OtherTv before = OtherTv.mice(t, "Fake Miracast C", "192.168.5.84", 40291);
        OtherTv after = OtherTv.mice(t, "Fake Miracast F", "192.168.5.84", 37329);
        List<OtherTvs.Row> rows = OtherTvs.rows(java.util.Arrays.asList(before, after),
                Collections.<Luch.Receiver>emptyList());
        assertEquals(1, rows.size());
        assertEquals(37329, rows.get(0).ways.get(0).port);
    }

    /** A Miracast sink's MS-MICE port is never connected to just to ask: a connection there starts its session. */
    @Test
    public void aMiracastSinkIsNotAskedOverItsSessionPort() throws Exception {
        java.net.ServerSocket port = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress());
        port.setSoTimeout(300);
        OtherTv sink = OtherTv.mice(txt("container_id", "{3f2504e0-4f89-11d3-9a0c-0305e82c3301}"), "Fake Miracast",
                "127.0.0.1", port.getLocalPort());
        assertTrue(OtherTvs.TCP_ANSWERS.answers(sink));
        try {
            port.accept().close();
            fail("the sink was connected to");
        } catch (java.net.SocketTimeoutException none) {
            // nothing came
        }
        port.close();
    }

    /**
     * A Cast TV gone without a goodbye (Android reports no loss until long after, if ever) leaves once it no longer
     * answers on its port, as luchd keeps and drops one Avahi lost: two asks in a row, a DLNA renderer's two searches.
     */
    @Test
    public void anMdnsTvThatAnswersNoMoreAgesOut() throws Exception {
        java.net.ServerSocket port = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress());
        OtherTv cast = OtherTv.cast(txt("id", "c8", "fn", "Bedroom TV"), "x", "127.0.0.1", port.getLocalPort());
        String key = "mdns:_googlecast._tcp:age-test";
        OtherTvs.found(key, cast);
        OtherTvs.answersRound("mdns:", OtherTvs.TCP_ANSWERS);
        OtherTvs.answersRound("mdns:", OtherTvs.TCP_ANSWERS);
        assertTrue("it answers: kept", OtherTvs.keys().contains(key));
        port.close();
        OtherTvs.answersRound("mdns:", OtherTvs.TCP_ANSWERS);
        assertTrue("one silence is not enough (a lost packet)", OtherTvs.keys().contains(key));
        OtherTvs.answersRound("mdns:", OtherTvs.TCP_ANSWERS);
        assertFalse("two in a row: gone", OtherTvs.keys().contains(key));
        // found again, it starts afresh
        OtherTvs.found(key, cast);
        OtherTvs.answersRound("mdns:", t -> false);
        assertTrue(OtherTvs.keys().contains(key));
        OtherTvs.answersRound("mdns:", t -> true);
        OtherTvs.answersRound("mdns:", t -> false);
        assertTrue("an answer between: the count starts again", OtherTvs.keys().contains(key));
        OtherTvs.gone(key);
    }

    @Test
    public void aDeviceSeenTwiceIsOneWayUnderItsIpv4() {
        OtherTv v6 = OtherTv.cast(txt("id", "c1", "fn", "Living room TV"), "x", "fe80::1", 8009);
        OtherTv v4 = OtherTv.cast(txt("id", "c1", "fn", "Living room TV"), "x", "192.168.1.40", 8009);
        List<OtherTvs.Row> rows = OtherTvs.rows(Arrays.asList(v6, v4), Collections.emptyList());
        assertEquals(1, rows.size());
        assertEquals("192.168.1.40", rows.get(0).receiver.address);
    }

    @Test
    public void linksResolveAsBrowsersDo() {
        assertEquals("http://h:1/a/b", OtherTv.resolve("http://h:1/x/y.xml", "/a/b"));
        assertEquals("http://h:1/x/a", OtherTv.resolve("http://h:1/x/y.xml", "a"));
        assertEquals("http://o/a", OtherTv.resolve("http://h:1/x", "http://o/a"));
        assertEquals("fe80::1", OtherTv.host("http://[fe80::1]:80/d.xml"));
        assertEquals(80, OtherTv.port("http://h/d.xml"));
    }

    @Test
    public void ssdpAnswersParseOthersDoNot() {
        Map<String, String> h = Dlna.parse("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLocation: http://192.168.1.40:9197/dmr\r\n"
                + "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\nUSN: uuid:abc::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n");
        assertEquals("http://192.168.1.40:9197/dmr", h.get("location"));
        assertEquals("uuid:abc::urn:schemas-upnp-org:device:MediaRenderer:1", h.get("usn"));
        assertNull(Dlna.parse("M-SEARCH * HTTP/1.1\r\nST: ssdp:all\r\n\r\n"));
        assertTrue(Dlna.mSearch(2).startsWith("M-SEARCH * HTTP/1.1\r\n"));
        assertTrue(Dlna.mSearch(2).contains("ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n"));
    }

    @Test
    public void theWaysOfARowReadAsThePhoneUsesThem() {
        OtherTv air = OtherTv.airplay(txt("deviceid", "AA", "features", "0x527FFFF7,0x1E"), "TV", "192.168.1.40", 7000);
        OtherTv dlna = OtherTv.dlna("http://192.168.1.40:9197/d.xml", DESCRIPTION);
        List<Ways.Way> ways = OtherTvs.rows(Arrays.asList(air, dlna), Collections.emptyList()).get(0).asWays();
        // the phone's AirPlay (only /play) comes after DLNA
        assertEquals("dlna", Ways.chosen(ways, null).key);
        assertEquals("airplay", Ways.chosen(ways, "airplay").key);
        // DLNA also shows the screen now (DlnaScreen), seconds late
        assertEquals(Arrays.asList("mirror", "media"), Ways.badges(Ways.chosen(ways, null), true));
    }

    /**
     * The TVs an office file (opened here while the screen is shown) can go to: those a way of theirs shows the screen
     * on; the files' list has the Miracast TVs only where the phone makes their files into the stream.
     */
    @Test
    public void theScreensListHasTheTvsThatTakeTheScreen() throws Exception {
        OtherTvs.goneAll("");
        OtherTv cast = OtherTv.cast(txt("id", "c7", "fn", "Living room TV"), "x", "192.168.1.47", 8009);
        OtherTv mice = OtherTv.mice(txt(), "Den TV", "192.168.1.48", 7250);
        OtherTv air = OtherTv.airplay(txt("deviceid", "AB", "features", "0x1"), "Old speaker", "192.168.1.46", 7000);
        OtherTvs.found("test:c7", cast);
        OtherTvs.found("test:m8", mice);
        OtherTvs.found("test:a6", air);
        Thread.sleep(OtherTvs.SETTLE_MS + 100);
        List<String> screen = new java.util.ArrayList<>(), files = new java.util.ArrayList<>();
        for (Luch.Receiver r : OtherTvs.listedForScreen(Collections.emptyList())) screen.add(r.name);
        for (Luch.Receiver r : OtherTvs.listedForFiles(Collections.emptyList())) files.add(r.name);
        assertTrue(screen.toString(), screen.contains("Living room TV") && screen.contains("Den TV"));
        assertFalse("no screen by AirPlay without mirroring", screen.contains("Old speaker"));
        assertFalse("no stills, no files by Miracast", files.contains("Den TV"));
        AirPlayStills.coder = (jpeg, w, h) -> new byte[0];
        try {
            files.clear();
            for (Luch.Receiver r : OtherTvs.listedForFiles(Collections.emptyList())) files.add(r.name);
            assertTrue(files.contains("Den TV"));
        } finally {
            AirPlayStills.coder = null;
            OtherTvs.goneAll("test:");
        }
    }

    /**
     * The old way's RTSP is on the TV's _raop._tcp port, which may be neither its _airplay._tcp port (AirPlay 1's web
     * server there) nor XGIMI's 7001: the RAOP announcement ("<device id>@<name>") gives it to the AirPlay TV of that
     * device id at that address, whichever is found first.
     */
    @Test
    public void theRaopAnnouncementGivesTheOldWayItsRtspPort() throws Exception {
        OtherTvs.goneAll("");
        assertEquals("aa:bb:cc:00:11:22", OtherTv.raopDevice("AABBCC001122@Living room TV"));
        assertNull(OtherTv.raopDevice("Living room TV"));
        assertEquals("8a:0f:5a:41:ce:5e", OtherTv.raopDevice("8A:0F:5A:41:CE:5E@XGIMI Horizon 20 Pro"));
        assertNull(OtherTv.raopDevice("8A:0F:5A@Short"));
        OtherTvs.raop("AABBCC001122@Living room TV", "192.168.1.40", 5000);
        OtherTvs.found("test:air", OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:22", "features", "0x527FFFF7,0x1E"),
                "Living room TV", "192.168.1.40", 7000));
        OtherTvs.found("test:other", OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:33", "features", "0x527FFFF7,0x1E"),
                "Bedroom TV", "192.168.1.41", 7000));
        // heard after its TV: the one found already gets it; another address's TV of that id does not
        OtherTvs.raop("AABBCC001133@Bedroom TV", "192.168.1.99", 5001);
        Thread.sleep(OtherTvs.SETTLE_MS + 100);
        Map<String, Integer> ports = new java.util.HashMap<>();
        for (OtherTv t : OtherTvs.found()) ports.put(t.name, AirPlayLegacy.rtspPort(t));
        assertEquals(Integer.valueOf(5000), ports.get("Living room TV"));
        assertEquals(Integer.valueOf(7000), ports.get("Bedroom TV"));
        OtherTvs.raop("AABBCC001133@Bedroom TV", "192.168.1.41", 5001);
        for (OtherTv t : OtherTvs.found()) ports.put(t.name, AirPlayLegacy.rtspPort(t));
        assertEquals(Integer.valueOf(5001), ports.get("Bedroom TV"));
        // the look stopped: forgotten with the TVs
        OtherTvs.goneAll("");
        OtherTvs.found("test:air", OtherTv.airplay(txt("deviceid", "AA:BB:CC:00:11:22", "features", "0x527FFFF7,0x1E"),
                "Living room TV", "192.168.1.40", 7000));
        Thread.sleep(OtherTvs.SETTLE_MS + 100);
        assertEquals(7000, AirPlayLegacy.rtspPort(OtherTvs.found().get(0)));
        OtherTvs.goneAll("");
    }

    /**
     * A TV that comes back on another port (restarted: Android's mDNS tells the change, OtherDiscovery.watch) is
     * reached on the new one: the same find again replaces the port listed, it is not one more TV.
     */
    @Test
    public void aTvBackOnAnotherPortIsReachedThere() throws Exception {
        OtherTvs.goneAll("");
        OtherTvs.found("test:mice", OtherTv.mice(txt("container_id", "{11111111-2222-3333-4444-555555555555}"),
                "Meeting room", "192.168.1.50", 7250));
        Thread.sleep(OtherTvs.SETTLE_MS + 100);
        OtherTvs.found("test:mice", OtherTv.mice(txt("container_id", "{11111111-2222-3333-4444-555555555555}"),
                "Meeting room", "192.168.1.50", 7300));
        assertEquals(1, OtherTvs.found().size());
        assertEquals(7300, OtherTvs.found().get(0).port);
        OtherTvs.goneAll("");
    }
}
