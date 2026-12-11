// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

/**
 * luch-parity's spec/pair_codes.json (copied into the test resources): a typed AirPlay code (4 to 8 digits, as long as
 * the TV makes it) through AirPlayCodes.clean, a Luch receiver's (6) through Pairing.cleanCode, and the field's hint
 * through AirPlayCodes.hint; as luchd, luch-win and the Mac take them.
 */
public class AirPlayCodesTest {
    static String resource(String name) throws Exception {
        try (InputStream in = AirPlayCodesTest.class.getResourceAsStream(name);
             Scanner s = new Scanner(in, StandardCharsets.UTF_8.name()).useDelimiter("\\A")) {
            return s.next();
        }
    }

    @Test
    public void everyRowOfTheSpec() throws Exception {
        JSONObject spec = new JSONObject(resource("/parity/pair_codes.json"));
        assertFalse("android is implemented", spec.optJSONObject("not_implemented") != null
                && spec.getJSONObject("not_implemented").has("android"));
        JSONArray rows = spec.getJSONArray("rows");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            String typed = r.getString("typed");
            String got = "airplay".equals(r.getString("kind")) ? AirPlayCodes.clean(typed) : Pairing.cleanCode(typed);
            assertEquals(r.getString("id"), r.isNull("want") ? null : r.getString("want"), got);
        }
        JSONArray hints = spec.getJSONArray("hints");
        for (int i = 0; i < hints.length(); i++) {
            JSONObject h = hints.getJSONObject(i);
            Integer got = AirPlayCodes.hint(h.getString("model"), h.getString("manufacturer"), h.getBoolean("third_party"));
            assertEquals(h.getString("id"), h.isNull("want") ? null : (Integer) h.getInt("want"), got);
        }
    }

    /** Digits of other scripts are no code (the Mac's test): only ASCII digits reach the TV. */
    @Test
    public void onlyAsciiDigits() {
        assertNull(AirPlayCodes.clean("１２３４"));
        assertNull(AirPlayCodes.clean("12.34"));
        assertNull(AirPlayCodes.clean(null));
        assertEquals("1234", AirPlayCodes.clean("\t1-2-3-4\n"));
    }

    /** An LG announces another maker's SDK (bits 26/51): the hint is 4 from the TXT alone. */
    @Test
    public void anLgsTxtHintsFourDigits() {
        java.util.Map<String, String> txt = new java.util.HashMap<>();
        txt.put("deviceid", "A2:8C:C9:00:40:60");
        txt.put("features", "0x7F8AD1,0x38BCF46");
        txt.put("flags", "0x4");
        txt.put("model", "OLED55C1");
        OtherTv tv = OtherTv.airplay(txt, "Living room TV", "192.168.1.20", 7000);
        assertEquals(Integer.valueOf(4), tv.codeHint());
        assertEquals(0x4, tv.statusFlags);
        txt.put("features", "0x1,0x0");
        txt.put("model", "Mac16,10");
        assertNull(OtherTv.airplay(txt, "A Mac", "192.168.1.21", 7000).codeHint());
    }
}
