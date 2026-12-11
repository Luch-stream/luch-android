// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * AirPlay 2's pairing crypto against its standards' vectors, as luchd's srp.rs, hap.rs and tlv.rs tests and the Mac's
 * AirPlayCryptoTests: RFC 5054's SRP, RFC 8439's ChaCha20-Poly1305, HKDF-SHA512, RFC 7748's X25519, RFC 8032's
 * Ed25519, TLV8 as pyatv writes it, and whole pairings against the TV's side (HapDevice).
 */
public class HapTest {
    static byte[] hex(String s) {
        String d = s.replaceAll("\\s", "");
        byte[] b = new byte[d.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(d.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 0xFF));
        return s.toString();
    }

    private static BigInteger n(String s) {
        return new BigInteger(s.replaceAll("\\s", ""), 16);
    }

    /** RFC 5054 appendix B: the 1024-bit group with SHA-1, I = "alice", P = "password123". */
    @Test
    public void srpIsRfc5054s() throws IOException {
        Srp.Group g = new Srp.Group(n("EEAF0AB9 ADB38DD6 9C33F80A FA8FC5E8 60726187 75FF3C0B 9EA2314C 9C256576 D674DF74"
                + "96EA81D3 383B4813 D692C6E0 E0D5D8E2 50B98BE4 8E495C1D 6089DAD1 5DC7D7B4 6154D6B6 CE8EF4AD 69B15D49"
                + "82559B29 7BCF1885 C529F566 660E57EC 68EDBC3C 05726CC0 2FD4CBF4 976EAA9A FD5138FE 8376435B 9FC61D2F"
                + "C0EB06E3"), BigInteger.valueOf(2), "SHA-1");
        byte[] salt = Srp.bytes(n("BEB25379 D1A8581E B5A72767 3A2441EE"));
        byte[] pw = "password123".getBytes(StandardCharsets.UTF_8);
        assertEquals(n("7556AA04 5AEF2CDD 07ABAF0F 665C3E81 8913186F"), g.k());
        assertEquals(n("94B7555A ABE9127C C58CCF49 93DB6CF8 4D16C124"), g.x(salt, "alice", pw));
        BigInteger a = n("60975527 035CF2AD 1989806F 0407210B C81EDC04 E2762A56 AFD529DD DA2D4393");
        BigInteger b = n("E487CB59 D31AC550 471E81F0 0F6928E0 1DDA08E9 74A004F4 9E61F5D1 05284D20");
        BigInteger bigA = n("61D5E490 F6F1B795 47B0704C 436F523D D0E560F0 C64115BB 72557EC4 4352E890 3211C046 92272D8B"
                + "2D1A5358 A2CF1B6E 0BFCF99F 921530EC 8E393561 79EAE45E 42BA92AE ACED8251 71E1E8B9 AF6D9C03 E1327F44"
                + "BE087EF0 6530E69F 66615261 EEF54073 CA11CF58 58F0EDFD FE15EFEA B349EF5D 76988A36 72FAC47B 0769447B");
        BigInteger bigB = n("BD0C6151 2C692C0C B6D041FA 01BB152D 4916A1E7 7AF46AE1 05393011 BAF38964 DC46A067 0DD125B9"
                + "5A981652 236F99D9 B681CBF8 7837EC99 6C6DA044 53728610 D0C6DDB5 8B318885 D7D82C7F 8DEB75CE 7BD4FBAA"
                + "37089E6F 9C6059F3 88838E7A 00030B33 1EB76840 910440B1 B27AAEAE EB4012B7 D7665238 A8E3FB00 4B117B58");
        BigInteger s = n("B0DC82BA BCF30674 AE450C02 87745E79 90A3381F 63B387AA F271A10D 233861E3 59B48220 F7C4693C"
                + "9AE12B0A 6F67809F 0876E2D0 13800D6C 41BB59B6 D5979B5C 00A172B4 A2A5903A 0BDCAF8A 709585EB 2AFAFA8F"
                + "3499B200 210DCC1F 10EB3394 3CD67FC8 8A2F39A4 BE5BEC4E C0A3212D C346D7E4 74B29EDE 8A469FFE CA686E5A");
        assertEquals(bigA, g.g.modPow(a, g.n));
        assertEquals(n("CE38B959 3487DA98 554ED47D 70A7AE5F 462EF019"), g.u(bigA, bigB));
        HapDevice.SrpServer server = new HapDevice.SrpServer(g, "alice", pw, salt, Srp.bytes(b));
        assertArrayEquals(Srp.bytes(bigB), server.bPub);
        Srp.Client c = new Srp.Client(g, "alice", pw, salt, Srp.bytes(bigB), Srp.bytes(a));
        assertArrayEquals("the premaster secret is RFC 5054's", g.h(Srp.bytes(s)), c.key);
        byte[][] v = server.verify(g, "alice", c.aPub, c.m1);
        assertNotNull(v);
        assertArrayEquals(c.key, v[0]);
        assertTrue(c.check(v[1]));
    }

