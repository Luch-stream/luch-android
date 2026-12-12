// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The LG field report (luchd 0.7.3, a 50UK6550PLD, webOS 2018) against FakeTvs.AirPlay2.lg: Show put the code on the TV
 * and said at once that it refuses tries after wrong codes, never a field to type it in. Each show sent pair-setup M1
 * right after /pair-pin-start; the TV counts each code it shows as a try and throttles M1 after it (HomeKit's backoff,
 * doubling: 1, 2, 4, 8 s...). And a TV saying "pair once" (statusFlags 0x200, an LG's 0x244) got a transient pair-setup
 * first, which such a TV checks against its own code. Now: its code at once, /pair-pin-start only until the code is
 * typed, then M1 to M6; a backoff at M2 up to 15 s waited out on the same connection, up to 2 min the code asked for
 * again with the wait, longer the lockout. As luchd's airplay tests (luch-linux 6c2664f1).
 */
public class AirPlayBackoffTest {
    /** AirPlayGateTest's person, also writing down the wait each ask came with. */
    static final class Person extends AirPlayGateTest.Person {
        final List<Long> waits = Collections.synchronizedList(new ArrayList<>());

        @Override
        public String airPlayCode(String tvName, boolean password, Integer hint, String why, long waitMs)
                throws InterruptedException {
            waits.add(waitMs);
            return airPlayCode(tvName, password, hint, why);
        }
    }

    @Before
    public void fresh() {
        AirPlayPlay.pairings = AirPlayPairings.memory();
        AirPlayGate.reset();
        AirPlayPlay.watchMs = 100;
    }

    @After
    public void clean() {
        AirPlayPlay.pairings = AirPlayPairings.memory();
        AirPlayGate.reset();
        AirPlayPlay.watchMs = 500;
    }

    /**
     * A TV whose flags say "pair once" (as OwnTone and pyatv read them: pairing needed) gets no transient try first,
     * and only /pair-pin-start until its code is typed; the code typed after the TV's first backoff (1 s) goes with M1
     * to M6 at once: one code, no wrong code, paired, its throttle started over.
     */
    @Test
    public void aTvThatPairsOnceShowsItsCodeAndPairSetupWaitsForIt() throws Exception {
        try (FakeTvs.AirPlay2 tv = FakeTvs.AirPlay2.lg("6476", null)) {
            OtherTv t = tv.tv();
            Person p = new Person();
            AirPlayGateTest.Show s = new AirPlayGateTest.Show(t, p);
            AirPlayGateTest.until("a code asked", () -> p.asked.size() == 1);
            assertEquals("only the code shown: " + tv.log, "0 0 1 0",
                    tv.transientM1s.get() + " " + tv.wrong + " " + tv.shown.size() + " " + tv.setupM1s.get());
            assertEquals(Collections.singletonList(0L), p.waits);
            Thread.sleep(1100);   // the person reads the code and types it
            p.typed.add("6476");
            assertEquals("ok", s.end());
            assertEquals("1 1 0", tv.shown.size() + " " + tv.setupM1s.get() + " " + tv.wrong);
            assertEquals("a pairing starts its throttle over", 0, tv.tries);
            s.link.close();
        }
    }

    /**
     * "Pair once" means its code straight away only on another maker's TV (feature bit 26 or 51): an Apple device
     * saying it (a Mac's 0x204, allowing anyone) takes a transient pairing, so that goes first, as before; no code.
     */
    @Test
    public void anAppleDeviceSayingPairOnceStillGetsATransientTryFirst() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            tv.flags = 0x204;
            tv.features = 1L | 1L << 9 | 1L << 38 | 1L << 46 | 1L << 48 | 1L << 49;   // no 26, no 51: Apple's
            Person p = new Person();
            AirPlayGateTest.Show s = new AirPlayGateTest.Show(tv.tv(), p);
            assertEquals("ok", s.end());
            assertEquals(tv.log.toString(), "1 0 1", tv.transientM1s.get() + " " + tv.shown.size() + " "
                    + tv.setupM1s.get());
            assertTrue("no code asked", p.asked.isEmpty());
            s.link.close();
        }
    }

    /**
     * The code typed within the TV's backoff (a fast typist): M2 says the retry delay, and M1 goes again after it on
     * the same connection, with no new /pair-pin-start (it would make a new code).
     */
    @Test
    public void aCodeTypedWithinTheBackoffGoesAgainAfterItWithTheSameCode() throws Exception {
        try (FakeTvs.AirPlay2 tv = FakeTvs.AirPlay2.lg("6476", null)) {
            Person p = new Person();
            p.typed.add("6476");
            long at = System.nanoTime();
            AirPlayGateTest.Show s = new AirPlayGateTest.Show(tv.tv(), p);
            assertEquals("ok", s.end());
            assertTrue("M1 again only after the delay", System.nanoTime() - at >= 900_000_000L);
            assertEquals(tv.log.toString(), "1 2 0 0",
                    tv.shown.size() + " " + tv.setupM1s.get() + " " + tv.wrong + " " + tv.transientM1s.get());
            assertEquals("asked once", 1, p.asked.size());
            s.link.close();
        }
    }

    /** A show stopped while the phone waits out the TV's backoff sends it nothing more: no M1 again, no code. */
    @Test
    public void aShowStoppedInTheBackoffSendsNothingMore() throws Exception {
        try (FakeTvs.AirPlay2 tv = FakeTvs.AirPlay2.lg("6476", null)) {
            Person p = new Person();
            AirPlayGateTest.Show s = new AirPlayGateTest.Show(tv.tv(), p);
            AirPlayGateTest.until("asked", () -> p.asked.size() == 1);
            p.typed.add("6476");
            AirPlayGateTest.until("M1 sent", () -> tv.setupM1s.get() == 1);
            Thread.sleep(100);
            s.link.close();
            Object e = s.end();
            assertTrue(String.valueOf(e), e instanceof Link.Refused);
            Thread.sleep(1300);
            assertEquals(tv.log.toString(), "1 1 0", tv.shown.size() + " " + tv.setupM1s.get() + " " + tv.wrong);
        }
    }

    /**
     * A backoff longer than the phone waits by itself but short enough for a person (15 s to 2 min): the code on the
     * screen is asked for again with the wait, the connection kept, nothing more sent; typed again before the wait is
     * over, it is kept and nothing goes to the TV. Longer: the lockout, said as one.
     */
    @Test
    public void aLongerBackoffGivesTheCodeBackWithTheWaitAndALongOneIsALockout() throws Exception {
        try (FakeTvs.AirPlay2 tv = FakeTvs.AirPlay2.lg("6476", 30)) {
            OtherTv t = tv.tv();
            Person p = new Person();
            p.typed.add("6476");
            AirPlayGateTest.Show s = new AirPlayGateTest.Show(t, p);
            AirPlayGateTest.until("the code asked again with its wait", () -> p.asked.size() == 2);
            assertEquals("code|" + AirPlayPlay.WAIT, p.asked.get(1));
            long w = p.waits.get(1);
            assertTrue(String.valueOf(w), w > 15_000 && w <= 30_000);
            assertEquals("code", AirPlayGate.step(t.id));
            assertEquals("1 1 0", tv.shown.size() + " " + tv.setupM1s.get() + " " + tv.wrong);
            int sent = tv.log.size();
            p.typed.add("6476");   // typed again at once: the TV still refuses tries
            AirPlayGateTest.until("asked again, too early", () -> p.asked.size() == 3);
            assertEquals("code|" + AirPlayPlay.EARLY, p.asked.get(2));
            assertTrue(String.valueOf(p.waits.get(2)), p.waits.get(2) > 15_000);
            // another show meanwhile: the same code asked for again, nothing sent
            Person q = new Person();
            AirPlayGateTest.Show b = new AirPlayGateTest.Show(t, q);
            AirPlayGateTest.until("the other asked for the same code again", () -> q.askedAgain.size() == 1);
            Thread.sleep(200);
            assertEquals("nothing went to the TV in its wait", sent, tv.log.size());
            p.typed.add("");   // Cancel
            s.end();
            b.link.close();
            b.end();
            s.link.close();
        }
        AirPlayGate.reset();
        try (FakeTvs.AirPlay2 tv = FakeTvs.AirPlay2.lg("6476", 200)) {
            Person p = new Person();
            p.typed.add("6476");
            Object e = new AirPlayGateTest.Show(tv.tv(), p).end();
            assertTrue(String.valueOf(e), e instanceof Link.Failure);
            assertEquals("airplay_locked", ((Link.Failure) e).code);
            assertTrue(e.toString(), ((Link.Failure) e).said.optLong("retry_s") > 120);
        }
    }

    /**
     * The fake LG as the field log shows it: each code shown is a try, and M1 waits 2^(n-1) s after the nth (luchd
     * 0.7.3 sent M1 at once after each and met 1, 2, 4, 8 s).
     */
    @Test
    public void theFakeLgCountsEachCodeShownAndDoublesItsBackoff() throws Exception {
        try (FakeTvs.AirPlay2 tv = FakeTvs.AirPlay2.lg("6476", null)) {
            OtherTv t = tv.tv();
            for (int i = 0; i < 4; i++) {
                Person p = new Person();
                AirPlayGateTest.Show s = new AirPlayGateTest.Show(t, p);
                AirPlayGateTest.until("asked", () -> p.asked.size() == 1 || !s.ends.isEmpty());
                p.typed.add("");   // Cancel
                s.end();
                s.link.close();
            }
            assertEquals("4 4", tv.shown.size() + " " + tv.tries);
            long left = tv.lockedUntil - System.currentTimeMillis();
            assertTrue(String.valueOf(left), left > 7000 && left <= 8000);
        }
    }
}
