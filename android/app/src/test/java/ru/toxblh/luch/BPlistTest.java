// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** AirPlay's property lists: what /play is sent, and /playback-info read in both forms. */
public class BPlistTest {
    /** Python's plistlib.dumps({...}, fmt=FMT_BINARY) of a playback-info: read as Apple writes it. */
    private static final String PYTHON = "62706c6973743030d50102030405060708090a586475726174696f6e546e616d6558706f736974696f6e54726174"
            + "655b7265616479546f506c61792340000000000000005e4c6976696e6720726f6f6d205456233ff8000000000000233ff0000000"
            + "0000000908131c212a2f3b44535c650000000000000101000000000000000b00000000000000000000000000000066";

    private static byte[] hex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    @Test
    public void readsWhatPythonWrites() {
        Map<String, Object> d = BPlist.decode(hex(PYTHON));
        assertEquals(2.0, d.get("duration"));
        assertEquals(1.5, d.get("position"));
        assertEquals(1.0, d.get("rate"));
        assertEquals(Boolean.TRUE, d.get("readyToPlay"));
        assertEquals("Living room TV", d.get("name"));
    }

    @Test
    public void writesWhatItReadsBack() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("Content-Location", "http://192.168.1.10:41234/abcdef0123456789abcdef0123456789/0/Holiday_video.mp4");
        in.put("Start-Position-Seconds", 0.0);
        in.put("uuid", "Ünïcode name");
        in.put("rate", 1.0);
        in.put("n", 300L);
        in.put("ok", true);
        byte[] b = BPlist.encode(in);
        assertTrue(new String(b, 0, 8, StandardCharsets.US_ASCII).equals("bplist00"));
        assertEquals(in, BPlist.decode(b));
    }

    @Test
    public void readsXmlAsAnAppleTv3AnswersIt() {
        Map<String, Object> d = BPlist.decode(("<?xml version=\"1.0\"?><plist version=\"1.0\"><dict><key>duration</key>"
                + "<real>10.5</real><key>position</key><integer>3</integer><key>readyToPlay</key><true/>"
                + "<key>uuid</key><string>a&amp;b</string></dict></plist>").getBytes(StandardCharsets.UTF_8));
        assertEquals(10.5, BPlist.number(d, "duration"), 0);
        assertEquals(3.0, BPlist.number(d, "position"), 0);
        assertEquals(Boolean.TRUE, d.get("readyToPlay"));
        assertEquals("a&b", d.get("uuid"));
        assertTrue(BPlist.decode(new byte[]{1, 2, 3}).isEmpty());
    }
}
