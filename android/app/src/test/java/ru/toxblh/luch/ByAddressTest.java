package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/** The receivers added by their address (the scan screen's "Enter IP address"): what is kept, typed back, linked. */
public class ByAddressTest {
    @Test
    public void theNewestComesFirstAndOnce() {
        String kept = ByAddress.with("", "10.1.2.3", Luch.PORT, "tv-a");
        kept = ByAddress.with(kept, "192.168.7.20", 47900, "tv-b");
        kept = ByAddress.with(kept, "10.1.2.3", Luch.PORT, "tv-a");
        List<ByAddress.Kept> l = ByAddress.read(kept);
        assertEquals(2, l.size());
        assertEquals("10.1.2.3", l.get(0).host);
        assertEquals(Luch.PORT, l.get(0).port);
        assertEquals("tv-a", l.get(0).id);
        assertEquals("192.168.7.20", l.get(1).host);
        assertEquals(47900, l.get(1).port);
    }

    @Test
    public void theSameHostOnAnotherPortIsAnotherReceiver() {
        String kept = ByAddress.with(ByAddress.with("", "10.1.2.3", Luch.PORT, "tv-a"), "10.1.2.3", 47900, "tv-b");
        assertEquals(2, ByAddress.read(kept).size());
    }

    @Test
    public void atMostMaxAreKeptTheOldestGoes() {
        String kept = "";
        for (int i = 1; i <= ByAddress.MAX + 3; i++) kept = ByAddress.with(kept, "10.0.0." + i, Luch.PORT, "tv-" + i);
        List<ByAddress.Kept> l = ByAddress.read(kept);
        assertEquals(ByAddress.MAX, l.size());
        assertEquals("10.0.0." + (ByAddress.MAX + 3), l.get(0).host);
        assertEquals("10.0.0.4", l.get(ByAddress.MAX - 1).host);
    }

    @Test
    public void forgettingTakesOnlyThatReceiversAddresses() {
        String kept = ByAddress.with("", "10.1.2.3", Luch.PORT, "tv-a");
        kept = ByAddress.with(kept, "fd00::20", Luch.PORT, "tv-b");
        kept = ByAddress.with(kept, "10.1.2.4", 47900, "tv-a");
        kept = ByAddress.without(kept, "tv-a");
        List<ByAddress.Kept> l = ByAddress.read(kept);
        assertEquals(1, l.size());
        assertEquals("fd00::20", l.get(0).host);
    }

    /** Known by its id, however it is listed now: mDNS lists it under its own addresses, not the one typed. */
    @Test
    public void aReceiverIsKnownByItsIdNotByTheAddressItIsListedUnder() {
        List<ByAddress.Kept> l = ByAddress.read(ByAddress.with("", "10.0.2.2", Luch.PORT, "tv-a"));
        assertTrue(ByAddress.isKept(l, "tv-a"));
        assertFalse(ByAddress.isKept(l, "tv-b"));
        assertFalse(ByAddress.isKept(ByAddress.read("[{\"host\":\"10.0.2.2\",\"port\":47800}]"), ""));
    }

    @Test
    public void whatCannotBeReadIsSkipped() {
        assertTrue(ByAddress.read("not json").isEmpty());
        assertTrue(ByAddress.read(null).isEmpty());
        List<ByAddress.Kept> l = ByAddress.read("[{\"host\":\"tv.local\",\"port\":47800},{\"host\":\"10.1.2.3\",\"port\":0},"
                + "{\"host\":\"10.1.2.4\",\"port\":47800},7]");
        assertEquals(1, l.size());
        assertEquals("10.1.2.4", l.get(0).host);
    }

    @Test
    public void typedBackAsAPersonTypesIt() {
        assertEquals("10.1.2.3", ByAddress.text("10.1.2.3", Luch.PORT));
        assertEquals("10.1.2.3:47900", ByAddress.text("10.1.2.3", 47900));
        assertEquals("2001:db8::20", ByAddress.text("2001:db8::20", Luch.PORT));
        assertEquals("[2001:db8::20]:47900", ByAddress.text("2001:db8::20", 47900));
    }

    /** The link a typed address becomes reads back as the same address (StatusActivity.openLink, Address.readLink). */
    @Test
    public void theLinkNamesTheSameAddress() {
        for (String[] c : new String[][] {{"10.1.2.3", "47800"}, {"10.1.2.3", "47900"}, {"2001:db8::20", "47900"}}) {
            int port = Integer.parseInt(c[1]);
            Address.Link back = Address.readLink(ByAddress.link(c[0], port, "Living room TV"), Luch.PORT);
            assertNotNull(c[0], back);
            assertEquals(c[0], back.host);
            assertEquals(port, back.port);
            assertNull(back.token);
        }
        assertTrue(ByAddress.link("10.1.2.3", 47800, "Living room TV").endsWith("&name=Living+room+TV"));
    }
}
