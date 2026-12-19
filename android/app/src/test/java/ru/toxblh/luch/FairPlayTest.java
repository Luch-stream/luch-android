// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * FairPlay as luch-linux airplay/fairplay.rs tests it ({@code mod vectors}: doubletake's vectors, byte for byte), and
 * the raw pair-verify of hap.rs {@code raw} against a fake device and a transcript worked out with OpenSSL.
 */
public class FairPlayTest {
    static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    static String sha256(byte[] b) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    static byte[] range(byte[] b, int from, int to) {
        return Arrays.copyOfRange(b, from, to);
    }

    /** A receiver SAP from the playfair_decrypt reference vector. */
    static byte[] referenceReceiverSap() {
        return unhex("0001cc342a5e5b1a6773c20e21b8224df862481864ef810aae2e3703c8819c23"
                + "539de5f5d749bc5b7a266c496283ce7f03937ae1f616de0c15ff338ccaffb09e"
                + "aabbe40f5d5f558fb97f1731f8f7da60a0ec6579c33ea98312c3b67135a6694f"
                + "f82305d9ba5c615fa254d2b1834583cee42d4426c835a7a5f6c8421c0da3f1c7");
    }

    /** A sender SAP from doubletake's old emulator snapshot. */
    static byte[] referenceLocalSap() {
        return unhex("0001e4e3dd688293e6fa66b95ba41768e587c65f750218ff1be21543d573cefb"
                + "087bd36e0c6363c3c8242f4abcfa6d660b801032015405eb4ab04dda7aeff38f"
                + "fb36f4cfa48f0b5d92ae363f68b45925bbe6413ab6bdc4968f548d21e67d20f"
                + "1912b6820e53f1013cde29df7350a9b9fa7c51320aea62d2949786c87642e34ba");
    }

    static byte[] testM3(int mode) {
        byte[] m3 = FairPlay.newRecord(3, 152);
        m3[12] = (byte) mode;
        for (int i = 13; i < m3.length; i++) m3[i] = (byte) (i * 7 + 3);
        return m3;
    }

    static byte[] testReceiverSap(int seed) {
        byte[] sap = new byte[128];
        sap[1] = 1;
        for (int i = 2; i < 128; i++) sap[i] = (byte) ((i * 11) ^ seed);
        return sap;
    }

    static byte[] rampMessage(int mode) {
        byte[] m = new byte[164];
        m[12] = (byte) mode;
        for (int i = 16; i < 144; i++) m[i] = (byte) (i * 5 + 7);
        return m;
    }

    static byte[] entropy() {
        byte[] e = new byte[126];
        for (int i = 0; i < 126; i++) e[i] = (byte) (i + 1);
        return e;
    }

    static byte[] localOf(byte[] entropy) {
        byte[] local = new byte[128];
        local[1] = 1;
        System.arraycopy(entropy, 0, local, 2, 126);
        return local;
    }

    static byte[] filled(int n, int v) {
        byte[] b = new byte[n];
        Arrays.fill(b, (byte) v);
        return b;
    }

    /** What a receiver does with the sender's messages (fairplay.rs {@code device::Sap}). */
    static final class DeviceSap {
        final byte[] sap = new byte[128];
        final int mode;
        byte[] m3;

        DeviceSap(int mode) {
            this.mode = mode;
            sap[1] = 1;
            System.arraycopy(Hap.random(126), 0, sap, 2, 126);
        }

        byte[] m2(byte[] m1) throws IOException {
            FairPlay.record(m1, 1, 4, "m1");
            if (m1[12] != 2 || (m1[15] & 0xff) != 0xbb) throw new IOException("m1 payload");
            byte[] m2 = FairPlay.newRecord(2, 130);
            m2[12] = 2;
            m2[13] = (byte) mode;
            System.arraycopy(FairPlay.encryptMessage(mode, sap), 0, m2, 14, 128);
            return m2;
        }