    @Test
    public void aWrongCodeIsFoundOutOnBothSides() throws IOException {
        Srp.Group g = Srp.group3072();
        byte[] salt = new byte[16];
        Arrays.fill(salt, (byte) 3);
        byte[] b = new byte[32], a = new byte[32];
        Arrays.fill(b, (byte) 0x42);
        Arrays.fill(a, (byte) 0x17);
        HapDevice.SrpServer server = new HapDevice.SrpServer(g, Hap.USER, Hap.TRANSIENT_CODE, salt, b);
        Srp.Client ok = new Srp.Client(g, Hap.USER, Hap.TRANSIENT_CODE, salt, server.bPub, a);
        byte[][] v = server.verify(g, Hap.USER, ok.aPub, ok.m1);
        assertEquals(64, v[0].length);
        assertTrue(ok.check(v[1]));
        Srp.Client wrong = new Srp.Client(g, Hap.USER, "1234".getBytes(StandardCharsets.US_ASCII), salt, server.bPub, a);
        assertNull(server.verify(g, Hap.USER, wrong.aPub, wrong.m1));
        assertFalse(wrong.check(v[1]));
        try {
            new Srp.Client(g, Hap.USER, Hap.TRANSIENT_CODE, salt, Srp.bytes(g.n), new byte[]{1});
            fail("B = N is refused");
        } catch (IOException expected) {
            // a key that is 0 mod N
        }
    }

    /** RFC 8439 2.8.2 through the cipher with the RFC's nonce, and our 4+8 layout around it. */
    @Test
    public void chacha20Poly1305IsRfc8439s() throws Exception {
        byte[] k = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f");
        byte[] text = ("Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, "
                + "sunscreen would be it.").getBytes(StandardCharsets.US_ASCII);
        ChaCha20Poly1305 c = new ChaCha20Poly1305();
        c.init(true, new AEADParameters(new KeyParameter(k), 128, hex("070000004041424344454647"),
                hex("50515253c0c1c2c3c4c5c6c7")));
        byte[] out = new byte[c.getOutputSize(text.length)];
        int n = c.processBytes(text, 0, text.length, out, 0);
        c.doFinal(out, n);
        assertEquals("d31a8d34648e60db7b86afbc53ef7ec2", hex(Arrays.copyOf(out, 16)));
        assertEquals("1ae10b594f09e26a7e902ecbd0600691", hex(Arrays.copyOfRange(out, text.length, text.length + 16)));
        byte[] sealed = Hap.seal(k, Hap.label("PV-Msg02"), new byte[0], "hi".getBytes(StandardCharsets.US_ASCII));
        assertEquals("hi", new String(Hap.open(k, Hap.label("PV-Msg02"), new byte[0], sealed), StandardCharsets.US_ASCII));
        try {
            Hap.open(k, Hap.label("PV-Msg03"), new byte[0], sealed);
            fail("another nonce does not open it");
        } catch (IOException expected) {
            // the tag does not match
        }
        // Our nonce: four zero bytes, then the 8 given (as RFC 8439's own nonce would be 07000000 + 8).
        assertEquals("000000004041424344454647", hex(Hap.nonce8(hex("4041424344454647"))));
        assertEquals("0100000000000000", hex(Hap.counter(1)));
    }

    /** HKDF-SHA512 of RFC 5869's test case 1 inputs, worked out with Python's hmac and hashlib (luchd's vector). */
    @Test
    public void hkdfSha512() {
        org.bouncycastle.crypto.generators.HKDFBytesGenerator g =
                new org.bouncycastle.crypto.generators.HKDFBytesGenerator(new org.bouncycastle.crypto.digests.SHA512Digest());
        byte[] ikm = new byte[22];
        Arrays.fill(ikm, (byte) 0x0b);
        g.init(new org.bouncycastle.crypto.params.HKDFParameters(ikm, hex("000102030405060708090a0b0c"),
                hex("f0f1f2f3f4f5f6f7f8f9")));
        byte[] out = new byte[32];
        g.generateBytes(out, 0, 32);
        assertEquals("832390086cda71fb47625bb5ceb168e4c8e26a1a16ed34d9fc7fe92c14815793", hex(out));
    }

