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

    /** A list from anyone on the network (an /info answer): claimed sizes and fan-out cannot exhaust the memory. */
    @Test
    public void hostileListsAreRefusedNotAllocated() {
        // a data object claiming 1 GB
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        o.write("bplist00".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, 8);
        o.write(0x4F);
        o.write(0x13);
        byte[] n = {0, 0, 0, 0, 0x40, 0, 0, 0};
        o.write(n, 0, 8);
        int table = o.size();
        o.write(8);
        byte[] trailer = new byte[32];
        trailer[6] = 1;
        trailer[7] = 1;
        trailer[15] = 1;
        trailer[31] = (byte) table;
        o.write(trailer, 0, 32);
        org.junit.Assert.assertNull(BPlist.decodeAny(o.toByteArray()));

        // arrays of 14 references to the next, 7 deep: 14^7 objects if each were followed
        java.io.ByteArrayOutputStream f = new java.io.ByteArrayOutputStream();
        f.write("bplist00".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, 8);
        int levels = 8;
        int[] offs = new int[levels];
        for (int k = 0; k < levels; k++) {
            offs[k] = f.size();
            if (k == levels - 1) {
                f.write(0x09);
            } else {
                f.write(0xAE);
                for (int j = 0; j < 14; j++) f.write(k + 1);
            }
        }
        int t = f.size();
        for (int k = 0; k < levels; k++) f.write(offs[k]);
        byte[] tr = new byte[32];
        tr[6] = 1;
        tr[7] = 1;
        tr[15] = (byte) levels;
        tr[31] = (byte) t;
        f.write(tr, 0, 32);
        // each list decoded once and shared: 8 objects, not 14^7 (never printed: shared, it reads as billions)
        Object got = BPlist.decodeAny(f.toByteArray());
        org.junit.Assert.assertTrue(got instanceof java.util.List && ((java.util.List<?>) got).size() == 14);
    }

    /** One big data object referenced 9000 times: decoded once, not copied 9000 times (8 GB). */
    @Test
    public void oneBigObjectReferencedOftenIsNotCopiedEachTime() {
        java.io.ByteArrayOutputStream f = new java.io.ByteArrayOutputStream();
        f.write("bplist00".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, 8);
        int arr = f.size();
        f.write(0xAF);
        f.write(0x11);
        f.write(9000 >> 8);
        f.write(9000 & 0xFF);
        for (int j = 0; j < 9000; j++) f.write(1);
        int data = f.size();
        f.write(0x4F);
        f.write(0x12);
        int big = 800000;
        f.write(0);
        f.write(big >> 16);
        f.write((big >> 8) & 0xFF);
        f.write(big & 0xFF);
        f.write(new byte[big], 0, big);
        int t = f.size();
        for (int off : new int[]{arr, data}) {
            f.write(0);
            f.write((off >> 16) & 0xFF);
            f.write((off >> 8) & 0xFF);
            f.write(off & 0xFF);
        }
        byte[] tr = new byte[32];
        tr[6] = 4;
        tr[7] = 1;
        tr[15] = 2;
        tr[28] = (byte) (t >> 24);
        tr[29] = (byte) (t >> 16);
        tr[30] = (byte) (t >> 8);
        tr[31] = (byte) t;
        f.write(tr, 0, 32);
        Object got = BPlist.decodeAny(f.toByteArray());
        org.junit.Assert.assertTrue(got instanceof java.util.List);
        org.junit.Assert.assertEquals(9000, ((java.util.List<?>) got).size());
    }
}
