// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The TV's side of HAP pairing, for the tests: SRP's server, pair-setup's answers with a code (or 3939 for a pairing
 * of one session) and the TV's identity, pair-verify's answers knowing its paired controllers. As luch-linux's
 * hap.rs {@code device} module and srp.rs {@code Server}; the randomness can be given for a fixed transcript.
 */
final class HapDevice {
    private HapDevice() {
    }

    /** SRP's server: B for a verifier, then the check of the sender's proof. */
    static final class SrpServer {
        final byte[] bPub, salt;
        private final BigInteger b, v;

        SrpServer(Srp.Group g, String user, byte[] password, byte[] salt, byte[] bPriv) {
            this.salt = salt;
            v = g.g.modPow(g.x(salt, user, password), g.n);
            b = new BigInteger(1, bPriv);
            bPub = Srp.bytes(g.k().multiply(v).add(g.g.modPow(b, g.n)).mod(g.n));
        }

        /** {key, M2} when the sender's M1 is right, else null. */
        byte[][] verify(Srp.Group g, String user, byte[] aPub, byte[] m1) {
            BigInteger a = new BigInteger(1, aPub), bigB = new BigInteger(1, bPub);
            BigInteger u = g.u(a, bigB);
            BigInteger s = a.multiply(v.modPow(u, g.n)).modPow(b, g.n);
            byte[] key = g.h(Srp.bytes(s));
            if (!MessageDigest.isEqual(g.m1(user, salt, a, bigB, key), m1)) return null;
            return new byte[][]{key, g.m2(a, m1, key)};
        }
    }

    /** A controller that paired: its id and long-term key. */
    static final class Controller {
        final byte[] id, key;

        Controller(byte[] id, byte[] key) {
            this.id = id;
            this.key = key;
        }
    }

    /** What a TV answers to pair-setup. */
    static final class SetupServer {
        final byte[] code, id, seed;
        /** The SRP salt and b to use (random when null). */
        byte[] fixedSalt, fixedB;
        /** An error to answer M1 with (busy, backoff), 0 for none. */
        int refuseWith;
        SrpServer srp;
        byte[] key;
        boolean transientOnly;
        Controller paired;

        SetupServer(byte[] code, byte[] id, byte[] seed) {
            this.code = code;
            this.id = id;
            this.seed = seed;
        }

        byte[] step(byte[] body) throws IOException {
            List<Tlv8.Item> items = Tlv8.read(body);
            byte[] state = Tlv8.get(items, Tlv8.STATE);
            Srp.Group g = Srp.group3072();
            int st = state == null ? 0 : state[0];
            if (st == 1) {
                if (refuseWith != 0) return Tlv8.write(Tlv8.item(Tlv8.STATE, 2), Tlv8.item(Tlv8.ERROR, refuseWith));
                byte[] f = Tlv8.get(items, Tlv8.FLAGS);
                transientOnly = f != null && f.length == 1 && f[0] == Tlv8.TRANSIENT;
                byte[] salt = fixedSalt != null ? fixedSalt : Hap.random(16);
                srp = new SrpServer(g, Hap.USER, transientOnly ? Hap.TRANSIENT_CODE : code, salt,
                        fixedB != null ? fixedB : Hap.random(32));
                return Tlv8.write(Tlv8.item(Tlv8.STATE, 2), Tlv8.item(Tlv8.SALT, salt), Tlv8.item(Tlv8.PUBLIC_KEY, srp.bPub));
            }
            if (st == 3) {
                byte[][] ok = srp.verify(g, Hap.USER, Tlv8.get(items, Tlv8.PUBLIC_KEY), Tlv8.get(items, Tlv8.PROOF));
                if (ok == null) {
                    return Tlv8.write(Tlv8.item(Tlv8.STATE, 4), Tlv8.item(Tlv8.ERROR, Tlv8.ERR_AUTHENTICATION));
                }
                key = ok[0];
                return Tlv8.write(Tlv8.item(Tlv8.STATE, 4), Tlv8.item(Tlv8.PROOF, ok[1]));
            }
            if (st == 5) {
                byte[] sk = Hap.derive("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", key);
                List<Tlv8.Item> inner = Tlv8.read(Hap.open(sk, Hap.label("PS-Msg05"), new byte[0],
                        Tlv8.get(items, Tlv8.ENCRYPTED_DATA)));
                byte[] cid = Tlv8.get(inner, Tlv8.IDENTIFIER), cpk = Tlv8.get(inner, Tlv8.PUBLIC_KEY);
                byte[] x = Hap.derive("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", key);
                if (!Hap.verifySignature(cpk, Tlv8.get(inner, Tlv8.SIGNATURE), x, cid, cpk)) {
                    throw new IOException("the controller's signature");
                }
                byte[] ax = Hap.derive("Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info", key);
                byte[] pk = Hap.seedPublic(seed);
                byte[] sig = Hap.sign(seed, ax, id, pk);
                byte[] sealed = Hap.seal(sk, Hap.label("PS-Msg06"), new byte[0], Tlv8.write(
                        Tlv8.item(Tlv8.IDENTIFIER, id), Tlv8.item(Tlv8.PUBLIC_KEY, pk), Tlv8.item(Tlv8.SIGNATURE, sig)));
                paired = new Controller(cid, cpk);
                return Tlv8.write(Tlv8.item(Tlv8.STATE, 6), Tlv8.item(Tlv8.ENCRYPTED_DATA, sealed));
            }
            return Tlv8.write(Tlv8.item(Tlv8.STATE, 2), Tlv8.item(Tlv8.ERROR, 1));
        }
    }

