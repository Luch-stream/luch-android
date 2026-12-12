// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.agreement.X25519Agreement;
import org.bouncycastle.crypto.digests.SHA512Digest;
import org.bouncycastle.crypto.generators.HKDFBytesGenerator;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.HKDFParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * HomeKit-style pairing as AirPlay 2 TVs ask for it (HAP's pair-setup and pair-verify over {@code /pair-setup} and
 * {@code /pair-verify}), and the sealed RTSP channel after it; as luch-linux's airplay/hap.rs, luch-win's and the Mac's
 * HAP.swift, byte for byte (luch-parity's spec/airplay_pairing.json holds a whole transcript).
 * <ul>
 * <li><b>Transient</b> pair-setup (M1-M4 with flag 0x10 and the code 3939): the SRP key is the session's secret,
 * nothing is kept. What an iPhone does with a TV that lets anyone on the network play.</li>
 * <li><b>With a code</b> (M1-M6): the code an AirPlay TV shows after {@code /pair-pin-start}, or its password; both
 * sides swap long-term Ed25519 keys, signed, sealed with ChaCha20-Poly1305 under keys from HKDF-SHA512 of the SRP key.
 * Each later session runs pair-verify (an X25519 exchange signed with those keys) and needs no code.</li>
 * </ul>
 * Then every RTSP message is sealed: blocks of at most 1024 bytes, each {@code len (2 bytes LE) | sealed | tag}, the
 * length as the AAD, a counter per direction as the nonce, keys "Control-Write/Read-Encryption-Key" from
 * "Control-Salt". The ciphers are Bouncy Castle's (X25519 and Ed25519 are in Android only from 13, ChaCha20-Poly1305
 * from 9); SHA-512 is the platform's. Plain Java.
 */
final class Hap {
    static final String USER = "Pair-Setup";
    static final byte[] TRANSIENT_CODE = "3939".getBytes(StandardCharsets.US_ASCII);
    static final int BLOCK = 1024, TAG = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Hap() {
    }

    // ---------- the primitives ----------

    static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    /** HKDF-SHA512 of {@code ikm} to 32 bytes. */
    static byte[] derive(String salt, String info, byte[] ikm) {
        HKDFBytesGenerator g = new HKDFBytesGenerator(new SHA512Digest());
        g.init(new HKDFParameters(ikm, ascii(salt), ascii(info)));
        byte[] out = new byte[32];
        g.generateBytes(out, 0, 32);
        return out;
    }

    /** The 12-byte nonce: four zero bytes, then 8 (a counter in little endian, or a label such as "PV-Msg02"). */
    static byte[] nonce8(byte[] eight) {
        byte[] n = new byte[12];
        System.arraycopy(eight, 0, n, 4, 8);
        return n;
    }

    static byte[] label(String s) {
        byte[] b = ascii(s);
        if (b.length != 8) throw new IllegalArgumentException("an 8-byte label");
        return b;
    }

    static byte[] counter(long n) {
        byte[] b = new byte[8];
        for (int i = 0; i < 8; i++) b[i] = (byte) (n >>> (8 * i));
        return b;
    }

    static byte[] seal(byte[] key, byte[] n8, byte[] aad, byte[] data) {
        return chacha(true, key, n8, aad, data, 0, data.length);
    }

    static byte[] open(byte[] key, byte[] n8, byte[] aad, byte[] data) throws IOException {
        return open(key, n8, aad, data, 0, data.length);
    }

    static byte[] open(byte[] key, byte[] n8, byte[] aad, byte[] data, int off, int len) throws IOException {
        if (len < TAG) throw new IOException("a sealed message shorter than its tag");
        try {
            return chachaOrThrow(false, key, n8, aad, data, off, len);
        } catch (InvalidCipherTextException e) {
            throw new IOException("a message that does not open (wrong key)");
        }
    }

    private static byte[] chacha(boolean seal, byte[] key, byte[] n8, byte[] aad, byte[] data, int off, int len) {
        try {
            return chachaOrThrow(seal, key, n8, aad, data, off, len);
        } catch (InvalidCipherTextException e) {
            throw new IllegalStateException(e);   // sealing never fails
        }
    }

