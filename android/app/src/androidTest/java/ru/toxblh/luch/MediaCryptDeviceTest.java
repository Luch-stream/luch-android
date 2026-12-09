// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;

/**
 * MediaCrypt's cipher, bound to the provider the platform picked, on the platform's own JCA (Android's Cipher differs
 * from the JVM's MediaCryptTest runs on): frame after frame it seals as a cipher from Cipher.getInstance does, and opens
 * what it sealed.
 */
@RunWith(AndroidJUnit4.class)
public class MediaCryptDeviceTest {
    @Test
    public void sealsAndOpensFrameAfterFrame() throws Exception {
        byte[] key = new byte[16];
        for (int i = 0; i < 16; i++) key[i] = (byte) i;
        MediaCrypt c = new MediaCrypt(key);
        javax.crypto.spec.SecretKeySpec k = new javax.crypto.spec.SecretKeySpec(key, "AES");
        // Bound at getInstance to the provider an init picks, not to the list (getProvider before an init is null).
        javax.crypto.Cipher bound = MediaCrypt.bound(k);
        org.junit.Assert.assertNotNull(bound.getProvider());
        assertEquals("AndroidOpenSSL", bound.getProvider().getName());
        javax.crypto.Cipher plain = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        byte[] text = "luch frame".getBytes(StandardCharsets.US_ASCII);
        byte[] aad = new byte[MirrorSession.HEADER];
        for (int seq = 0; seq < 300; seq++) {
            aad[5] = (byte) seq;
            byte[] sealed = c.seal(2, seq, aad, text);
            plain.init(javax.crypto.Cipher.ENCRYPT_MODE, k,
                    new javax.crypto.spec.GCMParameterSpec(128, MediaCrypt.nonce(2, seq)));
            plain.updateAAD(aad);
            assertArrayEquals("seq " + seq, plain.doFinal(text), sealed);
            assertEquals(text.length, c.open(2, seq, aad, sealed, 0, sealed.length));
            assertEquals("another frame number", -1, c.open(2, seq + 1, aad, c.seal(2, seq, aad, text), 0,
                    sealed.length));
        }
    }
}
