// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.util.Arrays;

/** MS-MICE's messages byte for byte against the spec's examples, as luchd's wfd/mice.rs tests hold them. */
public class MiceTest {
    static final byte[] ID = {(byte) 0x91, (byte) 0xF4, (byte) 0xAB, (byte) 0xE9, (byte) 0xEF, (byte) 0xF5, 0x46, 0x4A,
            (byte) 0xAE, (byte) 0xE2, 0x69, 0x72, 0x2A, (byte) 0xED, 0x11, (byte) 0xB5};

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    private static byte[] b(int... v) {
        byte[] out = new byte[v.length];
        for (int i = 0; i < v.length; i++) out[i] = (byte) v[i];
        return out;
    }

    /** MS-MICE 4.2 and 4.3. */
    @Test
    public void sourceReadyAndStopProjectionAreTheSpecsExamples() throws Exception {
        byte[] name = b(0x44, 0, 0x75, 0, 0x6D, 0, 0x6D, 0, 0x79, 0, 0x31, 0, 0x2D, 0, 0x4B, 0, 0x61, 0, 0x62, 0, 0x79, 0,
                0x6C, 0, 0x61, 0, 0x6B, 0, 0x65, 0);
        byte[] ready = cat(b(0x00, 0x3D, 0x01, 0x01, 0x00, 0x00, 0x1E), name, b(0x02, 0x00, 0x02, 0x1C, 0x44, 0x03, 0x00, 0x10), ID);
        assertArrayEquals(ready, Mice.sourceReady("Dummy1-Kabylake", 7236, ID).toBytes());
        byte[] stop = cat(b(0x00, 0x38, 0x01, 0x02, 0x00, 0x00, 0x1E), name, b(0x03, 0x00, 0x10), ID);
        assertArrayEquals(stop, Mice.stopProjection("Dummy1-Kabylake", ID).toBytes());
        Mice.Msg m = Mice.parse(ready, ready.length);
        assertEquals("Dummy1-Kabylake", Mice.fromUtf16(m.tlv(Mice.TLV_FRIENDLY_NAME)));
        assertArrayEquals(b(0x1C, 0x44), m.tlv(Mice.TLV_RTSP_PORT));
    }

    @Test
    public void aBrokenMessageIsRefusedAndAPartialOneWaits() throws Exception {
        byte[] m = Mice.sourceReady("Linux Laptop", 7236, new byte[16]).toBytes();
        assertNull(Mice.parse(m, m.length - 1));
        byte[] longTlv = m.clone();
        longTlv[5] = (byte) 0xff;
        try {
            Mice.parse(longTlv, longTlv.length);
            fail("a TLV beyond its message taken");
        } catch (java.io.IOException expected) {
            // refused
        }
        byte[] v2 = m.clone();
        v2[2] = 2;
        try {
            Mice.parse(v2, v2.length);
            fail("version 2 taken");
        } catch (java.io.IOException expected) {
            // refused
        }
    }

    @Test
    public void aLongNameIsCutToWhatTheTlvHolds() {
        char[] c = new char[400];
        Arrays.fill(c, 'ж');
        assertEquals(520, Mice.utf16(new String(c)).length);
    }

    /** MS-MICE 3.1.5.6.1's two examples and 4.6's PIN_CHALLENGE; 4.5's SESSION_REQUEST. */
    @Test
    public void thePinIsHashedWithTheSendersAddressAsTheSpecShows() throws Exception {
        assertArrayEquals(b(0x60, 0x54, 0x09, 0xf8, 0x32, 0x30, 0x8a, 0xd0, 0xb8, 0x93, 0xa7, 0xf9, 0x1b, 0xe4, 0x2b, 0x26,
                0x4c, 0x73, 0x72, 0xb3, 0x6e, 0x90, 0x77, 0x50, 0x6e, 0x1b, 0x4c, 0xc1, 0x83, 0xde, 0x79, 0xda),
                Mice.pinHash("12345678", InetAddress.getByName("192.0.2.100")));
        assertArrayEquals(b(0xb3, 0x45, 0x2b, 0x2c, 0x46, 0xc8, 0x3d, 0x28, 0xd8, 0xd4, 0x64, 0xb6, 0x69, 0x7a, 0x81, 0xd1,
                0xaf, 0x3f, 0x35, 0x61, 0x07, 0xe1, 0xd0, 0x73, 0x1e, 0xa9, 0xbb, 0x18, 0x38, 0x03, 0xf9, 0xc7),
                Mice.pinHash("98765432", InetAddress.getByName("2001:db8:1f::4242")));
        byte[] c = Mice.pinChallenge(Mice.pinHash("12345678", InetAddress.getByName("192.0.2.100")), ID).toBytes();
        assertArrayEquals(b(0x00, 0x3A, 0x01, 0x05, 0x06, 0x00, 0x20), Arrays.copyOf(c, 7));
        assertArrayEquals(b(0x03, 0x00, 0x10), Arrays.copyOfRange(c, 39, 42));
        assertEquals(58, c.length);
        byte[] r = Mice.sessionRequest("Dummy1-Kabylake", ID, Mice.OPT_DTLS | Mice.OPT_PIN).toBytes();
        assertArrayEquals(b(0x00, 0x3C, 0x01, 0x04, 0x05, 0x00, 0x01), Arrays.copyOf(r, 7));
        assertEquals(0x03, r[7]);
    }

    @Test
    public void aTypedPinIsEightDigits() {
        assertEquals("12345678", Mice.cleanPin("1234 5678"));
        assertEquals("12345678", Mice.cleanPin("1234-5678"));
        assertNull(Mice.cleanPin("123456"));
        assertNull(Mice.cleanPin("1234567a"));
    }
}
