// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * DTLS 1.2 (RFC 6347) for MS-MICE's security handshake: the datagrams travel in SECURITY_HANDSHAKE messages on the
 * 7250 connection, not over UDP, so there is no loss to recover from and no retransmission here. Sans I/O: each call
 * takes the datagram that came and gives the ones to send. luchd's wfd/dtls.rs, with the platform's crypto (JCA).
 *
 * MS-MICE names DTLS but no cipher suite; we offer ECDHE with ECDSA or RSA and AES-128-GCM (RFC 5289). Nobody's
 * certificate is trusted: both are self-signed, and the person's PIN is what proves the sink (MS-MICE 3.1.5.6). The
 * spec does not say how its key protects RTP, so the stream itself goes as without a PIN. Plain Java.
 */
final class MiceDtls {
    static final byte[] VERSION = {(byte) 0xfe, (byte) 0xfd};
    static final int CT_CCS = 20, CT_ALERT = 21, CT_HANDSHAKE = 22, CT_APP = 23;
    static final int HT_CLIENT_HELLO = 1, HT_SERVER_HELLO = 2, HT_HELLO_VERIFY = 3, HT_CERTIFICATE = 11,
            HT_SERVER_KEY_EXCHANGE = 12, HT_CERTIFICATE_REQUEST = 13, HT_SERVER_HELLO_DONE = 14,
            HT_CERTIFICATE_VERIFY = 15, HT_CLIENT_KEY_EXCHANGE = 16, HT_FINISHED = 20;
    static final int ECDHE_ECDSA_AES128_GCM = 0xc02b, ECDHE_RSA_AES128_GCM = 0xc02f, SECP256R1 = 23,
            ECDSA_SHA256 = 0x0403, RSA_PKCS1_SHA256 = 0x0401, RSA_PSS_SHA256 = 0x0804;
    /** The largest handshake message taken; how far past the next message a fragment may be and still be kept. */
    static final int MAX_MESSAGE = 64 * 1024, WINDOW = 8;
    static final byte[] OID_EC = {0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01},
            OID_RSA = {0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01};

    private MiceDtls() {
    }

    // ---------- bytes ----------

    static int u16(byte[] b, int at) throws IOException {
        if (at < 0 || at + 2 > b.length) throw new IOException("DTLS: cut short");
        return ((b[at] & 0xff) << 8) | (b[at + 1] & 0xff);
    }

    static int u24(byte[] b, int at) throws IOException {
        if (at < 0 || at + 3 > b.length) throw new IOException("DTLS: cut short");
        return ((b[at] & 0xff) << 16) | ((b[at + 1] & 0xff) << 8) | (b[at + 2] & 0xff);
    }

    static byte[] u24(int n) {
        return new byte[] {(byte) (n >> 16), (byte) (n >> 8), (byte) n};
    }

    static byte[] u16(int n) {
        return new byte[] {(byte) (n >> 8), (byte) n};
    }

    /** A length-prefixed vector at {@code at}: its bytes and where it ends. */
    static Object[] vec(byte[] b, int at, int w) throws IOException {
        int n;
        if (w == 1) {
            if (at >= b.length) throw new IOException("DTLS: cut short");
            n = b[at] & 0xff;
        } else {
            n = w == 2 ? u16(b, at) : u24(b, at);
        }
        if (at + w + n > b.length) throw new IOException("DTLS: a vector past its message");
        return new Object[] {Arrays.copyOfRange(b, at + w, at + w + n), at + w + n};
    }

