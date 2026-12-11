// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * SRP-6a as HomeKit and AirPlay 2 pair with it: RFC 5054's 3072-bit group, g = 5, SHA-512, user "Pair-Setup",
 * {@code k = H(N | PAD(g))}, {@code u = H(PAD(A) | PAD(B))}, {@code x = H(s | H(I ":" P))}, {@code K = H(S)},
 * {@code M1 = H(H(N) xor H(g) | H(I) | s | A | B | K)}, {@code M2 = H(A | M1 | K)} (A, B and S unpadded there). The
 * same as luch-linux's airplay/srp.rs and the Mac's SRP.swift, byte for byte (spec/airplay_pairing.json of
 * luch-parity). The password is the code the TV shows, its AirPlay password, or 3939 for a pairing of one session.
 * Plain Java (BigInteger, MessageDigest).
 */
final class Srp {
    private Srp() {
    }

    static final String N_3072 = "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD"
            + "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F"
            + "24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED52907"
            + "7096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF69558"
            + "17183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7D"
            + "B3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200CBBE1"
            + "17577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF";

    /** A group: the modulus, the generator and the hash (a MessageDigest name). */
    static final class Group {
        final BigInteger n, g;
        final String hash;

        Group(BigInteger n, BigInteger g, String hash) {
            this.n = n;
            this.g = g;
            this.hash = hash;
        }

        int len() {
            return bytes(n).length;
        }

        byte[] pad(BigInteger x) {
            byte[] b = bytes(x);
            int len = len();
            if (b.length >= len) return b;
            byte[] out = new byte[len];
            System.arraycopy(b, 0, out, len - b.length, b.length);
            return out;
        }

        byte[] h(byte[]... parts) {
            try {
                MessageDigest d = MessageDigest.getInstance(hash);
                for (byte[] p : parts) d.update(p);
                return d.digest();
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        BigInteger hn(byte[]... parts) {
            return new BigInteger(1, h(parts));
        }

        BigInteger k() {
            return hn(bytes(n), pad(g));
        }

        BigInteger u(BigInteger a, BigInteger b) {
            return hn(pad(a), pad(b));
        }

        BigInteger x(byte[] salt, String user, byte[] password) {
            return hn(salt, h(utf8(user), utf8(":"), password));
        }

        byte[] m1(String user, byte[] salt, BigInteger a, BigInteger b, byte[] key) {
            byte[] hn = h(bytes(n)), hg = h(bytes(g));
            byte[] xor = new byte[hn.length];
            for (int i = 0; i < xor.length; i++) xor[i] = (byte) (hn[i] ^ hg[i]);
            return h(xor, h(utf8(user)), salt, bytes(a), bytes(b), key);
        }

        byte[] m2(BigInteger a, byte[] m1, byte[] key) {
            return h(bytes(a), m1, key);
        }
    }

    static Group group3072() {
        return new Group(new BigInteger(N_3072, 16), BigInteger.valueOf(5), "SHA-512");
    }

    /** Our side after the device's salt and B: what goes in M3 (A, M1), what M4 must prove (M2), the shared key. */
    static final class Client {
        final byte[] aPub, m1, key;
        private final byte[] m2;

        Client(Group g, String user, byte[] password, byte[] salt, byte[] bPub, byte[] aPriv) throws IOException {
            int lead = 0;
            while (lead < bPub.length - 1 && bPub[lead] == 0) lead++;   // a leading zero byte (as Java writes one) is no length
            if (bPub.length - lead > g.len() || salt.length > 64) {
                throw new IOException("the device sent a key or salt too long");
            }
            BigInteger b = new BigInteger(1, bPub);
            if (b.mod(g.n).signum() == 0) throw new IOException("the TV sent a bad key");
            BigInteger a = new BigInteger(1, aPriv);
            BigInteger bigA = g.g.modPow(a, g.n);
            BigInteger u = g.u(bigA, b);
            if (u.signum() == 0) throw new IOException("the TV sent a bad key");
            BigInteger x = g.x(salt, user, password);
            BigInteger kgx = g.k().multiply(g.g.modPow(x, g.n)).mod(g.n);
            BigInteger base = b.subtract(kgx).mod(g.n);
            BigInteger s = base.modPow(a.add(u.multiply(x)), g.n);
            key = g.h(bytes(s));
            m1 = g.m1(user, salt, bigA, b, key);
            m2 = g.m2(bigA, m1, key);
            aPub = bytes(bigA);
        }

        /** Whether the device's proof (M4) shows it knew the password; in constant time. */
        boolean check(byte[] proof) {
            return proof != null && MessageDigest.isEqual(m2, proof);
        }
    }

    /** A non-negative number's big-endian bytes, no leading zero (as num-bigint's to_bytes_be; zero is one zero byte). */
    static byte[] bytes(BigInteger x) {
        byte[] b = x.toByteArray();
        if (b.length > 1 && b[0] == 0) return Arrays.copyOfRange(b, 1, b.length);
        return b;
    }

    static byte[] utf8(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
