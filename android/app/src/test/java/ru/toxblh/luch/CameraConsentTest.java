// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;

/** What the phone's person decided about its camera for computers is kept, and forgotten with a pairing. */
public class CameraConsentTest {
    private static final class Kept implements CameraConsent.Store {
        String json = "";

        @Override
        public String load() {
            return json;
        }

        @Override
        public void save(String s) {
            json = s;
        }
    }

    @Test
    public void aComputerIsAskedAboutUntilSaidOtherwise() {
        Kept kept = new Kept();
        CameraConsent c = new CameraConsent(kept);
        assertTrue(c.offered());
        assertEquals(CameraConsent.Rule.ASK, c.rule("aa11"));
        // a connection without a certificate is nobody's
        assertEquals(CameraConsent.Rule.NEVER, c.rule(null));
        c.setRule("aa11", CameraConsent.Rule.START);
        c.setRule("bb22", CameraConsent.Rule.NEVER);
        c.setLens("aa11", "1");
        c.setOffered(false);

        // the app starts again
        CameraConsent again = new CameraConsent(kept);
        assertFalse(again.offered());
        assertEquals(CameraConsent.Rule.START, again.rule("aa11"));
        assertEquals(CameraConsent.Rule.NEVER, again.rule("bb22"));
        assertEquals(CameraConsent.Rule.ASK, again.rule("cc33"));
        assertEquals("1", again.lens("aa11"));
        assertNull(again.lens("bb22"));
        again.setRule("bb22", CameraConsent.Rule.ASK);
        assertEquals(CameraConsent.Rule.ASK, new CameraConsent(kept).rule("bb22"));
    }

    @Test
    public void aForgottenComputerKeepsNothing() {
        Kept kept = new Kept();
        CameraConsent c = new CameraConsent(kept);
        c.setRule("aa11", CameraConsent.Rule.START);
        c.setRule("bb22", CameraConsent.Rule.START);
        c.setLens("bb22", "0");
        c.keepOnly(Collections.singleton("aa11"));
        CameraConsent again = new CameraConsent(kept);
        assertEquals(CameraConsent.Rule.START, again.rule("aa11"));
        // paired anew, it is asked about as any new computer
        assertEquals(CameraConsent.Rule.ASK, again.rule("bb22"));
        assertNull(again.lens("bb22"));
    }

    @Test
    public void aDamagedFileAsksEveryoneAgain() {
        Kept kept = new Kept();
        kept.json = "{not json";
        CameraConsent c = new CameraConsent(kept);
        assertTrue(c.offered());
        assertEquals(CameraConsent.Rule.ASK, c.rule("aa11"));
    }

    @Test
    public void thePersonsCapsAndChoicesAreKept() {
        Kept kept = new Kept();
        CameraConsent c = new CameraConsent(kept);
        assertFalse(c.micOnly());
        assertEquals(0, c.maxHeight());
        assertEquals("", c.facing());
        // no caps: what is asked
        assertArrayEquals(new int[] {1920, 1080, 60}, c.cap(1920, 1080, 60));
        c.setMicOnly(true);
        c.setMaxHeight(720);
        c.setMaxFps(24);
        c.setFacing("front");
        c.setRule("aa11", CameraConsent.Rule.START);
        c.setRule("bb22", CameraConsent.Rule.NEVER);
        c.setRule("cc33", CameraConsent.Rule.ASK);

        CameraConsent again = new CameraConsent(kept);
        assertTrue(again.micOnly());
        assertEquals(720, again.maxHeight());
        assertEquals(24, again.maxFps());
        assertEquals("front", again.facing());
        // the shape kept, the shorter side held to 720
        assertArrayEquals(new int[] {1280, 720, 24}, again.cap(1920, 1080, 30));
        assertArrayEquals(new int[] {640, 480, 15}, again.cap(640, 480, 15));
        // only the computers with a decision, and what it is
        assertEquals(2, again.rules().size());
        assertEquals(CameraConsent.Rule.START, again.rules().get("aa11"));
        assertEquals(CameraConsent.Rule.NEVER, again.rules().get("bb22"));
        // taken back: asked about again
        again.setRule("aa11", CameraConsent.Rule.ASK);
        assertEquals(CameraConsent.Rule.ASK, new CameraConsent(kept).rule("aa11"));
        assertEquals(1, new CameraConsent(kept).rules().size());
        again.setFacing("sideways");
        assertEquals("", new CameraConsent(kept).facing());
    }
}