    private static byte[] chachaOrThrow(boolean seal, byte[] key, byte[] n8, byte[] aad, byte[] data, int off, int len)
            throws InvalidCipherTextException {
        ChaCha20Poly1305 c = new ChaCha20Poly1305();
        c.init(seal, new AEADParameters(new KeyParameter(key), TAG * 8, nonce8(n8), aad));
        byte[] out = new byte[c.getOutputSize(len)];
        int n = c.processBytes(data, off, len, out, 0);
        n += c.doFinal(out, n);
        return n == out.length ? out : Arrays.copyOf(out, n);
    }

    static byte[] seedPublic(byte[] seed) {
        return new Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().getEncoded();
    }

    static byte[] sign(byte[] seed, byte[]... parts) {
        Ed25519Signer s = new Ed25519Signer();
        s.init(true, new Ed25519PrivateKeyParameters(seed, 0));
        for (byte[] p : parts) s.update(p, 0, p.length);
        return s.generateSignature();
    }

    static boolean verifySignature(byte[] pub, byte[] sig, byte[]... parts) {
        if (pub == null || pub.length != 32 || sig == null || sig.length != 64) return false;
        try {
            Ed25519Signer s = new Ed25519Signer();
            s.init(false, new Ed25519PublicKeyParameters(pub, 0));
            for (byte[] p : parts) s.update(p, 0, p.length);
            return s.verifySignature(sig);
        } catch (RuntimeException bad) {
            return false;   // a key that is no point on the curve
        }
    }

    static byte[] x25519Public(byte[] priv) {
        return new X25519PrivateKeyParameters(priv, 0).generatePublicKey().getEncoded();
    }

    /** X25519 of our private key and theirs; a key that gives all zeros (a low-order point) is refused. */
    static byte[] x25519(byte[] priv, byte[] theirPub) throws IOException {
        if (theirPub == null || theirPub.length != 32) throw new IOException("the TV sent a bad key");
        try {
            X25519Agreement a = new X25519Agreement();
            a.init(new X25519PrivateKeyParameters(priv, 0));
            byte[] out = new byte[32];
            a.calculateAgreement(new X25519PublicKeyParameters(theirPub, 0), out, 0);
            return out;
        } catch (IllegalStateException zero) {
            throw new IOException("the TV sent a bad key");
        }
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    // ---------- the sealed channel ----------

    /** Seals what goes out and opens what comes in, block by block. Not thread-safe: one per connection, locked there. */
    static final class Channel {
        private final byte[] outKey, inKey;
        private long outN, inN;
        private byte[] pending = new byte[0];

        /** From the shared secret: the control connection, "write" and "read" as the sender sees them. */
        static Channel control(byte[] secret, boolean device) {
            return new Channel(secret, "Control", device);
        }

        /** The events connection: the same with "Events", which the sender reads with the write key. */
        static Channel events(byte[] secret, boolean device) {
            return new Channel(secret, "Events", !device);
        }

        private Channel(byte[] secret, String what, boolean swap) {
            String salt = what + "-Salt";
            byte[] w = derive(salt, what + "-Write-Encryption-Key", secret);
            byte[] r = derive(salt, what + "-Read-Encryption-Key", secret);
            outKey = swap ? r : w;
            inKey = swap ? w : r;
        }

        byte[] seal(byte[] data) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + (data.length / BLOCK + 1) * (2 + TAG));
            for (int at = 0; at < data.length; at += BLOCK) {
                int n = Math.min(BLOCK, data.length - at);
                byte[] len = {(byte) n, (byte) (n >>> 8)};
                out.write(len, 0, 2);
                byte[] s = chacha(true, outKey, counter(outN++), len, data, at, n);
                out.write(s, 0, s.length);
            }
            return out.toByteArray();
        }

        /** As {@link #seal} of {@code parts} one after another, written to {@code o}: the same blocks, no copy of the whole. */
        void sealTo(java.io.OutputStream o, byte[]... parts) throws IOException {
            byte[] block = new byte[BLOCK];
            int fill = 0;
            for (byte[] p : parts) {
                if (p == null) continue;
                for (int at = 0; at < p.length; ) {
                    int k = Math.min(BLOCK - fill, p.length - at);
                    System.arraycopy(p, at, block, fill, k);
                    fill += k;
                    at += k;
                    if (fill == BLOCK) {
                        writeBlock(o, block, fill);
                        fill = 0;
                    }
                }
            }
            if (fill > 0) writeBlock(o, block, fill);
        }