        byte[] m4(byte[] m3) throws IOException {
            FairPlay.record(m3, 3, 152, "m3");
            if (m3[12] != mode || !Arrays.equals(range(m3, 13, 16), new byte[]{(byte) 0x8f, 0x1a, (byte) 0x9c})) {
                throw new IOException("m3 head");
            }
            byte[] theirs = FairPlay.decryptMessage(m3);
            if (!Arrays.equals(range(m3, 144, 164), FairPlay.exchange(theirs, sap))) {
                throw new IOException("m3's exchange value is wrong");
            }
            this.m3 = m3.clone();
            byte[] m4 = FairPlay.newRecord(4, 20);
            System.arraycopy(m3, 144, m4, 12, 20);
            return m4;
        }

        byte[] unwrap(byte[] ekey) throws IOException {
            return FairPlay.unwrap(sap, m3, ekey);
        }
    }

    @Test
    public void primitiveVectors() {
        byte[] block = new byte[64];
        for (int i = 0; i < 64; i++) block[i] = (byte) (i * 3 + 1);
        byte[] key = new byte[16];
        for (int i = 0; i < 16; i++) key[i] = (byte) i;
        int[] words = FairPlay.md5Compress(FairPlay.wordsLe(key), block, 0, 2 /* KDF */);
        byte[] modified = new byte[16];
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) modified[4 * i + j] = (byte) (words[i] >>> (8 * j));
        }
        assertEquals("f6f728cb5a4397b675664f9291b859aa", hex(modified));
        assertEquals("75498a4e218773030e9cdf04f0c49367", hex(FairPlay.sapHash(block, 0)));
    }

    @Test
    public void sapHashCorpus() throws Exception {
        byte[] all = new byte[64 * 16];
        long state = 0x6a09e667f3bcc909L;
        for (int n = 0; n < 64; n++) {
            byte[] block = new byte[64];
            for (int i = 0; i < 64; i++) {
                state ^= state << 13;
                state ^= state >>> 7;
                state ^= state << 17;
                block[i] = (byte) state;
            }
            System.arraycopy(FairPlay.sapHash(block, 0), 0, all, n * 16, 16);
        }
        assertEquals("36ad2a7920076af59452d9f0c91e3b7d1aebc53f9143bd6819e39119d4535c92", sha256(all));
    }

    @Test
    public void messageVectors() throws IOException {
        String[][] cases = {
                {"0", "b66a3295ffa6b56e02ed1b3d67fef74b90fe148570de65e6773669126a4905d8405644cae0b2f5ed6109c099c7aea7398dac8d623fbd69b87242b374d98f89502bb5a63e29c46a8ed0e98466966191ec1e6c8675087fde21337db1c8fab4c21db824026335f6fc37e2e5b6f53357d06994bd383d6029a0aff654fb1521bcdde4", "f7dd1ccb9e745f7951a6e325d73a1f5f"},
                {"1", "0f95c6ddc8987eda18577da2db074e7c04715af8b3914a73be1b3d6c111953017ee0a39dfcab3e0d57f2f9fbd59c5e18101788c2ab8e3cbb403bcb48b53f3e5bf74f949e79fa5ca679df4bfcb33a69b1442675d03f948fe5bd0c5ffb64b73a5ab58f46d6baae097b599624147c2487991163ecffc4d966240f9526346a10fdb0", "b44ad891396f097aa309bc132f5b8889"},
                {"2", "40f18751b44d733e0aa0416401a7d3f40375fad3ce56900602578bca14660909820e6ef3a5e943cafef5370f72c52177d9b82278b414811201a3d99202bedcca26a4d1ad08bc2669f4bae6ca54b8a120d0425edb6082f51f5aecdb547bfdb319099c9ea2729ae6a1c4480827ce9991e273843cf1c7d74ebbebc2657659bcea9f", "d38cd8efecdb20f333273c4312d9b236"},
                {"3", "70a3c30edf0e1dfa1785ce4336ed547062672a47f714a0c1f89a83d95691103dfe5cf653d4cb8299793faf33fd0d4482ef5333b41ab094a90e1baf996bcf4989783f6918397fbacddaf00a2b97556dd8099841578bc5eb1444912b47298eaf356fdd6701bb3f64e725a80eb4c6f3556195de35c93e7cc703bdd24351468e9847", "769e2fe4c5ad7fbe6fd6772d00f529f4"},
        };
        for (String[] c : cases) {
            int mode = Integer.parseInt(c[0]);
            byte[] message = rampMessage(mode);
            byte[] plain = FairPlay.decryptMessage(message);
            assertEquals("mode " + mode, c[1], hex(plain));
            assertArrayEquals("mode " + mode, range(message, 16, 144), FairPlay.encryptMessage(mode, plain));
            assertEquals("mode " + mode, c[2], hex(FairPlay.wrappingKey(referenceReceiverSap(), message)));
        }
    }

    @Test
    public void keyUnwrapVector() {
        byte[] m3 = rampMessage(3);
        byte[] ekey = new byte[72];
        for (int i = 0; i < 72; i++) ekey[i] = (byte) (i * 7 + 3);
        assertEquals("903e5be94732428e9965afb262b193a4", hex(FairPlay.unwrapRaw(referenceReceiverSap(), m3, ekey)));
    }

    @Test
    public void keyWrapRoundTrip() throws IOException {
        for (int mode = 0; mode <= 3; mode++) {
            byte[] m3 = testM3(mode);
            byte[] receiver = testReceiverSap(mode);
            byte[] raw = unhex("102132435465768798a9bacbdcedfe00");
            raw[15] = (byte) mode;
            byte[] mask = new byte[16];
            for (int i = 0; i < 16; i++) mask[i] = (byte) (i + 1);
            byte[] ekey = FairPlay.wrapKey(receiver, m3, raw, mask);
            assertEquals("46504c59010201000000003c00000000", hex(range(ekey, 0, 16)));
            assertArrayEquals(new byte[]{0, 0, 0, 16}, range(ekey, 32, 36));
            assertArrayEquals(mask, range(ekey, 16, 32));
            // unwrap checks the HMAC as well.
            assertArrayEquals(raw, FairPlay.unwrap(receiver, m3, ekey));
            assertArrayEquals(raw, FairPlay.unwrapRaw(receiver, m3, ekey));
            byte[] bad = ekey.clone();
            bad[40] ^= 1;
            try {
                FairPlay.unwrap(receiver, m3, bad);
                fail("a wrong HMAC");
            } catch (IOException expected) {
                // fine
            }
        }
    }

    @Test
    public void keyWrapRejectsBadInput() {
        byte[] receiver = testReceiverSap(3);
        try {
            FairPlay.wrapKey(receiver, new byte[143], new byte[16], new byte[16]);
            fail("a short m3");
        } catch (IOException expected) {
            // fine
        }
        byte[] m3 = testM3(3);
        m3[12] = 4;
        try {
            FairPlay.wrapKey(receiver, m3, new byte[16], new byte[16]);
            fail("mode 4");
        } catch (IOException expected) {
            // fine
        }
    }

    @Test
    public void alternateMacVector() throws IOException {
        byte[] m2 = unhex("46504c5903010200000000820201cf32a25714b2524f8aa0ad7af164e37bcf4424e200047efc0ad67afcd95ded1c2730bb591b962ed63a9c4ded88ba8fc78de64d91ccfd5c7b56da88e31f5cceafc7431995a01665a54e1939d25b94db64b9e45d8d063e1e6af07e9656162b0efa404275ea5a44d9591c7256b9fbe6513898b80227721988571650942ad946688a");
        byte[] m3 = unhex("46504c590301030000000098018f1a9c5b9228300aafe0b41f28b66a62a6cd62bf84eb623273dead10b1f034a8d568126faa133f6ad5ab91acda3839817b4d9530b679fee43ac9e950f6e7aaf1381bd2d3d5198a03bf5648890d19234270a3583e4651893be09c6c75463c42e544fec9abc9f7722a2cc254364365ef91ded76b8c00f9674b08920fb9401e4be6d52a33f2f9ed6fadb672be45c3cde5ad94f3fea5b32ee4");
        byte[] raw = unhex("000102030405060708090a0b0c0d0e0f");
        byte[] mask = unhex("c853e777b9b65e7652d768d97c974f15");
        byte[] receiver = FairPlay.decryptBody(m2[13], m2, 14);
        assertArrayEquals(referenceReceiverSap(), receiver);
        byte[] ekey = FairPlay.wrapKey(receiver, m3, raw, mask);
        assertEquals("46504c59010201000000003c00000000c853e777b9b65e7652d768d97c974f15000000102a53a0008888fe26bfb1e1f825f38f50d6730059",
                hex(range(ekey, 0, 56)));
        assertEquals("2fd95dc2c23122bc77c57b983a9188c4760db322",
                hex(FairPlay.descriptor(FairPlay.decryptMessage(m3), receiver)));
    }

    @Test
    public void keyDecryptVector() {
        byte[] m3 = unhex("46504c590301030000000098018f1a9c7d0af257b31f21f5c2d2bc814c032d457835ad0b06250574bbc7ab4a58cca6eead2c911d7f3e1e7ed4c058955dff3d5ceef014387a985bdb34995015e3dfbdacc56047cb926e093b13e9fdb5e1eee317c018bbc87fc5453c7671647da686da3d564875d03f8aea9d60092de06110bc7be0c16f391c369c75344ae47f33acfcf10e63a9b58bfce215e96001c49e4be967c5067f2a");
        byte[] ekey = unhex("46504c59010201000000003c0000000088e4f82c8178c18b4751ac24b27c0c2a00000010c899dc6965c1081de6a9d966e2ba3e34548cdbc651c322db18dc22f58fe154a60aecee18");
        assertArrayEquals(new byte[]{0, 0, 0, 16}, range(ekey, 32, 36));
        assertEquals("8e1214398d46d72e7b1b8e32f80c8bf0", hex(FairPlay.unwrapRaw(referenceReceiverSap(), m3, ekey)));
    }

    @Test
    public void theStreamKeyIsMixedWithThePairingOnlyAfterOne() {
        byte[] raw = filled(16, 0xa5);
        byte[] secret = filled(32, 0x5a);
        byte[] mixed = FairPlay.sha512_16(raw, secret);
        assertArrayEquals(raw, FairPlay.streamKey(raw, null));
        assertArrayEquals(raw, FairPlay.streamKey(raw, new byte[0]));
        assertArrayEquals(mixed, FairPlay.streamKey(raw, secret));
        assertFalse(Arrays.equals(mixed, raw));
    }

    @Test
    public void tableData() throws Exception {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        all.write(FairPlayTables.FIRST_INPUT_MASK);
        for (FairPlayTables.Network t : new FairPlayTables.Network[]{FairPlayTables.FIRST_TABLES, FairPlayTables.SECOND_TABLES}) {
            for (FairPlayTables.L[] round : t.round) {
                for (FairPlayTables.L l : round) {
                    for (int v = 0; v < 256; v++) all.write(FairPlayTables.SUBSTITUTION_BASES[l.base][v ^ l.in] ^ l.out);
                }
            }
            for (FairPlayTables.L[] input : t.mix) {
                for (int v = 0; v < 256; v++) {
                    for (FairPlayTables.L l : input) all.write(FairPlayTables.MIX_BASES[l.base][v ^ l.in] ^ l.out);
                }
            }
            for (FairPlayTables.L l : t.last) {
                for (int v = 0; v < 256; v++) all.write(FairPlayTables.SUBSTITUTION_BASES[l.base][v ^ l.in] ^ l.out);
            }
        }
        assertEquals(90128, all.size());
        assertEquals("28d0986abebe30458348dfa2957aa1d52d6f3ad5a9468c5d8a9c4139b7ca2b43", sha256(all.toByteArray()));
    }

    @Test
    public void exchangeGoldenVectors() throws IOException {
        byte[] captured = unhex("46504c59030102000000008202034a114c26b77d4e2eec2c8f89fdb653b5b32d3576bc176816d110a14c3f53c08dbb936183bfdfe0a4f3c12e85216003b46f738c40c54da6c436d29d1b342d63c7b314309ae79a33bb1787709ef077cbfe4190117a3423e270fd1a2eac44da1a7934f59dc681d1b70783f228c4d077c2d495f5285c3bf8df586fc2ebfe17fb5b65");
        Object[][] cases = {
                {new byte[128], "6f627565f3e77f5b5ede91beee7baf92e4241e0b"},
                {filled(128, 0xff), "dc2cc74f2ed55484f59f95b96082f0f5c017dd17"},
                {range(captured, 14, 142), "4b911e48af23d8406368aeafbb61bfcd569e3e55"},
                {sparse(0), "9bfb9556b8659c2ac94b7ef9e587d71e159ea624"},
                {sparse(63), "150d9fa4eb456e73ba48de5779c5c996b16b3b23"},
                {sparse(64), "a167db30424ff8890d085c0f1c92b2c5cc06fc45"},
                {sparse(127), "d246ec5e7adc8118994b8df77146529486ac7caf"},
        };
        for (Object[] c : cases) {
            byte[] remote = FairPlay.decryptBody(3, (byte[]) c[0], 0);
            assertEquals(c[1], hex(FairPlay.exchange(referenceLocalSap(), remote)));
        }
    }

    private static byte[] sparse(int i) {
        byte[] p = new byte[128];
        p[i] = 0x42;
        return p;
    }

    @Test
    public void descriptorVectors() throws IOException {
        byte[] one = new byte[128];
        one[0] = 1;
        Object[][] cases = {
                {new byte[128], "7e38958ffe4ed433743919fe7eb16376afa4eb9e"},
                {one, "ea46797d726c6a9be43ffa72385ff97ce1c54f1b"},
        };
        for (Object[] c : cases) {
            byte[] remote = FairPlay.decryptBody(3, (byte[]) c[0], 0);
            assertEquals(c[1], hex(FairPlay.descriptor(referenceLocalSap(), remote)));
        }
    }

    @Test
    public void aSessionExchange() throws IOException {
        byte[] m2 = FairPlay.newRecord(2, 130);
        m2[12] = 2;
        m2[13] = 3;
        FairPlay.Sap s = new FairPlay.Sap(entropy());
        assertEquals("46504c590301010000000004020003bb", hex(s.m1()));
        byte[] m3 = s.m3(m2);
        assertEquals(164, m3.length);
        assertEquals("FPLY", new String(range(m3, 0, 4), StandardCharsets.US_ASCII));
        byte[] local = localOf(entropy());
        assertArrayEquals(local, FairPlay.decryptMessage(m3));
        byte[] remote = FairPlay.decryptBody(3, new byte[128], 0);
        assertArrayEquals(remote, s.remote);
        assertArrayEquals(FairPlay.exchange(local, remote), range(m3, 144, 164));
        byte[] raw = new byte[16];
        for (int i = 0; i < 16; i++) raw[i] = (byte) i;
        byte[] ekey = s.wrapWith(raw, filled(16, 0x5a));
        assertArrayEquals(raw, FairPlay.unwrapRaw(remote, m3, ekey));
        try {
            s.m3(range(m2, 0, 141));
            fail("a short m2");
        } catch (IOException expected) {
            // fine
        }
        for (int mode : new int[]{4, 0xff}) {
            byte[] bad = m2.clone();
            bad[13] = (byte) mode;
            try {
                s.m3(bad);
                fail("mode " + mode);
            } catch (IOException expected) {
                // fine
            }
        }
        byte[] other = new FairPlay.Sap(filled(126, 0xa5)).m3(m2);
        assertFalse(Arrays.equals(range(m3, 16, 144), range(other, 16, 144)));
    }

    @Test
    public void theReceiverPicksTheMode() throws IOException {
        byte[] receiver = new byte[128];
        receiver[1] = 1;
        for (int i = 2; i < 128; i++) receiver[i] = (byte) (i * 7 + 3);
        byte[] local = localOf(entropy());
        for (int mode = 0; mode <= 3; mode++) {
            byte[] m2 = FairPlay.newRecord(2, 130);
            m2[12] = 2;
            m2[13] = (byte) mode;
            System.arraycopy(FairPlay.encryptMessage(mode, receiver), 0, m2, 14, 128);
            FairPlay.Sap s = new FairPlay.Sap(entropy());
            byte[] m3 = s.m3(m2);
            assertEquals(mode, m3[12]);
            assertArrayEquals(local, FairPlay.decryptMessage(m3));
            assertArrayEquals(receiver, s.remote);
            assertArrayEquals(FairPlay.exchange(local, receiver), range(m3, 144, 164));
        }
    }

    @Test
    public void m4ConfirmsM3() throws IOException {
        byte[] m3 = new byte[164];
        for (int i = 144; i < 164; i++) m3[i] = (byte) i;
        byte[] m4 = FairPlay.newRecord(4, 20);
        System.arraycopy(m3, 144, m4, 12, 20);
        FairPlay.Sap s = new FairPlay.Sap(entropy());
        try {
            s.m4(m4);
            fail("m4 before m3");
        } catch (IOException expected) {
            // fine
        }
        try {
            s.wrap(new byte[16]);
            fail("a key before m3");
        } catch (IOException expected) {
            // fine
        }
        s.m3 = m3;
        s.m4(m4);
        m4[31] ^= 1;
        try {
            s.m4(m4);
            fail("a wrong m4");
        } catch (IOException expected) {
            // fine
        }
    }

    @Test
    public void aReceiverAndASenderAgree() throws IOException {
        for (int mode = 0; mode <= 3; mode++) {
            DeviceSap r = new DeviceSap(mode);
            FairPlay.Sap s = new FairPlay.Sap();
            byte[] m2 = r.m2(s.m1());
            byte[] m3 = s.m3(m2);
            byte[] m4 = r.m4(m3);
            s.m4(m4);
            byte[] raw = Hap.random(16);
            assertArrayEquals(raw, r.unwrap(s.wrap(raw)));
        }
    }

    @Test
    public void thePictureIsOneKeystreamHoweverItIsCut() throws Exception {
        byte[][] kv = FairPlay.videoKeys(filled(16, 7), 123456789L);
        byte[] key = kv[0], iv = kv[1];
        assertArrayEquals(FairPlay.sha512_16("AirPlayStreamKey123456789".getBytes(StandardCharsets.US_ASCII), filled(16, 7)), key);
        assertArrayEquals(FairPlay.sha512_16("AirPlayStreamIV123456789".getBytes(StandardCharsets.US_ASCII), filled(16, 7)), iv);
        byte[] data = new byte[1000];
        for (int i = 0; i < 1000; i++) data[i] = (byte) (i * 13);
        byte[] whole = data.clone();
        new FairPlay.Ctr(key, iv).apply(whole, 0, whole.length);
        byte[] cut = data.clone();
        FairPlay.Ctr c = new FairPlay.Ctr(key, iv);
        int at = 0;
        for (int n : new int[]{5, 11, 16, 1, 100, 300, 567}) {
            c.apply(cut, at, n);
            at += n;
        }
        assertArrayEquals(whole, cut);
        assertFalse(Arrays.equals(whole, data));
        // The counter runs over the whole block, big-endian, as Go's cipher.NewCTR.
        byte[] wrap = new byte[32];
        new FairPlay.Ctr(key, filled(16, 0xff)).apply(wrap, 0, 32);
        assertArrayEquals(FairPlay.aesEncrypt(key, new byte[16]), range(wrap, 16, 32));
        // More than one run of keystream, against the platform's CTR.
        byte[] big = new byte[5000];
        for (int i = 0; i < big.length; i++) big[i] = (byte) (i * 31);
        javax.crypto.Cipher jce = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding");
        jce.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.IvParameterSpec(iv));
        byte[] want = jce.doFinal(big);
        FairPlay.Ctr ours = new FairPlay.Ctr(key, iv);
        ours.apply(big, 0, 1023);
        ours.apply(big, 1023, 2);
        ours.apply(big, 1025, big.length - 1025);
        assertArrayEquals(want, big);
    }

    @Test
    public void videoKeysTakeTheIdUnsigned() {
        assertEquals("18446744073709551615", FairPlay.unsigned(-1L));
        assertEquals("9223372036854775808", FairPlay.unsigned(Long.MIN_VALUE));
        assertEquals("0", FairPlay.unsigned(0));
        assertArrayEquals(FairPlay.sha512_16("AirPlayStreamKey18446744073709551615".getBytes(StandardCharsets.US_ASCII), filled(16, 7)),
                FairPlay.videoKeys(filled(16, 7), -1L)[0]);
    }

    @Test
    public void soundPacketsEncryptWholeBlocksOnly() {
        byte[] key = filled(16, 3), iv = filled(16, 9);
        byte[] plain = new byte[1415];
        for (int i = 0; i < plain.length; i++) plain[i] = (byte) i;
        byte[] p = plain.clone();
        FairPlay.cbcEncrypt(key, iv, p, 0, p.length);
        assertArrayEquals(range(plain, 1408, 1415), range(p, 1408, 1415));
        assertFalse(Arrays.equals(range(plain, 0, 16), range(p, 0, 16)));
        FairPlay.cbcDecrypt(key, iv, p, 0, p.length);
        assertArrayEquals(plain, p);
        // At an offset: what is around stays as it is.
        byte[] framed = new byte[12 + 40];
        System.arraycopy(plain, 0, framed, 12, 40);
        byte[] alone = range(plain, 0, 40);
        FairPlay.cbcEncrypt(key, iv, framed, 12, 40);
        FairPlay.cbcEncrypt(key, iv, alone, 0, 40);
        assertArrayEquals(new byte[12], range(framed, 0, 12));
        assertArrayEquals(alone, range(framed, 12, 52));
    }

    // ---------- hap.rs raw: the pair-verify of the old way ----------

    /** The device's side (hap.rs {@code raw::Server::verify}), for the round trip. */
    static final class RawServer {
        final byte[] seed;
        byte[] theirs;      // the sender's Ed25519 key from pair-setup
        byte[] theirX, ourX, shared;
        byte[] secret;
        private final byte[] priv;

        RawServer(byte[] seed, byte[] priv) {
            this.seed = seed;
            this.priv = priv;
        }

        byte[] verify(byte[] body) throws IOException {
            if (body.length != 68) throw new IOException("a raw pair-verify of " + body.length + " bytes");
            if (body[0] == 1) {
                if (!Arrays.equals(range(body, 36, 68), theirs)) throw new IOException("another key");
                theirX = range(body, 4, 36);
                ourX = Hap.x25519Public(priv);
                shared = Hap.x25519(priv, theirX);
                byte[] sig = Hap.sign(seed, ourX, theirX);
                FairPlay.RawVerify.cipher(shared).apply(sig, 0, 64);
                return Hap.concat(ourX, sig);
            }
            if (body[0] == 0) {
                FairPlay.Ctr c = FairPlay.RawVerify.cipher(shared);
                c.apply(new byte[64], 0, 64);
                byte[] sig = range(body, 4, 68);
                c.apply(sig, 0, 64);
                if (!Hap.verifySignature(theirs, sig, theirX, ourX)) throw new IOException("the sender's signature is wrong");
                secret = shared;
                return new byte[0];
            }
            throw new IOException("pair-verify flags " + body[0]);
        }
    }

    static byte[] seq(int n, int from) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (from + i);
        return b;
    }

    @Test
    public void rawPairVerifyEndToEnd() throws IOException {
        byte[] ourSeed = Hap.random(32), devSeed = Hap.random(32);
        RawServer dev = new RawServer(devSeed, Hap.random(32));
        dev.theirs = Hap.seedPublic(ourSeed);
        FairPlay.RawVerify v = FairPlay.RawVerify.start(ourSeed);
        byte[] m1 = v.m1();
        assertEquals(68, m1.length);
        assertArrayEquals(new byte[]{1, 0, 0, 0}, range(m1, 0, 4));
        assertArrayEquals(Hap.seedPublic(ourSeed), range(m1, 36, 68));
        byte[][] r = v.m3(dev.verify(m1), Hap.seedPublic(devSeed));
        assertEquals(68, r[0].length);
        assertArrayEquals(new byte[4], range(r[0], 0, 4));
        assertNull(dev.secret);
        assertEquals(0, dev.verify(r[0]).length);
        assertArrayEquals(dev.secret, r[1]);

        // Another device under the same address is found out, and a short answer refused.
        RawServer other = new RawServer(Hap.random(32), Hap.random(32));
        other.theirs = Hap.seedPublic(ourSeed);
        FairPlay.RawVerify w = FairPlay.RawVerify.start(ourSeed);
        try {
            w.m3(other.verify(w.m1()), Hap.seedPublic(devSeed));
            fail("another device");
        } catch (IOException e) {
            assertEquals("the device's pair-verify signature does not match its key", e.getMessage());
        }
        try {
            FairPlay.RawVerify.start(ourSeed).m3(new byte[95], Hap.seedPublic(devSeed));
            fail("a short answer");
        } catch (IOException e) {
            assertEquals("its pair-verify answer is 95 bytes, not 96", e.getMessage());
        }
    }

    /**
     * A whole transcript with fixed keys, worked out apart from this code with OpenSSL 4.0 ({@code pkeyutl -derive}
     * for X25519, {@code pkeyutl -sign -rawin} for Ed25519, {@code dgst -sha512}, {@code enc -aes-128-ctr}): our seed
     * 00..1f, our X25519 key 20..3f, the device's seed 40..5f, its X25519 key 60..7f.
     */
    @Test
    public void rawPairVerifyTranscript() throws IOException {
        byte[] ourSeed = seq(32, 0x00), ourX = seq(32, 0x20), devSeed = seq(32, 0x40);
        FairPlay.RawVerify v = new FairPlay.RawVerify(ourSeed, ourX);
        assertEquals(RAW_M1, hex(v.m1()));
        byte[][] r = v.m3(unhex(RAW_M2), Hap.seedPublic(devSeed));
        assertEquals(RAW_M3, hex(r[0]));
        assertEquals(RAW_SHARED, hex(r[1]));
        assertTrue(r[1].length == 32);
    }

    static final String RAW_M1 = "01000000358072d6365880d1aeea329adf9121383851ed21a28e3b75e965d0d2cd16"
            + "625403a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8";
    static final String RAW_M2 = "675dd574ed7789310b3d2e7681f3790b466c773b1521fecf36577958371ea52f7b6fe9488c4ed7181879b4c8f231bbd9"
            + "f1552af07e8e55c2673a5396b2254a4e3140fa9c37d727e74cee64fa7ee43005d487fc1cdec7741a676cfb7598b811f8";
    static final String RAW_M3 = "00000000b48f71ffffc0a313a06ce1c21715c9e243d8d3b29ca3a182621361629042"
            + "e0eb0815fb6e92a1b9a68d227d5000f2b6d42ded97e05a01a4b73d53a802463c83e4";
    static final String RAW_SHARED = "7c79d7b5f31b9aac367477f5f7c7a68b"
            + "5c44cac28ed5c902a59ec48c02956a6a";
}
