// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import static ru.toxblh.luch.ScreenPlan.Act.END;
import static ru.toxblh.luch.ScreenPlan.Act.LAUNCH;
import static ru.toxblh.luch.ScreenPlan.Act.NOT_SHOWN;
import static ru.toxblh.luch.ScreenPlan.Act.OFFER;
import static ru.toxblh.luch.ScreenPlan.Act.READY;
import static ru.toxblh.luch.ScreenPlan.Act.TOAST;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class ScreenPlanTest {
    /** Every action from {@code from} to {@code to} ms with the screen up or not, stepped every 250 ms. */
    private static List<ScreenPlan.Act> run(ScreenPlan p, long from, long to, boolean shown) {
        List<ScreenPlan.Act> all = new ArrayList<>();
        for (long t = from; t <= to; t += 250) all.addAll(p.step(t, shown));
        return all;
    }

    private static int count(List<ScreenPlan.Act> acts, ScreenPlan.Act a) {
        int n = 0;
        for (ScreenPlan.Act x : acts) if (x == a) n++;
        return n;
    }

    @Test
    public void theScreenIsAlwaysStartedEvenWhenItsActivityExists() {
        // The player left in the background by Home is not "on the screen": the plan starts it anyway.
        assertEquals(Arrays.asList(LAUNCH), new ScreenPlan(ScreenPlan.CAST, 0).start());
        assertEquals(Arrays.asList(LAUNCH), new ScreenPlan(ScreenPlan.SESSION, 0).start());
    }

    @Test
    public void aCastSaysReadyOnlyOnceItsScreenIsUp() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 1000);
        p.start();
        assertTrue("nothing before the screen is up", run(p, 1000, 1700, false).isEmpty());
        assertEquals(Arrays.asList(READY), p.step(1800, true));
        assertFalse(p.unseen());
        assertTrue("ready once, then nothing", run(p, 2000, 120_000, true).isEmpty());
        assertTrue("going away later is not this plan's business", run(p, 2000, 120_000, false).isEmpty());
    }

    @Test
    public void aCastNotUpIsStartedAgainEachSecondThenSaidNotShown() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 0);
        p.start();
        List<ScreenPlan.Act> first = run(p, 0, ScreenPlan.CAST.giveUpMs - 250, false);
        assertEquals("checked at 1.5 s, then each second until 5 s", Arrays.asList(LAUNCH, LAUNCH, LAUNCH, LAUNCH), first);
        assertEquals(Arrays.asList(NOT_SHOWN, TOAST), p.step(ScreenPlan.CAST.giveUpMs, false));
        assertTrue("still waiting for the person", p.unseen());
        assertTrue(p.waiting());
    }

    @Test
    public void aCastWaitsAMinuteWithToastsThenEnds() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 0);
        p.start();
        run(p, 0, ScreenPlan.CAST.giveUpMs, false);
        long until = ScreenPlan.CAST.giveUpMs + ScreenPlan.WAIT_MS;
        List<ScreenPlan.Act> waiting = run(p, ScreenPlan.CAST.giveUpMs + 250, until - 250, false);
        assertEquals("a toast each 3.6 s", (ScreenPlan.WAIT_MS - 1) / ScreenPlan.TOAST_MS, count(waiting, TOAST));
        assertEquals("started again now and then", (ScreenPlan.WAIT_MS - 1) / ScreenPlan.WAIT_RETRY_MS, count(waiting, LAUNCH));
        assertEquals(0, count(waiting, NOT_SHOWN) + count(waiting, READY) + count(waiting, END));
        assertEquals(Arrays.asList(END), p.step(until, false));
        assertFalse(p.unseen());
        assertTrue("ended: nothing more", run(p, until, until + 10_000, true).isEmpty());
    }

    @Test
    public void aCastOpenedByThePersonWhileWaitingSaysReadyLate() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 0);
        p.start();
        run(p, 0, 20_000, false);
        assertEquals(Arrays.asList(READY), p.step(20_250, true));
        assertTrue(run(p, 20_500, 120_000, false).isEmpty());
    }

    @Test
    public void aSessionWithoutTheNotificationEndsAfterEightSeconds() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.SESSION, 0);
        p.start();
        List<ScreenPlan.Act> acts = run(p, 0, ScreenPlan.SESSION.giveUpMs - 250, false);
        assertEquals("the notification is asked for once, at 2 s", 1, count(acts, OFFER));
        assertTrue("toasts from 2 s", count(acts, TOAST) >= 2);
        assertEquals("its ready went with the ports: never again", 0, count(acts, READY) + count(acts, NOT_SHOWN));
        assertEquals(Arrays.asList(END), p.step(ScreenPlan.SESSION.giveUpMs, false));
    }

    @Test
    public void aSessionWithTheNotificationUpWaitsAMinuteFromItsStart() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.SESSION, 0);
        p.start();
        run(p, 0, 2000, false);
        p.offered(true);
        List<ScreenPlan.Act> acts = run(p, 2250, ScreenPlan.WAIT_MS - 250, false);
        assertEquals(0, count(acts, END));
        assertEquals(Arrays.asList(END), p.step(ScreenPlan.WAIT_MS, false));
    }

    @Test
    public void aSessionShownEndsNothingAndSaysNothing() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.SESSION, 0);
        p.start();
        run(p, 0, 3000, false);
        assertTrue(p.step(3250, true).isEmpty());
        assertTrue(run(p, 3500, 120_000, false).isEmpty());
    }

    @Test
    public void aCancelledPlanIsSilent() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 0);
        p.start();
        p.cancel();
        assertFalse(p.unseen());
        assertTrue(run(p, 0, 120_000, false).isEmpty());
    }

    @Test
    public void theMessagesTheSenderGets() throws Exception {
        assertEquals(new JSONObject("{\"t\":\"error\",\"code\":\"screen_not_shown\",\"for\":\"media\"}").toString(),
                ScreenPlan.notShown("media").toString());
        assertEquals(new JSONObject("{\"t\":\"stop\",\"by\":\"receiver\",\"reason\":\"screen_not_shown\"}").toString(),
                ScreenPlan.gaveUp().toString());
        assertEquals("{\"t\":\"media_ready\"}", ScreenPlan.ready("media", null).toString());
        assertEquals("{\"t\":\"photo_ready\"}", ScreenPlan.ready("photo", null).toString());
        assertEquals(new JSONObject("{\"t\":\"app_opened\",\"app\":\"youtube\"}").toString(),
                ScreenPlan.ready("open_app", "youtube").toString());
        assertNull("doc_ready comes from the screen once the file is in", ScreenPlan.ready("doc", null));
    }
}