    /** RFC 7748 6.1: Alice's and Bob's keys and their shared secret; a low-order key is refused. */
    @Test
    public void x25519IsRfc7748s() throws IOException {
        byte[] alice = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        byte[] bob = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb");
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", hex(Hap.x25519Public(alice)));
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", hex(Hap.x25519Public(bob)));
        assertEquals("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742",
                hex(Hap.x25519(alice, Hap.x25519Public(bob))));
        try {
            Hap.x25519(alice, new byte[32]);
            fail("the zero point gives a zero secret");
        } catch (IOException expected) {
            // refused
        }
    }

    /** RFC 8032 7.1, tests 1 and 2. */
    @Test
    public void ed25519IsRfc8032s() {
        byte[] seed1 = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", hex(Hap.seedPublic(seed1)));
        assertEquals("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46b"
                + "d25bf5f0595bbe24655141438e7a100b", hex(Hap.sign(seed1)));
        byte[] seed2 = hex("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb");
        byte[] sig2 = Hap.sign(seed2, new byte[]{0x72});
        assertEquals("92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c"
                + "387b2eaeb4302aeeb00d291612bb0c00", hex(sig2));
        assertTrue(Hap.verifySignature(Hap.seedPublic(seed2), sig2, new byte[]{0x72}));
        assertFalse(Hap.verifySignature(Hap.seedPublic(seed2), sig2, new byte[]{0x73}));
        assertFalse(Hap.verifySignature(Hap.seedPublic(seed1), sig2, new byte[]{0x72}));
        assertFalse(Hap.verifySignature(new byte[31], sig2, new byte[]{0x72}));
    }

    @Test
    public void tlv8SplitsAndJoinsLongValues() throws IOException {
        byte[] key = new byte[384];
        Arrays.fill(key, (byte) 0x5a);
        byte[] b = Tlv8.write(Tlv8.item(Tlv8.STATE, 1), Tlv8.item(Tlv8.PUBLIC_KEY, key), Tlv8.item(Tlv8.PROOF, new byte[64]));
        // As pyatv's write_tlv: 06 01 01, then 03 ff (255 bytes), 03 81 (129 bytes), then 04 40.
        assertEquals("06010103ff", hex(Arrays.copyOf(b, 5)));
        assertEquals("0381", hex(Arrays.copyOfRange(b, 5 + 255, 5 + 257)));
        assertEquals(3 + 2 + 255 + 2 + 129 + 2 + 64, b.length);
        List<Tlv8.Item> items = Tlv8.read(b);
        assertArrayEquals(new byte[]{1}, Tlv8.get(items, Tlv8.STATE));
        assertArrayEquals(key, Tlv8.get(items, Tlv8.PUBLIC_KEY));
        assertEquals(64, Tlv8.get(items, Tlv8.PROOF).length);
        try {
            Tlv8.read(new byte[]{6, 2, 1});
            fail("cut short");
        } catch (IOException expected) {
            // refused
        }
        assertEquals("two short values of one type stay two", 2, Tlv8.read(new byte[]{1, 1, 7, 1, 1, 8}).size());
        // A value of exactly 255 bytes followed by an item of its type is read as one value, as luchd and pyatv read it.
        assertEquals(256, Tlv8.read(Tlv8.write(Tlv8.item(1, new byte[255]), Tlv8.item(1, new byte[]{1}))).get(0).value.length);
        assertEquals("0700", hex(Tlv8.write(Tlv8.item(7, new byte[0]))));
    }