        private void writeBlock(java.io.OutputStream o, byte[] data, int n) throws IOException {
            byte[] len = {(byte) n, (byte) (n >>> 8)};
            o.write(len);
            o.write(chacha(true, outKey, counter(outN++), len, data, 0, n));
        }

        /** Takes bytes as they come; what whole blocks opened to (maybe nothing yet). */
        byte[] open(byte[] incoming, int off, int len) throws IOException {
            byte[] p = Arrays.copyOf(pending, pending.length + len);
            System.arraycopy(incoming, off, p, pending.length, len);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int at = 0;
            while (p.length - at >= 2) {
                int n = (p[at] & 0xFF) | (p[at + 1] & 0xFF) << 8;
                if (n > BLOCK) throw new IOException("a sealed block longer than 1024 bytes");
                if (p.length - at < 2 + n + TAG) break;
                byte[] block = Hap.open(inKey, counter(inN), new byte[]{p[at], p[at + 1]}, p, at + 2, n + TAG);
                inN++;
                out.write(block, 0, block.length);
                at += 2 + n + TAG;
            }
            pending = Arrays.copyOfRange(p, at, p.length);
            return out.toByteArray();
        }
    }

    // ---------- what a pairing leaves ----------

    /** A long-term pairing with one TV: our id and Ed25519 seed (the phone's), the TV's pairing id and its key. */
    static final class Pairing {
        final String ourId;
        final byte[] ourSeed, theirId, theirKey;

        Pairing(String ourId, byte[] ourSeed, byte[] theirId, byte[] theirKey) {
            this.ourId = ourId;
            this.ourSeed = ourSeed;
            this.theirId = theirId;
            this.theirKey = theirKey;
        }
    }

    /** The phone's long-term identity: a UUID-like pairing id and an Ed25519 seed. */
    static final class Identity {
        final String id;
        final byte[] seed;

        Identity(String id, byte[] seed) {
            this.id = id;
            this.seed = seed;
        }

        static Identity fresh() {
            byte[] r = random(16);
            StringBuilder h = new StringBuilder();
            for (byte b : r) h.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
            String id = h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-"
                    + h.substring(16, 20) + "-" + h.substring(20, 32);
            return new Identity(id, random(32));
        }
    }

    // ---------- the steps a pairing fails at ----------

    /**
     * The steps of pair-setup and pair-verify a failure is named by, as every sender names them in its words and its
     * log (luch-parity pair_codes.json, its {@code pair_step} rows): the TV's answer that said no, or never came.
     * {@code /pair-pin-start}; pair-setup M1/M2 (the start: salt and key, or backoff, busy, unavailable), M3/M4 (the
     * code), M5/M6 (the identities); pair-verify V1/V2 (the TV proves it is the one paired with), V3/V4 (our proof).
     */
    static final String PIN_START = "pin-start", M2 = "M2", M4 = "M4", M6 = "M6", V2 = "V2", V4 = "V4";
    private static final java.util.regex.Pattern STEP =
            java.util.regex.Pattern.compile("\\((pin-start|M2|M4|M6|V2|V4)\\)");

    private static final java.util.regex.Pattern ENDS_WITH_STEP =
            java.util.regex.Pattern.compile("\\((pin-start|M2|M4|M6|V2|V4)\\)$");

    /** {@code words} with the step it happened at, "... (M6)"; words that end with a step already stay as they are. */
    static String at(String words, String step) {
        String w = words == null ? "it failed" : words;
        return ENDS_WITH_STEP.matcher(w).find() ? w : w + " (" + step + ")";
    }

    /** Whether {@code words} end with a step already (as {@link #at} leaves them). */
    static boolean endsWithStep(String words) {
        return words != null && ENDS_WITH_STEP.matcher(words).find();
    }

    /**
     * The step a failure's words name ("(M6)", "(pin-start)"), else null: the last such mark, since the step is said
     * last (a TV whose own name holds "(M2)" does not supply it).
     */
    static String stepIn(String words) {
        if (words == null) return null;
        java.util.regex.Matcher m = STEP.matcher(words);
        String last = null;
        while (m.find()) last = m.group(1);
        return last;
    }

    /** The TV refused, with HAP's error code ({@code Tlv8.ERR_*}); its words say why (with its step, when one is known). */
    static final class Refusal extends IOException {
        final int code;
        /** How long it refuses new tries ({@link #lockedOut}): its retry delay, else {@link #LOCKED_FOR_MS}; else 0. */
        final long lockedMs;

        Refusal(int code) {
            this(code, code == Tlv8.ERR_BACKOFF || code == Tlv8.ERR_MAX_TRIES ? LOCKED_FOR_MS : 0);
        }

        Refusal(int code, long lockedMs) {
            this(code, lockedMs, null);
        }

        private Refusal(int code, long lockedMs, String step) {
            super(step == null ? words(code) : Hap.at(words(code), step));
            this.code = code;
            this.lockedMs = lockedMs;
            this.step = step;
        }

        /** The step it came at, null when not known. */
        final String step;

        /** The same refusal, said at {@code step}. */
        Refusal at(String step) {
            return this.step != null ? this : new Refusal(code, lockedMs, step);
        }

        static String words(int code) {
            switch (code) {
                case Tlv8.ERR_AUTHENTICATION: return "the code or password is wrong";
                case Tlv8.ERR_BACKOFF:
                case Tlv8.ERR_MAX_TRIES: return "it refuses new tries for a while after wrong codes";
                case Tlv8.ERR_MAX_PEERS: return "it cannot take more paired devices";
                case Tlv8.ERR_UNAVAILABLE: return "it does not pair now";
                case Tlv8.ERR_BUSY: return "it is busy pairing with another device";
                default: return "it refused to pair";
            }
        }

        /** It locks out new tries for a while (after wrong codes): no point asking again now. */
        boolean lockedOut() {
            return code == Tlv8.ERR_BACKOFF || code == Tlv8.ERR_MAX_TRIES;
        }
    }

    /** How long a device that locked pair-setup out without saying for how long is left alone (HomeKit's backoff). */
    static final long LOCKED_FOR_MS = 60_000;
    /** The longest lockout taken as said: a TV saying more (a broken retry delay) is tried again after an hour. */
    static final long LOCKED_AT_MOST_MS = 3_600_000;

    /** The refusal {@code items} carry (with its lockout), or null. */
    private static Refusal refusalIn(List<Tlv8.Item> items) {
        byte[] e = Tlv8.get(items, Tlv8.ERROR);
        if (e == null || e.length == 0) return null;
        int code = e[0] & 0xFF;
        Long ms = lockout(items);
        return ms == null ? new Refusal(code) : new Refusal(code, ms);
    }

    /**
     * How long, in ms, a pair-setup answer says the device refuses new tries after wrong codes (its error 3 or 5, with
     * its retry delay, else {@link #LOCKED_FOR_MS}, at most {@link #LOCKED_AT_MOST_MS}); null when it did not lock out
     * (luch-parity's pair_codes.json {@code locked_at_m2}, as luchd's airplay::session::lockout_in).
     */
    static Long lockout(byte[] msg) {
        try {
            return lockout(Tlv8.read(msg));
        } catch (IOException | RuntimeException notTlv) {
            return null;
        }
    }

    private static Long lockout(List<Tlv8.Item> items) {
        byte[] e = Tlv8.get(items, Tlv8.ERROR);
        if (e == null || e.length == 0) return null;
        int code = e[0] & 0xFF;
        if (code != Tlv8.ERR_BACKOFF && code != Tlv8.ERR_MAX_TRIES) return null;
        byte[] d = Tlv8.get(items, Tlv8.RETRY_DELAY);
        long secs = 0;
        if (d != null && d.length > 0 && d.length <= 8) {
            for (int i = d.length - 1; i >= 0; i--) secs = secs << 8 | (d[i] & 0xFF);
        }
        if (secs == 0) return LOCKED_FOR_MS;   // no delay said (or a zero one)
        return secs < 0 || secs > LOCKED_AT_MOST_MS / 1000 ? LOCKED_AT_MOST_MS : secs * 1000;
    }

    /** Throws the TV's refusal when {@code msg} carries one. */
    static void refused(byte[] msg) throws IOException {
        Refusal r = refusalIn(Tlv8.read(msg));
        if (r != null) throw r;
    }

    private static List<Tlv8.Item> expect(byte[] msg, int state) throws IOException {
        List<Tlv8.Item> items = Tlv8.read(msg);
        Refusal r = refusalIn(items);
        if (r != null) throw r;
        byte[] s = Tlv8.get(items, Tlv8.STATE);
        if (s == null || s.length != 1 || s[0] != state) {
            throw new IOException("the TV answered out of turn (not M" + state + ")");
        }
        return items;
    }

    private static byte[] need(List<Tlv8.Item> items, int t, String what) throws IOException {
        byte[] v = Tlv8.get(items, t);
        if (v == null) throw new IOException("the TV sent no " + what);
        return v;
    }

    // ---------- pair-setup, our side ----------

    /** M1: method 0 (pair setup); transient asks for no code and keeps nothing. */
    static byte[] setupM1(boolean transientOnly) {
        return transientOnly
                ? Tlv8.write(Tlv8.item(Tlv8.METHOD, 0), Tlv8.item(Tlv8.STATE, 1), Tlv8.item(Tlv8.FLAGS, Tlv8.TRANSIENT))
                : Tlv8.write(Tlv8.item(Tlv8.METHOD, 0), Tlv8.item(Tlv8.STATE, 1));
    }

    /** After M2: the SRP exchange with the TV's salt and key, our M3, then M4 to M6. */
    static final class Setup {
        final byte[] m3;
        private final Srp.Client srp;

        /** {@code aPriv}: SRP's private number (32 random bytes; given by the tests for a fixed transcript). */
        Setup(byte[] m2, byte[] code, byte[] aPriv) throws IOException {
            List<Tlv8.Item> items = expect(m2, 2);
            byte[] salt = Tlv8.get(items, Tlv8.SALT), b = Tlv8.get(items, Tlv8.PUBLIC_KEY);
            if (salt == null) throw new IOException("the TV did not start the pairing: it sent no salt");
            if (b == null) throw new IOException("the TV did not start the pairing: it sent no key");
            srp = new Srp.Client(Srp.group3072(), USER, code, salt, b, aPriv);
            m3 = Tlv8.write(Tlv8.item(Tlv8.STATE, 3), Tlv8.item(Tlv8.PUBLIC_KEY, srp.aPub),
                    Tlv8.item(Tlv8.PROOF, srp.m1));
        }

        Setup(byte[] m2, byte[] code) throws IOException {
            this(m2, code, random(32));
        }

        /** M4: the TV proves it knew the code too. The session's secret (what a transient pairing uses). */
        byte[] m4(byte[] m4) throws IOException {
            List<Tlv8.Item> items = expect(m4, 4);
            if (!srp.check(Tlv8.get(items, Tlv8.PROOF))) {
                throw new IOException("the TV could not prove it knows the code");
            }
            return srp.key.clone();
        }

        /** M5: our long-term identity, signed and sealed. */
        byte[] m5(Identity us) {
            byte[] x = derive("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", srp.key);
            byte[] ltpk = seedPublic(us.seed);
            byte[] id = us.id.getBytes(StandardCharsets.UTF_8);
            byte[] sig = sign(us.seed, x, id, ltpk);
            byte[] inner = Tlv8.write(Tlv8.item(Tlv8.IDENTIFIER, id), Tlv8.item(Tlv8.PUBLIC_KEY, ltpk),
                    Tlv8.item(Tlv8.SIGNATURE, sig));
            byte[] sk = derive("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", srp.key);
            return Tlv8.write(Tlv8.item(Tlv8.STATE, 5),
                    Tlv8.item(Tlv8.ENCRYPTED_DATA, seal(sk, label("PS-Msg05"), new byte[0], inner)));
        }

        /** Why M6's signature did not check out (for a warning in the log), null when it did or M6 has not come. */
        String m6Warning;

        /**
         * M6: the TV's long-term identity, the pairing to keep. A signature over it that does not match the key it sent
         * is a warning ({@link #m6Warning}), and the pairing is kept all the same.
         * <p>
         * Interop with LG's AirPlay SDK ("AirPlay;2.3.1-f.1", statusFlags 0x244): a TV on it took the code (M4 proved
         * it) and then sent an M6 whose Ed25519 signature did not verify against the key it sent with it. pyatv, which
         * pairs with those TVs, does not verify M6 at all ({@code hap_srp.py} step4: "TODO: verify signature here").
         * Nothing is lost by going on: M6 is sealed with the key of the SRP exchange the code just proved, so it can only
         * come from the TV that knows the code; and every later session's pair-verify checks the TV's signature with the
         * key kept here (strict, as pyatv's {@code verify1}), so a wrong key fails there, at V2, and is paired again.
         * What M6 must have: a seal that opens, the TV's identifier and its key (as luchd's hap.rs Setup::m6).
         */
        Pairing m6(byte[] m6, Identity us) throws IOException {
            List<Tlv8.Item> items = expect(m6, 6);
            byte[] sk = derive("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", srp.key);
            byte[] sealed = Tlv8.get(items, Tlv8.ENCRYPTED_DATA);
            if (sealed == null) throw new IOException("the TV did not confirm itself at the last step: it sent nothing sealed");
            byte[] opened;
            try {
                opened = open(sk, label("PS-Msg06"), new byte[0], sealed);
            } catch (IOException wrongKey) {
                throw new IOException("the TV did not confirm itself at the last step: its answer did not open");
            }
            List<Tlv8.Item> inner = Tlv8.read(opened);
            byte[] id = Tlv8.get(inner, Tlv8.IDENTIFIER), ltpk = Tlv8.get(inner, Tlv8.PUBLIC_KEY);
            if (id == null || id.length == 0) {
                throw new IOException("the TV did not confirm itself at the last step: it sent no identifier");
            }
            if (ltpk == null || ltpk.length != 32) {
                throw new IOException("the TV did not confirm itself at the last step: it sent no key");
            }
            byte[] sig = Tlv8.get(inner, Tlv8.SIGNATURE);
            byte[] x = derive("Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info", srp.key);
            m6Warning = sig == null ? "the TV sent no signature"
                    : verifySignature(ltpk, sig, x, id, ltpk) ? null : "the TV's signature does not match its key";
            return new Pairing(us.id, us.seed, id, ltpk);
        }
    }

    // ---------- pair-verify, our side ----------

    static final class Verify {
        final byte[] m1;
        private final byte[] priv, pub;

        /** {@code priv}: this session's X25519 key (32 random bytes; given by the tests). */
        Verify(byte[] priv) {
            this.priv = priv;
            pub = x25519Public(priv);
            m1 = Tlv8.write(Tlv8.item(Tlv8.STATE, 1), Tlv8.item(Tlv8.PUBLIC_KEY, pub));
        }

        Verify() {
            this(random(32));
        }

        /** M3 and the session's secret, from M2 (the TV's key and its signed identity) checked against the pairing. */
        byte[][] m3(byte[] m2, Pairing p) throws IOException {
            List<Tlv8.Item> items = expect(m2, 2);
            byte[] theirs = need(items, Tlv8.PUBLIC_KEY, "key");
            byte[] shared = x25519(priv, theirs);
            byte[] sk = derive("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared);
            byte[] theirSealed = need(items, Tlv8.ENCRYPTED_DATA, "thing sealed");
            byte[] opened;
            try {
                opened = open(sk, label("PV-Msg02"), new byte[0], theirSealed);
            } catch (IOException wrongKey) {
                throw new Unpaired("the TV's answer did not open");
            }
            List<Tlv8.Item> inner = Tlv8.read(opened);
            byte[] id = need(inner, Tlv8.IDENTIFIER, "identifier"), sig = need(inner, Tlv8.SIGNATURE, "signature");
            if (!MessageDigest.isEqual(id, p.theirId)) {
                throw new Unpaired("another device answers at this address");
            }
            // strict, unlike M6 (Setup.m6): this is the check that the TV is the one paired with, and pyatv makes it
            // too (verify1: "signature error")
            if (!verifySignature(p.theirKey, sig, theirs, id, pub)) {
                throw new Unpaired("the TV is not the one paired with");
            }
            byte[] ourId = p.ourId.getBytes(StandardCharsets.UTF_8);
            byte[] ourSig = sign(p.ourSeed, pub, ourId, theirs);
            byte[] sealed = seal(sk, label("PV-Msg03"), new byte[0],
                    Tlv8.write(Tlv8.item(Tlv8.IDENTIFIER, ourId), Tlv8.item(Tlv8.SIGNATURE, ourSig)));
            return new byte[][]{Tlv8.write(Tlv8.item(Tlv8.STATE, 3), Tlv8.item(Tlv8.ENCRYPTED_DATA, sealed)), shared};
        }

        static void m4(byte[] m4) throws IOException {
            try {
                expect(m4, 4);
            } catch (Refusal r) {
                throw new Unpaired("the TV refused this phone's key");
            }
        }
    }

    /** A kept pairing the TV no longer takes (it was reset, or forgot this phone), or another TV at its address. */
    static final class Unpaired extends IOException {
        Unpaired(String why) {
            super(why);
        }
    }
}
