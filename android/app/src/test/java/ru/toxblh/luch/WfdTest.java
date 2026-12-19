// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

/**
 * How the phone lists a Wi-Fi Direct peer it found on a refresh: luch-parity's spec/wfd.json `listing` rows (copied
 * into resources/parity/), the same answers as luch-proto's wfd::listing.
 */
public class WfdTest {
    private static String resource(String name) throws Exception {
        try (InputStream in = WfdTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The role in a WFD IE's Device Information subelement (id 0, length 6), as Android's WifiP2pWfdInfo gives it. */
    private static int role(String hex) {
        if (hex == null) return Wfd.NO_IE;
        int bits = Integer.parseInt(hex.substring(6, 10), 16);
        return bits & 0b11;
    }

    @Test
    public void everyListingRow() throws Exception {
        JSONArray rows = new JSONObject(resource("/parity/wfd.json")).getJSONArray("listing");
        assertEquals("luch-parity spec/wfd.json has 12 listing rows", 12, rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            Integer category = r.isNull("category") ? null : r.getInt("category");
            Wfd.Listing got = Wfd.listing(role(r.isNull("wfd") ? null : r.getString("wfd")), category,
                    r.getString("name"), r.getString("maker"));
            assertEquals(r.getString("id"), r.getString("want"), got.name().toLowerCase());
        }
    }

    @Test
    public void theCategoryOfAPrimaryDeviceType() {
        assertEquals(Integer.valueOf(7), Wfd.category("7-0050F204-1"));
        assertEquals(Integer.valueOf(10), Wfd.category("10-0050F204-5"));
        assertNull(Wfd.category(""));
        assertNull(Wfd.category(null));
        assertNull(Wfd.category("x-0050F204-1"));
    }

    @Test
    public void aScreenAlreadyListedByAnotherWayIsNotNamedAgain() {
        Wfd.Peer samsung = new Wfd.Peer("02:00:00:00:00:01", "[TV] Samsung 7 Series (55)", 1, 7, "Samsung");
        Wfd.Peer lg = new Wfd.Peer("02:00:00:00:00:02", "LG webOS TV", 3, 7, "LG");
        Wfd.Peer phone = new Wfd.Peer("02:00:00:00:00:03", "Pixel", 0, 10, "Google");
        Wfd.Peer printer = new Wfd.Peer("02:00:00:00:00:04", "DIRECT-6B-HP OfficeJet", Wfd.NO_IE, null, "");
        // the Samsung is listed already: its DLNA renderer has the same friendly name
        assertEquals(Collections.singletonList("LG webOS TV"),
                Wfd.unlisted(Arrays.asList(samsung, lg, phone, printer), Arrays.asList(" [tv] samsung 7 series (55) ")));
        assertEquals(Arrays.asList("[TV] Samsung 7 Series (55)", "LG webOS TV"),
                Wfd.unlisted(Arrays.asList(samsung, lg, samsung), Collections.emptyList()));
    }

    /** "Open Cast" only where the system has Wi-Fi Display: not on a Pixel (off in its config), not without the flag. */
    @Test
    public void castSettingsOnlyWithWifiDisplay() {
        org.junit.Assert.assertTrue(Wfd.castSettingsUseful(true, true));
        org.junit.Assert.assertFalse(Wfd.castSettingsUseful(false, true));   // a Pixel
        org.junit.Assert.assertFalse(Wfd.castSettingsUseful(null, true));    // no such resource: off
        org.junit.Assert.assertFalse(Wfd.castSettingsUseful(true, false));   // no Cast settings at all
    }
}
