// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/**
 * Sealed input (version 1) and the pen record (type 5), PROTOCOL.md 4i, with the known vector printed there; the vector
 * was also checked with Node's AES-GCM (OpenSSL), so other implementations can take it as it is.
 */
public class InputSealedTest {
    static final byte[] KEY = hex("000102030405060708090a0b0c0d0e0f");
    static final byte[] RECORDS = hex("010901004280004000c000050c01000d0bb8fc180000000001");
    static final byte[] DATAGRAM = hex("0301000000000000000123450123456789abcdef"
            + "eec1a2af2f230475c0202de8e605a11d332331b6da28a45621" + "508ed90b0203a282fcd9665ec82e2f92");

    static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** A stylus at (0x8000, 0x4000), pressure 0xc000, its barrel button held, tilted 30° right and 10° up. */
    private static InputWire.Contact stylus() {
        InputWire.Pen pen = new InputWire.Pen(InputWire.PEN_TILT | InputWire.PEN_DISTANCE | InputWire.PEN_BUTTONS,
                3000, -1000, 0, 0, InputWire.PEN_BARREL);
        return new InputWire.Contact(0, InputWire.TOOL_STYLUS | InputWire.TOOL_BUTTON, 0x8000, 0x4000, 0xc000, pen);
    }

    @Test
    public void theKnownVector() throws Exception {
        InputWire w = new InputWire(0x0123456789abcdefL, new MediaCrypt(KEY));
        w.setContacts(Collections.singletonList(stylus()), 0x12345);
        assertArrayEquals(DATAGRAM, w.encode(0));
    }

    @Test
    public void inTheClearTheSameRecordsGoAsVersion0() {
        InputWire w = new InputWire(0x0123456789abcdefL);
        w.setContacts(Collections.singletonList(stylus()), 0x12345);
        byte[] d = w.encode(0);
        assertEquals(0, d[1]);
        assertArrayEquals(RECORDS, Arrays.copyOfRange(d, InputWire.HEADER, d.length));
    }

    /** The sender's side: opens with nonce 0x83 | 0 | seq | 0 and the header as AAD; a changed header does not open. */
    @Test
    public void opensWithTheHeaderAsAadOnly() throws Exception {
        InputWire w = new InputWire(0x0123456789abcdefL, new MediaCrypt(KEY));
        w.setContacts(Collections.singletonList(stylus()), 0x12345);
        w.encode(0);
        byte[] d = w.encode(0);   // sequence 1
        assertEquals(1, d[7]);
        MediaCrypt open = new MediaCrypt(KEY);
        byte[] aad = Arrays.copyOf(d, InputWire.HEADER);
        byte[] body = Arrays.copyOfRange(d, InputWire.HEADER, d.length);
        int n = open.open(InputWire.NONCE_KIND, 1, aad, body.clone(), 0, body.length);
        assertEquals(RECORDS.length, n);
        aad[1] = 0;   // a downgrade to version 0 is not the datagram that was sealed
        assertEquals(-1, open.open(InputWire.NONCE_KIND, 1, aad, body.clone(), 0, body.length));
        aad[1] = 1;
        assertEquals("another sequence is another nonce", -1,
                open.open(InputWire.NONCE_KIND, 2, aad, body.clone(), 0, body.length));
        assertEquals("a media nonce never opens it", -1, open.open(3, 1, aad, body.clone(), 0, body.length));
    }

    @Test
    public void nothingUsedSendsNothing() throws Exception {
        assertEquals(InputWire.HEADER, new InputWire(1, new MediaCrypt(KEY)).encode(0).length);
    }

    @Test
    public void onlyAStylusContactCarriesAPenRecord() {
        InputWire w = new InputWire(1);
        w.setContacts(Collections.singletonList(new InputWire.Contact(3, InputWire.TOOL_FINGER, 1, 2, 0)), 0);
        byte[] d = w.encode(0);
        assertEquals("one touch record, no pen record", InputWire.HEADER + 3 + 8, d.length);
    }

    /** Android's tilt and orientation as tilt x / tilt y (Chromium's convention), hundredths of a degree. */
    @Test
    public void androidTiltAndOrientation() {
        double t30 = Math.toRadians(30);
        assertArrayEquals("pointing up: the top leans down", new int[] {0, 3000}, InputWire.tilt(t30, 0));
        assertArrayEquals("pointing right: the top leans left", new int[] {-3000, 0}, InputWire.tilt(t30, Math.PI / 2));
        assertArrayEquals(new int[] {0, 0}, InputWire.tilt(0, 1.0));
        int[] flat = InputWire.tilt(Math.PI / 2, Math.PI);
        assertEquals(0, flat[0]);
        assertEquals(-9000, flat[1]);
        int[] diagonal = InputWire.tilt(t30, -Math.PI / 4);
        assertTrue(diagonal[0] > 0 && diagonal[1] > 0 && diagonal[0] < 3000);
        assertFalse(new InputWire.Pen(0, 99999, -99999, -1, 70000, 0).tiltX != 9000);
    }
}
