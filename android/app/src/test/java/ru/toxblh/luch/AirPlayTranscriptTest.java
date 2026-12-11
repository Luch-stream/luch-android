// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * luch-parity's spec/airplay_pairing.json (copied into the test resources): one fixed transcript of AirPlay 2's
 * pairing, which luchd, luch-win, the Mac and this phone all reproduce byte for byte. The TV's messages are fed to the
 * phone's own Hap.Setup and Hap.Verify, with the spec's numbers in place of their randomness.
 */
public class AirPlayTranscriptTest {
    /** Every row's value as this phone makes it (ParityAirPlayPairing in luch-parity prints the same). */
    static Map<String, String> rows(JSONObject spec) throws Exception {
        JSONObject in = spec.getJSONObject("inputs"), tv = spec.getJSONObject("tv");
        Map<String, String> got = new HashMap<>();
        byte[] a = HapTest.hex(in.getString("srp_a"));
        byte[] code = in.getString("code").getBytes(StandardCharsets.US_ASCII);
        got.put("setup_m1", HapTest.hex(Hap.setupM1(false)));
        Hap.Setup s = new Hap.Setup(HapTest.hex(tv.getString("setup_m2")), code, a);
        got.put("setup_m3", HapTest.hex(s.m3));
        got.put("srp_key", HapTest.hex(s.m4(HapTest.hex(tv.getString("setup_m4")))));
        Hap.Identity us = new Hap.Identity(in.getString("controller_id"), HapTest.hex(in.getString("controller_seed")));
        got.put("setup_m5", HapTest.hex(s.m5(us)));
        Hap.Pairing p = s.m6(HapTest.hex(tv.getString("setup_m6")), us);
        got.put("tv_pairing_id", HapTest.hex(p.theirId));
        got.put("tv_pairing_key", HapTest.hex(p.theirKey));
        got.put("controller_public", HapTest.hex(Hap.seedPublic(us.seed)));
        Hap.Verify v = new Hap.Verify(HapTest.hex(in.getString("verify_x25519")));
        got.put("verify_m1", HapTest.hex(v.m1));
        byte[][] m3 = v.m3(HapTest.hex(tv.getString("verify_m2")), p);
        Hap.Verify.m4(HapTest.hex(tv.getString("verify_m4")));
        got.put("verify_m3", HapTest.hex(m3[0]));
        got.put("verify_shared", HapTest.hex(m3[1]));
        Hap.Channel control = Hap.Channel.control(m3[1], false);
        got.put("control_request", HapTest.hex(control.seal(in.getString("rtsp_request").getBytes(StandardCharsets.US_ASCII))));
        byte[] ans = HapTest.hex(tv.getString("control_answer"));
        got.put("control_answer_opened", HapTest.hex(control.open(ans, 0, ans.length)));
        byte[] ev = HapTest.hex(tv.getString("events_message"));
        got.put("events_message_opened", HapTest.hex(Hap.Channel.events(m3[1], false).open(ev, 0, ev.length)));
        got.put("transient_m1", HapTest.hex(Hap.setupM1(true)));
        Hap.Setup t = new Hap.Setup(HapTest.hex(tv.getString("transient_m2")), Hap.TRANSIENT_CODE, a);
        got.put("transient_m3", HapTest.hex(t.m3));
        got.put("transient_secret", HapTest.hex(t.m4(HapTest.hex(tv.getString("transient_m4")))));
        Hap.Setup w = new Hap.Setup(HapTest.hex(tv.getString("setup_m2")),
                in.getString("wrong_code").getBytes(StandardCharsets.US_ASCII), a);
        got.put("wrong_code_m3", HapTest.hex(w.m3));
        try {
            w.m4(HapTest.hex(tv.getString("wrong_m4")));
            got.put("wrong_code_refused", "accepted");
        } catch (Hap.Refusal r) {
            got.put("wrong_code_refused", r.getMessage());
        }
        return got;
    }

    @Test
    public void everyRowByteForByte() throws Exception {
        JSONObject spec = new JSONObject(AirPlayCodesTest.resource("/parity/airplay_pairing.json"));
        Map<String, String> got = rows(spec);
        JSONArray rows = spec.getJSONArray("rows");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            assertEquals(r.getString("id"), r.getString("want"), got.get(r.getString("id")));
        }
        assertEquals(rows.length(), got.size());
    }
}
