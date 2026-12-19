// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.security.GeneralSecurityException;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cast Streaming's frame encryption (luchd's cast_stream/crypto.rs, Open Screen's {@code FrameCrypto::Crypt}): AES-128
 * in counter mode, the key and the IV mask from the OFFER. Every frame starts its own counter at the mask with the
 * frame id XORed into bytes 8..12, big-endian; the 128-bit counter then counts up one per block (as Java's and
 * Conscrypt's CTR count it). Counter mode is its own inverse, so the fake receiver decrypts with the same call. One
 * per stream, not shared between threads. Plain Java.
 */
final class CastCrypt {
    private final SecretKeySpec key;
    private final byte[] mask;
    private final Cipher cipher;

    CastCrypt(byte[] key, byte[] mask) {
        if (key.length != 16 || mask.length != 16) throw new IllegalArgumentException("16-byte key and mask");
        this.key = new SecretKeySpec(key.clone(), "AES");
        this.mask = mask.clone();
        try {
            cipher = Cipher.getInstance("AES/CTR/NoPadding");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no AES-CTR", e);
        }
    }

    /** The first counter block of frame {@code frameId}. */
    byte[] start(int frameId) {
        byte[] s = mask.clone();
        s[8] ^= (byte) (frameId >>> 24);
        s[9] ^= (byte) (frameId >>> 16);
        s[10] ^= (byte) (frameId >>> 8);
        s[11] ^= (byte) frameId;
        return s;
    }

    /** {@code data} encrypted (or decrypted) as frame {@code frameId}, a new array. */
    byte[] apply(int frameId, byte[] data, int off, int len) {
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key, new IvParameterSpec(start(frameId)));
            return cipher.doFinal(data, off, len);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-CTR", e);
        }
    }

    byte[] apply(int frameId, byte[] data) {
        return apply(frameId, data, 0, data.length);
    }
}