    static void putVec(ByteArrayOutputStream out, int w, byte[] v) {
        if (w == 1) out.write(v.length);
        else if (w == 2) out.write(u16(v.length), 0, 2);
        else out.write(u24(v.length), 0, 3);
        out.write(v, 0, v.length);
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    // ---------- the key schedule ----------

    private static byte[] hmac(byte[] key, byte[] msg) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            // an empty key is HMAC's zero padding: the same as 64 zero bytes (SecretKeySpec takes no empty key)
            m.init(new SecretKeySpec(key.length == 0 ? new byte[64] : key, "HmacSHA256"));
            return m.doFinal(msg);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** TLS 1.2's PRF with SHA-256 (RFC 5246 5). */
    static byte[] prf(byte[] secret, byte[] label, byte[] seed, int len) {
        byte[] ls = cat(label, seed);
        byte[] a = hmac(secret, ls);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (out.size() < len) {
            byte[] r = hmac(secret, cat(a, ls));
            out.write(r, 0, r.length);
            a = hmac(secret, a);
        }
        return Arrays.copyOf(out.toByteArray(), len);
    }

    static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One direction's record protection: AES-128-GCM with the explicit nonce as epoch and sequence (RFC 5288 3). */
    static final class Gcm {
        private final byte[] key, salt;

        Gcm(byte[] key, byte[] salt) {
            this.key = key;
            this.salt = salt;
        }

        private static byte[] aad(byte[] es, int ct, int len) {
            return cat(es, new byte[] {(byte) ct}, VERSION, u16(len));
        }

        private byte[] nonce(byte[] es) {
            return cat(salt, es);
        }

        byte[] seal(byte[] es, int ct, byte[] plain) {
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce(es)));
                c.updateAAD(aad(es, ct, plain.length));
                return cat(es, c.doFinal(plain));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        byte[] open(byte[] es, int ct, byte[] body) throws IOException {
            if (body.length < 8 + 16) throw new IOException("DTLS: a sealed record too short");
            byte[] explicit = Arrays.copyOf(body, 8);
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce(explicit)));
                c.updateAAD(aad(es, ct, body.length - 8 - 16));
                return c.doFinal(body, 8, body.length - 8);
            } catch (GeneralSecurityException e) {
                throw new IOException("DTLS: a record that does not decrypt");
            }
        }
    }

    /** The keys of both directions from the master secret (RFC 5246 6.3): the client's write, then the server's. */
    static Gcm[] keys(byte[] master, byte[] clientRandom, byte[] serverRandom) {
        byte[] kb = prf(master, "key expansion".getBytes(StandardCharsets.US_ASCII), cat(serverRandom, clientRandom), 40);
        return new Gcm[] {new Gcm(Arrays.copyOfRange(kb, 0, 16), Arrays.copyOfRange(kb, 32, 36)),
                new Gcm(Arrays.copyOfRange(kb, 16, 32), Arrays.copyOfRange(kb, 36, 40))};
    }

    static byte[] masterSecret(byte[] pms, byte[] clientRandom, byte[] serverRandom) {
        return prf(pms, "master secret".getBytes(StandardCharsets.US_ASCII), cat(clientRandom, serverRandom), 48);
    }

    // ---------- records and reassembly ----------

    /** Each record of a datagram, whole: a key exchange must be taken before the sealed record after it is read. */
    static List<byte[]> split(byte[] d) throws IOException {
        List<byte[]> out = new ArrayList<>();
        int at = 0;
        while (at < d.length) {
            int len = u16(d, at + 11);
            int end = at + 13 + len;
            if (end > d.length) throw new IOException("DTLS: a record past its datagram");
            out.add(Arrays.copyOfRange(d, at, end));
            at = end;
        }
        return out;
    }

    /** Both sides' common state: sequence numbers, the transcript, reassembly, and the keys once agreed. */
    static final class Layer {
        int writeEpoch;
        final long[] writeSeq = new long[2];
        int readEpoch, sendMsgSeq, nextMsgSeq;
        /** message_seq -> {type, length, bytes, which bytes are in}. */
        final TreeMap<Integer, Object[]> partial = new TreeMap<>();
        ByteArrayOutputStream transcript = new ByteArrayOutputStream();
        Gcm write, read;
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        byte[] es() {
            long s = writeSeq[writeEpoch]++;
            byte[] es = new byte[8];
            es[0] = (byte) (writeEpoch >> 8);
            es[1] = (byte) writeEpoch;
            for (int i = 0; i < 6; i++) es[2 + i] = (byte) (s >> (8 * (5 - i)));
            return es;
        }

        /** A record onto the datagram being built, sealed once the epoch is 1. */
        void record(int ct, byte[] plain) {
            byte[] es = es();
            byte[] body = write != null && writeEpoch == 1 ? write.seal(es, ct, plain) : plain;
            out.write(ct);
            out.write(VERSION, 0, 2);
            out.write(es, 0, 8);
            out.write(u16(body.length), 0, 2);
            out.write(body, 0, body.length);
        }

        static byte[] header(int ht, int len, int seq, int off, int flen) {
            return cat(new byte[] {(byte) ht}, u24(len), u16(seq), u24(off), u24(flen));
        }

        /** A handshake message, whole in one record, and into the transcript ({@code keep}). */
        void handshake(int ht, byte[] body, boolean keep) {
            byte[] m = cat(header(ht, body.length, sendMsgSeq, 0, body.length), body);
            sendMsgSeq++;
            if (keep) transcript.write(m, 0, m.length);
            record(CT_HANDSHAKE, m);
        }

        void changeCipher() {
            record(CT_CCS, new byte[] {1});
            writeEpoch = 1;
        }

        byte[] take() {
            byte[] b = out.toByteArray();
            out = new ByteArrayOutputStream();
            return b;
        }

        byte[] hash() {
            return sha256(transcript.toByteArray());
        }

        void keep(byte[] m) {
            transcript.write(m, 0, m.length);
        }

        /** The datagram's records: handshake messages whole and in order ({type, the message with its header}). */
        List<Object[]> takeIn(byte[] d, List<byte[]> app) throws IOException {
            List<Object[]> done = new ArrayList<>();
            int at0 = 0;
            while (at0 < d.length) {
                if (d.length < at0 + 13) throw new IOException("DTLS: a record header cut short");
                int len = u16(d, at0 + 11);
                if (at0 + 13 + len > d.length) throw new IOException("DTLS: a record past its datagram");
                int ct = d[at0] & 0xff;
                byte[] es = Arrays.copyOfRange(d, at0 + 3, at0 + 11);
                byte[] body = Arrays.copyOfRange(d, at0 + 13, at0 + 13 + len);
                at0 += 13 + len;
                int epoch = ((es[0] & 0xff) << 8) | (es[1] & 0xff);
                byte[] plain;
                if (epoch == 0) plain = body;
                else if (epoch == 1 && readEpoch == 1) {
                    if (read == null) throw new IOException("DTLS: sealed before keys");
                    plain = read.open(es, ct, body);
                } else {
                    throw new IOException("DTLS: a record of epoch " + epoch + " out of turn");
                }
                if (ct == CT_CCS) {
                    readEpoch = 1;
                } else if (ct == CT_ALERT) {
                    throw new IOException("DTLS: the other side's alert " + Arrays.toString(plain));
                } else if (ct == CT_APP) {
                    app.add(plain);
                } else if (ct == CT_HANDSHAKE) {
                    int at = 0;
                    while (at + 12 <= plain.length) {
                        int ht = plain[at] & 0xff;
                        int mlen = u24(plain, at + 1), seq = u16(plain, at + 4), off = u24(plain, at + 6),
                                flen = u24(plain, at + 9);
                        if (at + 12 + flen > plain.length) throw new IOException("DTLS: a fragment past its record");
                        if (off + flen > mlen) throw new IOException("DTLS: a fragment past its message");
                        if (mlen > MAX_MESSAGE) throw new IOException("DTLS: a handshake message of " + mlen + " bytes");
                        int ahead = (seq - nextMsgSeq) & 0xffff;
                        if (seq >= nextMsgSeq && ahead < WINDOW) {
                            Object[] e = partial.get(seq);
                            if (e == null) {
                                e = new Object[] {ht, mlen, new byte[mlen], new boolean[mlen]};
                                partial.put(seq, e);
                            }
                            if ((Integer) e[0] != ht || (Integer) e[1] != mlen) {
                                throw new IOException("DTLS: message " + seq + " told as " + e[0] + " of " + e[1]
                                        + " bytes, then " + ht + " of " + mlen);
                            }
                            System.arraycopy(plain, at + 12, (byte[]) e[2], off, flen);
                            Arrays.fill((boolean[]) e[3], off, off + flen, true);
                        }
                        at += 12 + flen;
                    }
                    while (true) {
                        Object[] e = partial.get(nextMsgSeq);
                        if (e == null) break;
                        boolean whole = true;
                        for (boolean b : (boolean[]) e[3]) whole &= b;
                        if (!whole) break;
                        partial.remove(nextMsgSeq);
                        int seq = nextMsgSeq++;
                        int ht = (Integer) e[0], mlen = (Integer) e[1];
                        done.add(new Object[] {ht, cat(header(ht, mlen, seq, 0, mlen), (byte[]) e[2])});
                    }
                } else {
                    throw new IOException("DTLS: record type " + ct);
                }
            }
            return done;
        }
    }

    // ---------- certificates and keys ----------

    /** {tag, start, length} of the DER element at {@code at}. */
    private static int[] tlv(byte[] b, int at) throws IOException {
        if (at < 0 || at + 2 > b.length) throw new IOException("certificate cut short");
        int tag = b[at] & 0xff, l0 = b[at + 1] & 0xff, len, hdr;
        if (l0 < 0x80) {
            len = l0;
            hdr = 2;
        } else {
            int n = l0 & 0x7f;
            if (n == 0 || n > 4) throw new IOException("certificate: a length of " + n + " bytes");
            long l = 0;
            for (int i = 0; i < n; i++) {
                if (at + 2 + i >= b.length) throw new IOException("certificate cut short");
                l = l << 8 | (b[at + 2 + i] & 0xff);
            }
            if (l > Integer.MAX_VALUE) throw new IOException("certificate cut short");
            len = (int) l;
            hdr = 2 + n;
        }
        long start = (long) at + hdr;
        if (start + len > b.length) throw new IOException("certificate cut short");
        return new int[] {tag, (int) start, len};
    }

    /** The SubjectPublicKeyInfo of a DER certificate, read just far enough: {algorithm OID, key bits, the whole SPKI}. */
    static byte[][] certKey(byte[] der) throws IOException {
        int[] cert = tlv(der, 0);
        int[] tbs = tlv(der, cert[1]);
        int at = tbs[1];
        int[] first = tlv(der, at);
        if (first[0] == 0xa0) at = first[1] + first[2];
        for (int i = 0; i < 5; i++) {   // serial, signature, issuer, validity, subject
            int[] e = tlv(der, at);
            at = e[1] + e[2];
        }
        int spkiAt = at;
        int[] spki = tlv(der, at);
        int[] alg = tlv(der, spki[1]);
        int[] oid = tlv(der, alg[1]);
        int[] bits = tlv(der, alg[1] + alg[2]);
        if (bits[2] < 1) throw new IOException("certificate key empty");
        return new byte[][] {Arrays.copyOfRange(der, oid[1], oid[1] + oid[2]),
                Arrays.copyOfRange(der, bits[1] + 1, bits[1] + bits[2]),
                Arrays.copyOfRange(der, spkiAt, spki[1] + spki[2])};
    }

    /** Checks a signature made with the certificate's key. */
    static void verify(byte[] cert, int alg, byte[] msg, byte[] sig) throws IOException {
        byte[][] k = certKey(cert);
        try {
            Signature s;
            PublicKey key;
            if (alg == ECDSA_SHA256 && Arrays.equals(k[0], OID_EC)) {
                key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(k[2]));
                s = Signature.getInstance("SHA256withECDSA");
            } else if (alg == RSA_PKCS1_SHA256 && Arrays.equals(k[0], OID_RSA)) {
                key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(k[2]));
                s = Signature.getInstance("SHA256withRSA");
            } else if (alg == RSA_PSS_SHA256 && Arrays.equals(k[0], OID_RSA)) {
                key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(k[2]));
                s = pss();
            } else {
                throw new IOException(String.format("DTLS: signature scheme %#06x with that key", alg));
            }
            s.initVerify(key);
            s.update(msg);
            if (!s.verify(sig)) throw new IOException("DTLS: the key exchange's signature is wrong");
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("DTLS: the key exchange's signature is wrong");
        }
    }

    /** RSA-PSS with SHA-256, MGF1 SHA-256, a 32-byte salt: Android's name, else Java's. */
    private static Signature pss() throws GeneralSecurityException {
        try {
            return Signature.getInstance("SHA256withRSA/PSS");
        } catch (GeneralSecurityException e) {
            Signature s = Signature.getInstance("RSASSA-PSS");
            s.setParameter(new java.security.spec.PSSParameterSpec("SHA-256", "MGF1",
                    java.security.spec.MGF1ParameterSpec.SHA256, 32, 1));
            return s;
        }
    }

    static KeyPair p256() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
            return g.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A P-256 public key as an uncompressed point (04, X, Y). */
    static byte[] point(ECPublicKey k) {
        return cat(new byte[] {4}, fixed(k.getW().getAffineX()), fixed(k.getW().getAffineY()));
    }

    private static byte[] fixed(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length == 32) return b;
        byte[] o = new byte[32];
        if (b.length > 32) System.arraycopy(b, b.length - 32, o, 0, 32);
        else System.arraycopy(b, 0, o, 32 - b.length, b.length);
        return o;
    }

    /** ECDH on P-256 with the other side's uncompressed point: the shared X. */
    static byte[] agree(KeyPair ours, byte[] theirs) throws IOException {
        if (theirs.length != 65 || theirs[0] != 4) throw new IOException("DTLS: the other side's key is not on the curve");
        try {
            ECPublicKey me = (ECPublicKey) ours.getPublic();
            ECPoint w = new ECPoint(new BigInteger(1, Arrays.copyOfRange(theirs, 1, 33)),
                    new BigInteger(1, Arrays.copyOfRange(theirs, 33, 65)));
            PublicKey peer = KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, me.getParams()));
            KeyAgreement a = KeyAgreement.getInstance("ECDH");
            a.init(ours.getPrivate());
            a.doPhase(peer, true);
            return a.generateSecret();
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("DTLS: the other side's key is not on the curve");
        }
    }

    // ---------- a self-signed identity ----------

    private static byte[] der(int tag, byte[]... parts) {
        byte[] body = cat(parts);
        int n = body.length;
        byte[] len;
        if (n < 0x80) len = new byte[] {(byte) n};
        else if (n < 0x100) len = new byte[] {(byte) 0x81, (byte) n};
        else if (n < 0x10000) len = new byte[] {(byte) 0x82, (byte) (n >> 8), (byte) n};
        else len = new byte[] {(byte) 0x83, (byte) (n >> 16), (byte) (n >> 8), (byte) n};
        return cat(new byte[] {(byte) tag}, len, body);
    }

    /** A self-signed P-256 certificate and its key, made for one session. */
    static final class Identity {
        final KeyPair key;
        final byte[] cert;

        Identity(String name) {
            key = p256();
            byte[] ecdsaSha256 = der(0x30, der(0x06, new byte[] {0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02}));
            byte[] cn = der(0x30, der(0x31, der(0x30, der(0x06, new byte[] {0x55, 0x04, 0x03}),
                    der(0x0c, name.getBytes(StandardCharsets.UTF_8)))));
            byte[] validity = der(0x30, der(0x17, "250101000000Z".getBytes(StandardCharsets.US_ASCII)),
                    der(0x18, "99991231235959Z".getBytes(StandardCharsets.US_ASCII)));
            byte[] serial = new byte[16];
            new SecureRandom().nextBytes(serial);
            serial[0] &= 0x7f;
            byte[] tbs = der(0x30, der(0xa0, der(0x02, new byte[] {2})), der(0x02, serial), ecdsaSha256, cn, validity, cn,
                    key.getPublic().getEncoded());
            byte[] sig = sign(tbs);
            cert = der(0x30, tbs, ecdsaSha256, der(0x03, new byte[] {0}, sig));
        }

        byte[] sign(byte[] msg) {
            try {
                Signature s = Signature.getInstance("SHA256withECDSA");
                s.initSign(key.getPrivate());
                s.update(msg);
                return s.sign();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        byte[] certificateMsg() {
            ByteArrayOutputStream one = new ByteArrayOutputStream(), m = new ByteArrayOutputStream();
            putVec(one, 3, cert);
            putVec(m, 3, one.toByteArray());
            return m.toByteArray();
        }
    }

    // ---------- the session ----------

    /** What a finished handshake leaves: the protection of later messages, and keying material for the stream. */
    static final class Session {
        private final Layer layer;
        private final byte[] master, clientRandom, serverRandom;

        Session(Layer layer, byte[] master, byte[] clientRandom, byte[] serverRandom) {
            this.layer = layer;
            this.master = master;
            this.clientRandom = clientRandom;
            this.serverRandom = serverRandom;
        }

        /** {@code plain} as one application-data record. */
        synchronized byte[] seal(byte[] plain) {
            layer.record(CT_APP, plain);
            return layer.take();
        }

        /** The application data in a datagram of the other side's. */
        synchronized byte[] open(byte[] d) throws IOException {
            List<byte[]> app = new ArrayList<>();
            layer.takeIn(d, app);
            if (app.isEmpty()) throw new IOException("DTLS: no application data where it was expected");
            return cat(app.toArray(new byte[0][]));
        }

        /** Keying material from the master secret (RFC 5705), for whatever protects the stream. */
        byte[] export(byte[] label, int len) {
            return prf(master, label, cat(clientRandom, serverRandom), len);
        }
    }

    /** Our side: the source is the DTLS client (MS-MICE 3.2.5.4: it sends the first handshake message). */
    static final class Client {
        private static final int HELLO = 0, FLIGHT = 1, FINISHED = 2;
        private final SecureRandom rng = new SecureRandom();
        private Layer layer = new Layer();
        private int step = HELLO;
        private final byte[] random = new byte[32];
        private byte[] serverRandom = new byte[32], serverCert = new byte[0], serverPoint = new byte[0],
                master = new byte[0];
        private boolean certRequested;
        private final String name;
        private final byte[] first;
        private Session done;

        Client(String name) {
            this.name = name;
            rng.nextBytes(random);
            layer.handshake(HT_CLIENT_HELLO, hello(new byte[0]), true);
            first = layer.take();
        }

        /** The first datagram (the ClientHello). */
        byte[] hello() {
            return first;
        }

        /** The session, once the handshake ended. */
        Session session() {
            return done;
        }

        private byte[] hello(byte[] cookie) {
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            h.write(VERSION, 0, 2);
            h.write(random, 0, 32);
            h.write(0);   // no session to resume
            putVec(h, 1, cookie);
            putVec(h, 2, cat(u16(ECDHE_ECDSA_AES128_GCM), u16(ECDHE_RSA_AES128_GCM)));
            putVec(h, 1, new byte[] {0});
            ByteArrayOutputStream ext = new ByteArrayOutputStream();
            ByteArrayOutputStream groups = new ByteArrayOutputStream();
            putVec(groups, 2, u16(SECP256R1));
            add(ext, 10, groups.toByteArray());
            add(ext, 11, new byte[] {1, 0});   // uncompressed points
            ByteArrayOutputStream algs = new ByteArrayOutputStream();
            putVec(algs, 2, cat(u16(ECDSA_SHA256), u16(RSA_PSS_SHA256), u16(RSA_PKCS1_SHA256)));
            add(ext, 13, algs.toByteArray());
            add(ext, 0xff01, new byte[] {0});   // renegotiation_info: a first handshake
            putVec(h, 2, ext.toByteArray());
            return h.toByteArray();
        }

        private static void add(ByteArrayOutputStream ext, int t, byte[] v) {
            ext.write(u16(t), 0, 2);
            putVec(ext, 2, v);
        }

        /** Takes the server's datagram; the datagrams to answer with ({@link #session} once it is done). */
        List<byte[]> handle(byte[] d) throws IOException {
            List<byte[]> send = new ArrayList<>();
            for (byte[] rec : split(d)) {
                for (Object[] hm : layer.takeIn(rec, new ArrayList<>())) {
                    int ht = (Integer) hm[0];
                    byte[] m = (byte[]) hm[1];
                    byte[] body = Arrays.copyOfRange(m, 12, m.length);
                    if (step == HELLO && ht == HT_HELLO_VERIFY) {
                        // the cookie round: neither hello nor this goes into the transcript (RFC 6347 4.2.1)
                        byte[] cookie = (byte[]) vec(body, 2, 1)[0];
                        layer.transcript = new ByteArrayOutputStream();
                        layer.handshake(HT_CLIENT_HELLO, hello(cookie), true);
                        send.add(layer.take());
                    } else if (step == HELLO && ht == HT_SERVER_HELLO) {
                        layer.keep(m);
                        if (body.length < 34) throw new IOException("DTLS: hello cut short");
                        serverRandom = Arrays.copyOfRange(body, 2, 34);
                        int at = (Integer) vec(body, 34, 1)[1];
                        int suite = u16(body, at);
                        if (suite != ECDHE_ECDSA_AES128_GCM && suite != ECDHE_RSA_AES128_GCM) {
                            throw new IOException(String.format("DTLS: the sink chose suite %#06x", suite));
                        }
                        step = FLIGHT;
                    } else if (step == FLIGHT && ht == HT_CERTIFICATE) {
                        layer.keep(m);
                        byte[] list = (byte[]) vec(body, 0, 3)[0];
                        serverCert = (byte[]) vec(list, 0, 3)[0];
                    } else if (step == FLIGHT && ht == HT_SERVER_KEY_EXCHANGE) {
                        layer.keep(m);
                        if (body.length < 3 || body[0] != 3 || u16(body, 1) != SECP256R1) {
                            throw new IOException("DTLS: the sink's key exchange is not on P-256");
                        }
                        Object[] p = vec(body, 3, 1);
                        int at = (Integer) p[1];
                        int alg = u16(body, at);
                        byte[] sig = (byte[]) vec(body, at + 2, 2)[0];
                        verify(serverCert, alg, cat(random, serverRandom, Arrays.copyOf(body, at)), sig);
                        serverPoint = (byte[]) p[0];
                    } else if (step == FLIGHT && ht == HT_CERTIFICATE_REQUEST) {
                        layer.keep(m);
                        certRequested = true;
                    } else if (step == FLIGHT && ht == HT_SERVER_HELLO_DONE) {
                        layer.keep(m);
                        send.add(flight());
                        step = FINISHED;
                    } else if (step == FINISHED && ht == HT_FINISHED) {
                        byte[] want = prf(master, "server finished".getBytes(StandardCharsets.US_ASCII), layer.hash(), 12);
                        if (!Arrays.equals(body, want)) throw new IOException("DTLS: the sink's Finished does not match");
                        done = new Session(layer, master, random, serverRandom);
                        layer = new Layer();
                        return send;
                    } else {
                        throw new IOException("DTLS: handshake message " + ht + " out of turn");
                    }
                }
            }
            return send;
        }

        /** Certificate (when asked), ClientKeyExchange, CertificateVerify, ChangeCipherSpec, Finished. */
        private byte[] flight() throws IOException {
            if (serverPoint.length == 0) throw new IOException("DTLS: the sink sent no key exchange");
            Identity me = new Identity(name);
            if (certRequested) layer.handshake(HT_CERTIFICATE, me.certificateMsg(), true);
            KeyPair eph = p256();
            byte[] pms = agree(eph, serverPoint);
            ByteArrayOutputStream cke = new ByteArrayOutputStream();
            putVec(cke, 1, point((ECPublicKey) eph.getPublic()));
            layer.handshake(HT_CLIENT_KEY_EXCHANGE, cke.toByteArray(), true);
            if (certRequested) {
                ByteArrayOutputStream cv = new ByteArrayOutputStream();
                cv.write(u16(ECDSA_SHA256), 0, 2);
                putVec(cv, 2, me.sign(layer.transcript.toByteArray()));
                layer.handshake(HT_CERTIFICATE_VERIFY, cv.toByteArray(), true);
            }
            master = masterSecret(pms, random, serverRandom);
            Gcm[] k = keys(master, random, serverRandom);
            layer.write = k[0];
            layer.read = k[1];
            layer.changeCipher();
            layer.handshake(HT_FINISHED, prf(master, "client finished".getBytes(StandardCharsets.US_ASCII), layer.hash(), 12), true);
            return layer.take();
        }
    }
}
