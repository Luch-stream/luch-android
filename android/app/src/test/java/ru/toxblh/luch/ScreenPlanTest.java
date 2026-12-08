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
        return run(p, from, to, shown, 250);
    }

    /** The same stepped every {@code every} ms (the mirror's stats loop looks once a second). */
    private static List<ScreenPlan.Act> run(ScreenPlan p, long from, long to, boolean shown, long every) {
        List<ScreenPlan.Act> all = new ArrayList<>();
        for (long t = from; t <= to; t += every) all.addAll(p.step(t, shown));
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
        assertEquals("checked at 1.5 s, then each second until said", Arrays.asList(LAUNCH, LAUNCH, LAUNCH, LAUNCH, LAUNCH),
                first);
        assertEquals(Arrays.asList(NOT_SHOWN, TOAST), p.step(ScreenPlan.CAST.giveUpMs, false));
        assertTrue("still waiting for the person", p.unseen());
        assertTrue(p.waiting());
    }

    @Test
    public void aCastIsNotSaidNotShownWithinTheOldAndroidDelayAfterHome() {
        // Android before 10 holds a start for 5 s after Home: a screen that comes at 5 s is not "not shown".
        assertTrue(ScreenPlan.CAST.giveUpMs > 6000 && ScreenPlan.CAST.giveUpMs <= 7000);
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 0);
        p.start();
        List<ScreenPlan.Act> early = run(p, 0, 6000, false);
        assertEquals(0, count(early, NOT_SHOWN) + count(early, TOAST) + count(early, END));
        assertEquals(Arrays.asList(READY), p.step(6000, true));
    }

    @Test
    public void aCastSteppedEachSecond() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 0);
        p.start();
        List<ScreenPlan.Act> acts = run(p, 1000, 6000, false, 1000);
        assertEquals("again at 2, 3, 4, 5 and 6 s", Arrays.asList(LAUNCH, LAUNCH, LAUNCH, LAUNCH, LAUNCH), acts);
        assertEquals(Arrays.asList(NOT_SHOWN, TOAST), p.step(7000, false));
        List<ScreenPlan.Act> waiting = run(p, 8000, 66_000, false, 1000);
        assertEquals(0, count(waiting, END) + count(waiting, NOT_SHOWN));
        assertEquals(Arrays.asList(END), p.step(67_000, false));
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
        assertEquals("no toast before 6 s: a slow TV may still bring the screen", 0,
                count(run(new ScreenPlan(ScreenPlan.SESSION, 0), 0, 5750, false), TOAST));
        assertEquals("one toast from 6 s", 1, count(acts, TOAST));
        assertEquals("its ready went with the ports: never again", 0, count(acts, READY) + count(acts, NOT_SHOWN));
        assertEquals(Arrays.asList(END), p.step(ScreenPlan.SESSION.giveUpMs, false));
    }

    @Test
    public void aSessionWhoseNotificationDidNotRiseEndsAfterEightSeconds() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.SESSION, 0);
        p.start();
        List<ScreenPlan.Act> acts = new ArrayList<>();
        for (long t = 1000; t <= 7000; t += 1000) {
            for (ScreenPlan.Act a : p.step(t, false)) {
                acts.add(a);
                if (a == OFFER) p.offered(false);   // notifications off, or not allowed
            }
        }
        assertEquals(1, count(acts, OFFER));
        assertEquals(0, count(acts, END));
        assertEquals(Arrays.asList(END), p.step(8000, false));
        assertFalse(p.unseen());
    }

    @Test
    public void aSessionSteppedEachSecondLikeTheStatsLoop() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.SESSION, 0);
        p.start();
        assertEquals(Arrays.asList(), p.step(1000, false));
        assertEquals(Arrays.asList(OFFER, LAUNCH), p.step(2000, false));
        p.offered(true);
        List<ScreenPlan.Act> acts = run(p, 3000, ScreenPlan.WAIT_MS - 1000, false, 1000);
        assertEquals(0, count(acts, END));
        assertTrue("toasts while it waits", count(acts, TOAST) >= 10);
        assertEquals(Arrays.asList(END), p.step(ScreenPlan.WAIT_MS, false));
    }

    @Test
    public void thePlateIsUpOnlyWhileTheScreenIsOpening() {
        ScreenPlan cast = new ScreenPlan(ScreenPlan.CAST, 0);
        cast.start();
        run(cast, 0, 6000, false);
        assertTrue("opening: the plate says what comes", cast.plateWanted());
        cast.step(7000, false);
        assertTrue(cast.waiting());
        assertFalse("not shown: the home screen is the person's again", cast.plateWanted());

        ScreenPlan session = new ScreenPlan(ScreenPlan.SESSION, 0);
        session.start();
        run(session, 0, 2000, false);
        session.offered(true);
        run(session, 2250, 8000, false);
        assertTrue(session.waiting());
        assertFalse("waiting for the notification's tap: no plate", session.plateWanted());

        ScreenPlan ended = new ScreenPlan(ScreenPlan.SESSION, 0);
        ended.start();
        run(ended, 0, 8000, false);
        assertFalse("ended", ended.plateWanted());

        ScreenPlan up = new ScreenPlan(ScreenPlan.CAST, 0);
        up.start();
        up.step(500, true);
        assertFalse("up", up.plateWanted());

        ScreenPlan cancelled = new ScreenPlan(ScreenPlan.CAST, 0);
        cancelled.cancel();
        assertFalse("cancelled", cancelled.plateWanted());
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

    /** open_app: of the starts the plan lets through (one each second), only the first opens the app. */
    @Test
    public void aPlanIsClaimedOnce() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 0);
        p.start();
        run(p, 0, 3000, false);
        assertTrue("the first start that comes up", p.claim());
        assertFalse("a repeat of it", p.claim());
        assertEquals(Arrays.asList(READY), p.step(3250, true));
        assertFalse("up: nothing to claim", p.claim());
    }

    @Test
    public void aWaitingPlanIsClaimedOnceWhenThePersonOpensLuch() {
        ScreenPlan p = new ScreenPlan(ScreenPlan.CAST, 0);
        p.start();
        run(p, 0, 10_000, false);
        assertTrue(p.waiting());
        assertTrue(p.claim());
        assertFalse(p.claim());
    }

    @Test
    public void anEndedOrCancelledPlanIsNotClaimed() {
        ScreenPlan ended = new ScreenPlan(ScreenPlan.CAST, 0);
        ended.start();
        run(ended, 0, ScreenPlan.CAST.giveUpMs + ScreenPlan.WAIT_MS, false);
        assertFalse(ended.unseen());
        assertFalse(ended.claim());
        ScreenPlan cancelled = new ScreenPlan(ScreenPlan.CAST, 0);
        cancelled.cancel();
        assertFalse(cancelled.claim());
    }
}
