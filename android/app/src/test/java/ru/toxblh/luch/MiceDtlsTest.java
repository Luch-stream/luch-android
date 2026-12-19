// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** MS-MICE's DTLS as luchd's wfd/dtls.rs tests hold it: the PRF's vector, handshakes both ways, bounded reassembly. */
public class MiceDtlsTest {
    private static byte[] b(int... v) {
        byte[] o = new byte[v.length];
        for (int i = 0; i < v.length; i++) o[i] = (byte) v[i];
        return o;
    }

    /** RFC 5246's PRF with SHA-256, against the vector circulated on the TLS list (and in luchd's and Go's tests). */
    @Test
    public void thePrfMatchesItsTestVector() {
        byte[] secret = b(0x9b, 0xbe, 0x43, 0x6b, 0xa9, 0x40, 0xf0, 0x17, 0xb1, 0x76, 0x52, 0x84, 0x9a, 0x71, 0xdb, 0x35);
        byte[] seed = b(0xa0, 0xba, 0x9f, 0x93, 0x6c, 0xda, 0x31, 0x18, 0x27, 0xa6, 0xf7, 0x96, 0xff, 0xd5, 0x19, 0x8c);
        byte[] out = MiceDtls.prf(secret, "test label".getBytes(StandardCharsets.US_ASCII), seed, 100);
        assertArrayEquals(b(0xe3, 0xf2, 0x29, 0xba, 0x72, 0x7b, 0xe1, 0x7b, 0x8d, 0x12, 0x26, 0x20, 0x55, 0x7c, 0xd4, 0x53),
                Arrays.copyOf(out, 16));
        assertEquals(100, out.length);
    }

    static MiceDtls.Session[] run(boolean askCert) throws IOException {
        MiceDtls.Client c = new MiceDtls.Client("Linux Laptop");
        MiceDtlsServer s = new MiceDtlsServer(askCert);
        byte[] toServer = c.hello();
        for (int i = 0; i < 6; i++) {
            List<byte[]> back = s.handle(toServer);
            ByteArrayOutputStream next = new ByteArrayOutputStream();
            for (byte[] d : back) {
                for (byte[] o : c.handle(d)) next.write(o, 0, o.length);
                if (c.session() != null) return new MiceDtls.Session[] {c.session(), s.done};
            }
            toServer = next.toByteArray();
        }
        fail("the handshake did not end");
        return null;
    }

    @Test
    public void aHandshakeWithACookieAgreesOnKeysBothWays() throws Exception {
        for (boolean askCert : new boolean[] {false, true}) {
            MiceDtls.Session[] cs = run(askCert);
            MiceDtls.Session c = cs[0], s = cs[1];
            assertNotNull(s);
            byte[] label = "EXPORTER-test".getBytes(StandardCharsets.US_ASCII);
            assertArrayEquals(c.export(label, 32), s.export(label, 32));
            byte[] sealed = c.seal("source ready".getBytes(StandardCharsets.US_ASCII));
            assertFalse(new String(sealed, StandardCharsets.ISO_8859_1).contains("source ready"));
            assertArrayEquals("source ready".getBytes(StandardCharsets.US_ASCII), s.open(sealed));
            byte[] back = s.seal("pin response".getBytes(StandardCharsets.US_ASCII));
            assertArrayEquals("pin response".getBytes(StandardCharsets.US_ASCII), c.open(back));
            byte[] broken = back.clone();
            broken[broken.length - 1] ^= 1;
            try {
                c.open(broken);
                fail("a broken record opened");
            } catch (IOException expected) {
                // refused
            }
        }
    }

    @Test
    public void aSinkWithAWrongSignatureIsRefused() throws Exception {
        MiceDtls.Client c = new MiceDtls.Client("Linux Laptop");
        MiceDtlsServer s = new MiceDtlsServer(false);
        List<byte[]> hv = s.handle(c.hello());
        List<byte[]> again = c.handle(hv.get(0));
        byte[] d = s.handle(again.get(0)).get(0);
        // the last byte of the ServerKeyExchange's signature sits just before ServerHelloDone's record
        int doneRecord = d.length - 13 - 12;
        d[doneRecord - 1] ^= 0x55;
        try {
            c.handle(d);
            fail("a wrong signature taken");
        } catch (IOException expected) {
            // refused
        }
    }