    @Test
    public void theChannelSealsInBlocksAndOpensInAnyPieces() throws IOException {
        byte[] secret = new byte[64];
        Arrays.fill(secret, (byte) 9);
        Hap.Channel us = Hap.Channel.control(secret, false), dev = Hap.Channel.control(secret, true);
        byte[] msg = new byte[3000];
        for (int i = 0; i < msg.length; i++) msg[i] = (byte) i;
        byte[] sealed = us.seal(msg);
        assertEquals(3000 + 3 * (2 + 16), sealed.length);
        assertEquals("1024, little endian", "0004", hex(Arrays.copyOf(sealed, 2)));
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        for (int i = 0; i < sealed.length; i += 7) {
            byte[] o = dev.open(sealed, i, Math.min(7, sealed.length - i));
            got.write(o, 0, o.length);
        }
        assertArrayEquals(msg, got.toByteArray());
        byte[] ok = "RTSP/1.0 200 OK\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] back = dev.seal(ok);
        assertArrayEquals(ok, us.open(back, 0, back.length));
        byte[] again = us.seal(new byte[]{0x78});
        assertArrayEquals(new byte[]{0x78}, dev.open(again, 0, again.length));
        byte[] tampered = us.seal(new byte[]{0x79});
        tampered[3] ^= 1;
        try {
            dev.open(tampered, 0, tampered.length);
            fail("a tampered block does not open");
        } catch (IOException expected) {
            // refused
        }
        // The events connection: the device writes with "Events-Write", which the sender reads.
        Hap.Channel evUs = Hap.Channel.events(secret, false), evDev = Hap.Channel.events(secret, true);
        byte[] e = evDev.seal(ok);
        assertArrayEquals(ok, evUs.open(e, 0, e.length));
    }

    @Test
    public void transientAndCodePairingsEndToEnd() throws IOException {
        byte[] devId = HapDevice.ascii("A2:8C:C9:00:40:60"), devSeed = Hap.random(32);
        byte[] code = HapDevice.ascii("1234");
        // Transient: M1-M4, both sides with the same secret.
        HapDevice.SetupServer server = new HapDevice.SetupServer(code, devId, devSeed);
        Hap.Setup setup = new Hap.Setup(server.step(Hap.setupM1(true)), Hap.TRANSIENT_CODE);
        byte[] secret = setup.m4(server.step(setup.m3));
        assertTrue(server.transientOnly);
        assertArrayEquals(server.key, secret);

        // With a code: M1-M6 and a pairing, then pair-verify with it.
        server = new HapDevice.SetupServer(code, devId, devSeed);
        setup = new Hap.Setup(server.step(Hap.setupM1(false)), code);
        setup.m4(server.step(setup.m3));
        Hap.Identity us = Hap.Identity.fresh();
        Hap.Pairing p = setup.m6(server.step(setup.m5(us)), us);
        assertArrayEquals(Hap.seedPublic(devSeed), p.theirKey);
        assertArrayEquals(devId, p.theirId);
        assertArrayEquals(us.id.getBytes(StandardCharsets.UTF_8), server.paired.id);
        assertArrayEquals(Hap.seedPublic(us.seed), server.paired.key);
        List<HapDevice.Controller> known = HapDevice.list(server.paired);

        HapDevice.VerifyServer vs = new HapDevice.VerifyServer(devId, devSeed);
        Hap.Verify v = new Hap.Verify();
        byte[][] m3 = v.m3(vs.step(v.m1, known), p);
        Hap.Verify.m4(vs.step(m3[0], known));
        assertArrayEquals(vs.secret, m3[1]);

        // A wrong code: the TV says so at M4, in words.
        server = new HapDevice.SetupServer(code, devId, devSeed);
        setup = new Hap.Setup(server.step(Hap.setupM1(false)), HapDevice.ascii("9999"));
        try {
            setup.m4(server.step(setup.m3));
            fail("a wrong code");
        } catch (Hap.Refusal r) {
            assertEquals(Tlv8.ERR_AUTHENTICATION, r.code);
            assertEquals("the code or password is wrong", r.getMessage());
            assertFalse(r.lockedOut());
        }
        // A TV that locks out after wrong codes says so at M2.
        server = new HapDevice.SetupServer(code, devId, devSeed);
        server.refuseWith = Tlv8.ERR_BACKOFF;
        try {
            new Hap.Setup(server.step(Hap.setupM1(false)), code);
            fail("locked out");
        } catch (Hap.Refusal r) {
            assertTrue(r.lockedOut());
        }

        // A TV that forgot us refuses pair-verify; another TV under the same id is found out.
        vs = new HapDevice.VerifyServer(devId, devSeed);
        v = new Hap.Verify();
        m3 = v.m3(vs.step(v.m1, known), p);
        try {
            Hap.Verify.m4(vs.step(m3[0], HapDevice.list()));
            fail("forgotten");
        } catch (Hap.Unpaired expected) {
            // pair again
        }
        HapDevice.VerifyServer other = new HapDevice.VerifyServer(devId, Hap.random(32));
        v = new Hap.Verify();
        try {
            v.m3(other.step(v.m1, known), p);
            fail("another TV");
        } catch (Hap.Unpaired expected) {
            // its signature is not the paired key's
        }
    }
}