    /** What a TV answers to pair-verify, knowing its paired controllers. */
    static final class VerifyServer {
        final byte[] id, seed;
        /** This session's X25519 key (random when null). */
        byte[] fixedPriv;
        private byte[] theirs, ours, shared;
        byte[] secret;

        VerifyServer(byte[] id, byte[] seed) {
            this.id = id;
            this.seed = seed;
        }

        byte[] step(byte[] body, List<Controller> known) throws IOException {
            List<Tlv8.Item> items = Tlv8.read(body);
            byte[] state = Tlv8.get(items, Tlv8.STATE);
            int st = state == null ? 0 : state[0];
            if (st == 1) {
                theirs = Tlv8.get(items, Tlv8.PUBLIC_KEY);
                byte[] priv = fixedPriv != null ? fixedPriv : Hap.random(32);
                ours = Hap.x25519Public(priv);
                shared = Hap.x25519(priv, theirs);
                byte[] sk = Hap.derive("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared);
                byte[] sig = Hap.sign(seed, ours, id, theirs);
                byte[] sealed = Hap.seal(sk, Hap.label("PV-Msg02"), new byte[0],
                        Tlv8.write(Tlv8.item(Tlv8.IDENTIFIER, id), Tlv8.item(Tlv8.SIGNATURE, sig)));
                return Tlv8.write(Tlv8.item(Tlv8.STATE, 2), Tlv8.item(Tlv8.PUBLIC_KEY, ours),
                        Tlv8.item(Tlv8.ENCRYPTED_DATA, sealed));
            }
            if (st == 3) {
                byte[] sk = Hap.derive("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared);
                List<Tlv8.Item> inner = Tlv8.read(Hap.open(sk, Hap.label("PV-Msg03"), new byte[0],
                        Tlv8.get(items, Tlv8.ENCRYPTED_DATA)));
                byte[] cid = Tlv8.get(inner, Tlv8.IDENTIFIER), sig = Tlv8.get(inner, Tlv8.SIGNATURE);
                for (Controller c : known) {
                    if (Arrays.equals(c.id, cid) && Hap.verifySignature(c.key, sig, theirs, cid, ours)) {
                        secret = shared;
                        return Tlv8.write(Tlv8.item(Tlv8.STATE, 4));
                    }
                }
                return Tlv8.write(Tlv8.item(Tlv8.STATE, 4), Tlv8.item(Tlv8.ERROR, Tlv8.ERR_AUTHENTICATION));
            }
            return Tlv8.write(Tlv8.item(Tlv8.STATE, 2), Tlv8.item(Tlv8.ERROR, 1));
        }
    }

    static List<Controller> list(Controller... c) {
        return new ArrayList<>(Arrays.asList(c));
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
