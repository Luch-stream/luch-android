// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** The experimental voice through Luch: its setup over a pretended shell, one step at a time. */
public class ShellStepsTest {
    private static final class Fake implements ShellSteps.Shell {
        int sdk = 36;
        boolean installed, running, granted;
        final List<String> did = new ArrayList<>();

        @Override
        public int sdk() {
            return sdk;
        }

        @Override
        public boolean installed() {
            return installed;
        }

        @Override
        public boolean running() {
            return running;
        }

        @Override
        public boolean granted() {
            return granted;
        }

        @Override
        public void request() {
            did.add("request");
        }

        @Override
        public void test() {
            did.add("test");
        }
    }

    private static final ShellSteps.Report GOOD = new ShellSteps.Report(2000, true, true, null);

    @Test
    public void nothingIsAskedOfTheShellUntilThePersonAgrees() {
        Fake s = new Fake();
        s.installed = s.running = s.granted = true;
        ShellSteps steps = new ShellSteps(s, false, false);
        assertEquals(ShellSteps.Step.OFFER, steps.step());
        steps.refresh();
        assertTrue(s.did.isEmpty());
        assertFalse(steps.works());
    }

    @Test
    public void eachStepInItsTurnThenTheTestByItself() {
        Fake s = new Fake();
        ShellSteps steps = new ShellSteps(s, false, false);
        steps.agree();
        assertEquals(ShellSteps.Step.INSTALL, steps.step());
        s.installed = true;
        steps.refresh();
        assertEquals(ShellSteps.Step.START, steps.step());
        s.running = true;
        steps.refresh();
        assertEquals(ShellSteps.Step.PERMIT, steps.step());
        steps.refresh();
        assertEquals("asked once, not on every look", "[request]", s.did.toString());
        s.granted = true;
        steps.permission(true);
        assertEquals(ShellSteps.Step.TESTING, steps.step());
        steps.refresh();
        assertEquals("[request, test]", s.did.toString());
        assertFalse("not before the test passed", steps.works());
        steps.tested(GOOD);
        assertEquals(ShellSteps.Step.PASSED, steps.step());
        assertTrue(steps.works());
        // Shizuku stopped (the phone restarted): it does not work until started again; no new test is needed then.
        s.running = false;
        steps.refresh();
        assertEquals(ShellSteps.Step.START, steps.step());
        assertFalse(steps.works());
    }

    @Test
    public void aPassedTestIsRememberedWhileTheShellIsThere() {
        Fake s = new Fake();
        s.installed = s.running = s.granted = true;
        ShellSteps steps = new ShellSteps(s, true, true);
        assertEquals(ShellSteps.Step.PASSED, steps.step());
        assertTrue(s.did.isEmpty());
        s.running = false;
        assertEquals("without the shell it does not work, whatever was tested",
                ShellSteps.Step.START, new ShellSteps(s, true, true).step());
    }

    @Test
    public void whatTheFirmwareLacksIsSaidAndNotTriedAgainByItself() {
        Fake s = new Fake();
        s.installed = s.running = s.granted = true;
        ShellSteps steps = new ShellSteps(s, false, false);
        steps.agree();
        steps.tested(new ShellSteps.Report(2000, true, false, null));
        assertEquals(ShellSteps.Step.FAILED, steps.step());
        assertFalse(steps.report().interceptable);
        steps.refresh();
        assertEquals(ShellSteps.Step.FAILED, steps.step());
        assertEquals("[test]", s.did.toString());
        steps.again();
        assertEquals(ShellSteps.Step.TESTING, steps.step());
        assertEquals("[test, test]", s.did.toString());
        steps.tested(new ShellSteps.Report(2000, false, true, null));
        assertEquals(ShellSteps.Step.FAILED, steps.step());
        steps.again();
        steps.tested(new ShellSteps.Report(2000, true, true, "SecurityException"));
        assertEquals("an error is no pass", ShellSteps.Step.FAILED, steps.step());
    }

    @Test
    public void refusedInShizukuAndOldAndroid() {
        Fake s = new Fake();
        s.installed = s.running = true;
        ShellSteps steps = new ShellSteps(s, false, false);
        steps.agree();
        steps.permission(false);
        assertEquals(ShellSteps.Step.DENIED, steps.step());
        steps.refresh();
        assertEquals("not asked again by itself", "[request]", s.did.toString());
        steps.again();
        assertEquals("[request, request]", s.did.toString());
        steps.decline();
        assertEquals(ShellSteps.Step.OFFER, steps.step());

        Fake old = new Fake();
        old.sdk = 32;
        old.installed = old.running = old.granted = true;
        ShellSteps o = new ShellSteps(old, true, true);
        assertEquals(ShellSteps.Step.OLD_ANDROID, o.step());
        assertTrue(old.did.isEmpty());
    }

    @Test
    public void theShellsAnswerIsReadBack() {
        ShellSteps.Report r = ShellSteps.Report.parse(GOOD.line());
        assertTrue(r.passed());
        assertEquals(2000, r.uid);
        ShellSteps.Report bad = ShellSteps.Report.parse("uid=2000;permission=true;interceptable=false;error=");
        assertFalse(bad.passed());
        assertNull(bad.error);
        assertEquals("NoSuchMethodException: a; b",
                ShellSteps.Report.parse("uid=2000;permission=true;interceptable=true;error=NoSuchMethodException: a; b").error);
        assertFalse(ShellSteps.Report.parse(null).passed());
        assertFalse(ShellSteps.Report.parse("hello").passed());
        assertFalse(ShellSteps.Report.parse("uid=x;permission=true;interceptable=true;error=").passed());
    }
}