    @Test
    public void aCertificateKeyIsFound() throws Exception {
        MiceDtls.Identity id = new MiceDtls.Identity("Linux Laptop");
        byte[][] k = MiceDtls.certKey(id.cert);
        assertArrayEquals(MiceDtls.OID_EC, k[0]);
        assertEquals(65, k[1].length);
        byte[] sig = id.sign("hello".getBytes(StandardCharsets.US_ASCII));
        MiceDtls.verify(id.cert, MiceDtls.ECDSA_SHA256, "hello".getBytes(StandardCharsets.US_ASCII), sig);
        try {
            MiceDtls.verify(id.cert, MiceDtls.ECDSA_SHA256, "hellp".getBytes(StandardCharsets.US_ASCII), sig);
            fail("a wrong message verified");
        } catch (IOException expected) {
            // refused
        }
        // the platform reads our certificate as one too
        java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(new java.io.ByteArrayInputStream(id.cert)).verify(id.key.getPublic());
    }

    @Test
    public void aCertificateLengthOfManyBytesIsRefusedNotWrapped() throws Exception {
        MiceDtls.Identity id = new MiceDtls.Identity("Linux Laptop");
        int at = -1;
        for (int i = 0; i + 4 <= id.cert.length; i++) {
            if (id.cert[i] == 0x03 && id.cert[i + 1] == 0x42 && id.cert[i + 2] == 0 && id.cert[i + 3] == 4) {
                at = i;
                break;
            }
        }
        assertTrue(at > 0);
        ByteArrayOutputStream der = new ByteArrayOutputStream();
        der.write(id.cert, 0, at + 1);
        der.write(0x88);
        for (int i = 0; i < 8; i++) der.write(0xff);
        der.write(id.cert, at + 2, id.cert.length - at - 2);
        try {
            MiceDtls.certKey(der.toByteArray());
            fail("a length of 8 bytes taken");
        } catch (IOException expected) {
            // refused
        }
        der = new ByteArrayOutputStream();
        der.write(id.cert, 0, at + 1);
        der.write(b(0x84, 0, 0, 0, 0x42), 0, 5);
        der.write(id.cert, at + 2, id.cert.length - at - 2);
        assertEquals(65, MiceDtls.certKey(der.toByteArray())[1].length);
    }

    private static byte[] fragment(int ht, int len, int seq, int off, byte[] frag) {
        byte[] body = MiceDtls.cat(MiceDtls.Layer.header(ht, len, seq, off, frag.length), frag);
        return MiceDtls.cat(b(MiceDtls.CT_HANDSHAKE, 0xfe, 0xfd, 0, 0, 0, 0, 0, 0, 0, 0), MiceDtls.u16(body.length), body);
    }

    @Test
    public void handshakeFragmentsAreBounded() throws Exception {
        List<byte[]> app = new ArrayList<>();
        MiceDtls.Layer l = new MiceDtls.Layer();
        assertTrue(l.takeIn(fragment(1, 10, 0, 0, b(1, 2)), app).isEmpty());
        try {
            l.takeIn(fragment(1, 1000, 0, 900, b(3, 4)), app);
            fail("a larger length taken");
        } catch (IOException expected) {
            // refused
        }
        try {
            l.takeIn(fragment(2, 10, 0, 2, b(3, 4)), app);
            fail("another type taken");
        } catch (IOException expected) {
            // refused
        }
        l = new MiceDtls.Layer();
        try {
            l.takeIn(fragment(1, 0xffffff, 0, 0, b(1)), app);
            fail("16 MB made room for");
        } catch (IOException expected) {
            // refused
        }
        assertTrue(l.partial.isEmpty());
        l = new MiceDtls.Layer();
        for (int seq = 0; seq < 1000; seq++) l.takeIn(fragment(1, 1000, seq + 1, 0, b(1)), app);
        assertTrue(l.partial.size() <= MiceDtls.WINDOW);
        l = new MiceDtls.Layer();
        assertTrue(l.takeIn(fragment(1, 4, 0, 2, b(3, 4)), app).isEmpty());
        List<Object[]> done = l.takeIn(fragment(1, 4, 0, 0, b(1, 2)), app);
        assertEquals(1, done.size());
        byte[] m = (byte[]) done.get(0)[1];
        assertArrayEquals(b(1, 2, 3, 4), Arrays.copyOfRange(m, 12, m.length));
    }
}
