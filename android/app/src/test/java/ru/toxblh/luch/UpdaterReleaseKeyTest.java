// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Whether this copy can take a release at all (LUCH-29, LUCH-42): every release since 0.3, on GitHub and ALS, is
 * signed with one key; a copy signed with another (luch-debug.apk under the real id up to 0.5.1, a build of one's
 * own) is told how to move to the release instead of being offered an update that only fails after the download.
 * The certificates are the public ones of the 0.6.2 release and of the 0.5.1 luch-debug.apk.
 */
public class UpdaterReleaseKeyTest {
    private static byte[] cert(String name) throws IOException {
        try (InputStream in = UpdaterReleaseKeyTest.class.getResourceAsStream("/update/" + name)) {
            if (in == null) throw new IOException("no resource " + name);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    @Test
    public void theReleaseCertificateIsTheReleaseKey() throws IOException {
        assertTrue(Updater.releaseKey(new byte[][]{cert("release-cert.der")}));
    }

    @Test
    public void theDebugCertificateIsNot() throws IOException {
        assertFalse(Updater.releaseKey(new byte[][]{cert("debug-cert.der")}));
        assertFalse(Updater.releaseKey(new byte[][]{{1, 2, 3}}));
    }

    @Test
    public void aCopyOnAnotherKeyIsNotOfferedTheRelease() throws IOException {
        assertTrue(Updater.foreignKey(false, new byte[][]{cert("debug-cert.der")}));
        assertFalse(Updater.foreignKey(false, new byte[][]{cert("release-cert.der")}));
    }

    @Test
    public void aFeedOfOnesOwnIsSignedLikeTheCopy() throws IOException {
        // files/update-url on an emulator (docs/updates.md): its releases carry the debug key too
        assertFalse(Updater.foreignKey(true, new byte[][]{cert("debug-cert.der")}));
    }

    @Test
    public void unreadSignersLeaveItToTheDownloadsCheck() {
        assertFalse(Updater.foreignKey(false, null));
        assertFalse(Updater.foreignKey(false, new byte[0][]));
    }

    @Test
    public void anotherKeyRememberedOnTheReleaseKeyWasAMisread() throws IOException {
        // Android 9 up to 0.6.2: the download's certificates unread, every release remembered as another key's
        assertTrue(Updater.misread(true, new byte[][]{cert("release-cert.der")}));
        assertFalse(Updater.misread(true, new byte[][]{cert("debug-cert.der")}));
        assertFalse(Updater.misread(false, new byte[][]{cert("release-cert.der")}));
        assertFalse(Updater.misread(true, null));
    }

    @Test
    public void onlyLuchsOwnFeedsJudgeTheKey() {
        assertTrue(Updater.realFeed(true, true));
        assertFalse(Updater.realFeed(false, true));   // -PluchUpdateFeeds: a fork's feed, signed with its key
        assertFalse(Updater.realFeed(true, false));   // files/update-url in a debug build
    }
}
