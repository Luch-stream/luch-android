// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Whether a downloaded release is signed like this app. Android 9 reads no signing info from an archive with
 * GET_SIGNING_CERTIFICATES (signingInfo null): the older GET_SIGNATURES then decides, not "another key" (LUCH-3D).
 */
public class UpdaterSignerTest {
    private static final String PKG = "ru.toxblh.luch";
    private static final byte[][] RELEASE = {{1, 2, 3}}, OTHER = {{9, 9, 9}};

    private static Updater.Read reads(String pkg, byte[][] certs) {
        return () -> new Updater.Signed(pkg, certs);
    }

    private static final Updater.Read NOTHING = () -> null;

    private static Updater.Read never() {
        return () -> {
            throw new AssertionError("not asked when the newer call decided");
        };
    }

    @Test
    public void theNewerCallDecidesWhenItReadsBoth() {
        assertTrue(Updater.sameSigner(PKG, reads(PKG, RELEASE), reads(PKG, RELEASE), never(), never()));
        assertFalse(Updater.sameSigner(PKG, reads(PKG, RELEASE), reads(PKG, OTHER), never(), never()));
    }

    @Test
    public void android9ReadsNoCertificatesFromTheArchive() {
        // getPackageArchiveInfo(GET_SIGNING_CERTIFICATES): a PackageInfo with signingInfo null
        assertTrue(Updater.sameSigner(PKG, reads(PKG, RELEASE), reads(PKG, null), reads(PKG, RELEASE), reads(PKG, RELEASE)));
        assertTrue(Updater.sameSigner(PKG, reads(PKG, RELEASE), NOTHING, reads(PKG, RELEASE), reads(PKG, RELEASE)));
        assertFalse(Updater.sameSigner(PKG, reads(PKG, RELEASE), reads(PKG, null), reads(PKG, RELEASE), reads(PKG, OTHER)));
    }

    @Test
    public void beforeAndroid9OnlyTheOlderCall() {
        assertTrue(Updater.sameSigner(PKG, null, null, reads(PKG, RELEASE), reads(PKG, RELEASE)));
        assertFalse(Updater.sameSigner(PKG, null, null, reads(PKG, RELEASE), reads(PKG, OTHER)));
    }

    @Test
    public void anotherAppOrNothingReadIsNotTheSame() {
        assertFalse(Updater.sameSigner(PKG, reads(PKG, RELEASE), reads("com.example.other", RELEASE), never(), never()));
        assertFalse(Updater.sameSigner(PKG, null, null, reads(PKG, RELEASE), reads("com.example.other", RELEASE)));
        assertFalse(Updater.sameSigner(PKG, NOTHING, NOTHING, NOTHING, NOTHING));
        assertFalse(Updater.sameSigner(PKG, null, null, reads(PKG, new byte[0][]), reads(PKG, new byte[0][])));
    }

    @Test
    public void anotherAppWhoseCertificatesTheNewerCallCannotReadIsNotTheSame() {
        assertFalse(Updater.sameSigner(PKG, reads(PKG, RELEASE), reads("com.example.other", null), never(), never()));
    }

    @Test
    public void thisAppUnreadableWithTheNewerCallFallsBack() {
        assertTrue(Updater.sameSigner(PKG, reads(PKG, null), reads(PKG, RELEASE), reads(PKG, RELEASE), reads(PKG, RELEASE)));
        assertTrue(Updater.sameSigner(PKG, NOTHING, reads(PKG, RELEASE), reads(PKG, RELEASE), reads(PKG, RELEASE)));
        assertFalse(Updater.sameSigner(PKG, reads(PKG, null), reads(PKG, RELEASE), reads(PKG, RELEASE), reads(PKG, OTHER)));
    }

    @Test
    public void autoBlockerOnlyOnSamsungsWithOneUi6() {
        // Auto Blocker came with One UI 6, Android 14
        assertTrue(Updater.autoBlockerLikely("samsung", 34));
        assertTrue(Updater.autoBlockerLikely("Samsung", 36));
        assertFalse(Updater.autoBlockerLikely("samsung", 33));
        assertFalse(Updater.autoBlockerLikely("Xiaomi", 35));
        assertFalse(Updater.autoBlockerLikely(null, 35));
    }

    @Test
    public void anUpdateAskedForGoesOnOnlyShortlyAfter() {
        long now = 1_000_000_000L;
        assertTrue(Updater.askedRecently(now - 60_000, now));
        assertFalse(Updater.askedRecently(0, now));
        assertFalse(Updater.askedRecently(now - Updater.ASK_VALID_MS - 1, now));
        assertFalse(Updater.askedRecently(now + 60_000, now));   // a clock set back
    }
}
