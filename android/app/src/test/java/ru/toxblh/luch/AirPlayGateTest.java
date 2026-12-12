// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * LUCH-6K, LUCH-5J against FakeTvs.AirPlay2, an LG that shows its code: while its code waits to be typed nothing more
 * goes to it from any show (each new try would put another code on its screen, and a TV may count it as a wrong one),
 * the same code is asked for again; the code typed pairs on the first try and every show waiting goes on. A TV locked
 * out after a wrong code gets nothing until its own retry delay is over, and the person reads how long. Cancel or the
 * TV closing pair-setup's connection lets the code go; a code typed after that goes nowhere. A TV that showed a code is
 * asked for it straight away next time. Each step is logged, a code only by its length.
 */
public class AirPlayGateTest {
    /** A person who types what the test hands over, when the test hands it; writes down each ask. */
    static class Person implements Link.Ui {
        final LinkedBlockingQueue<String> typed = new LinkedBlockingQueue<>();
        final List<String> asked = Collections.synchronizedList(new ArrayList<>());
        final List<String> askedAgain = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void allowOnTv() {
        }

        @Override
        public String code() {
            return null;
        }

        @Override
        public String airPlayCode(String tvName, boolean password, Integer hint, String why) throws InterruptedException {
            asked.add((password ? "password" : "code") + "|" + why);
            String t = typed.poll(20, TimeUnit.SECONDS);
            return t == null || t.isEmpty() ? null : t;
        }

        @Override
        public void airPlayCodeWaits(String tvName) {
            askedAgain.add(tvName);
        }
    }

    /** A show to {@code tv} on a thread of its own: its end (null: it went) in {@code ends}. */
    static final class Show {
        final OtherLink link;
        final LinkedBlockingQueue<Object> ends = new LinkedBlockingQueue<>();

        Show(OtherTv tv, Link.Ui ui) throws IOException {
            link = OtherLink.open(tv);
            Thread t = new Thread(() -> {
                try {
                    link.hello(new JSONObject(), "x", null, ui);
                    ends.add("ok");
                } catch (Exception e) {
                    ends.add(e);
                }
            }, "show");
            t.setDaemon(true);
            t.start();
        }

        Object end() throws InterruptedException {
            Object e = ends.poll(20, TimeUnit.SECONDS);
            if (e == null) throw new AssertionError("the show did not end");
            return e;
        }
    }

    final List<String> said = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void fresh() {
        AirPlayPlay.pairings = AirPlayPairings.memory();
        AirPlayGate.reset();
        AirPlayGate.say = said::add;
        AirPlayPlay.watchMs = 100;
    }

    @After
    public void clean() {
        AirPlayPlay.pairings = AirPlayPairings.memory();
        AirPlayGate.reset();
        AirPlayGate.say = s -> { };
        AirPlayPlay.watchMs = 500;
    }

    static void until(String what, java.util.function.BooleanSupplier ok) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (ok.getAsBoolean()) return;
            Thread.sleep(25);
        }
        throw new AssertionError("never: " + what);
    }

    @Test
    public void aTvShowingItsCodeGetsNoNewTryUntilItIsTyped() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            tv.code = "4821";
            OtherTv t = tv.tv();
            // two shows at once (a double tap, the gallery and the share screen): one try reaches the TV
            Person first = new Person(), second = new Person();
            Show a = new Show(t, first), b = new Show(t, second);
            until("a code asked", () -> first.asked.size() + second.asked.size() == 1);
            assertEquals("code", AirPlayGate.step(t.id));
            Person asker = first.asked.isEmpty() ? second : first, other = asker == first ? second : first;
            until("the other asked for the same code again", () -> other.askedAgain.size() == 1);
            int sent = tv.log.size();
            assertEquals(1, tv.shown.size());
            // more shows while the code waits: a photo, a reconnect, a tap every second
            List<Person> more = new ArrayList<>();
            List<Show> shows = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                Person p = new Person();
                more.add(p);
                shows.add(new Show(t, p));
            }
            until("each asked for the same code again", () -> {
                for (Person p : more) if (p.askedAgain.isEmpty()) return false;
                return true;
            });
            Thread.sleep(300);
            assertEquals("nothing went to the TV while its code waited", sent, tv.log.size());
            for (Person p : more) assertTrue("no new code asked", p.asked.isEmpty());

            asker.typed.add("4821");
            assertEquals("ok", a.end());
            assertEquals("ok", b.end());
            for (Show s : shows) assertEquals("ok", s.end());
            assertEquals("one code on the TV, one pair-setup, no wrong code", 1, tv.shown.size());
            assertEquals(1, tv.setupM1s.get());
            assertEquals(0, tv.wrong);
            assertTrue(other.asked.isEmpty());
            assertEquals("none", AirPlayGate.step(t.id));
            // each step logged, the code by its length only
            String log = String.join("\n", said);
            assertTrue(log, log.contains("asking it to show a code"));
            assertTrue(log, log.contains("waiting for it to be typed"));
            assertTrue(log, log.contains("code typed (4 characters), sending M3"));
            assertTrue(log, log.contains("M6: paired"));
            assertFalse("never the code itself", log.contains("4821"));
            a.link.close();
            b.link.close();
            for (Show s : shows) s.link.close();
        }
    }

    /**
     * The lockout is heard at M1, which goes only with a code typed: after the wrong code a new code is shown and asked
     * for (nothing to throttle at /pair-pin-start), the code typed meets the lockout (here longer than a code is kept
     * through: 200 s), and nothing more goes to the TV until its time is over.
     */
    @Test
    public void aLockedOutTvGetsNothingUntilItsTimeAndSaysHowLong() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            tv.code = "4821";
            tv.lockAfterWrong = 200;
            OtherTv t = tv.tv();
            Person p = new Person();
            p.typed.add("0000");
            p.typed.add("4821");
            Object e = new Show(t, p).end();
            assertTrue(String.valueOf(e), e instanceof Link.Failure);
            Link.Failure f = (Link.Failure) e;
            // the code typed after the wrong one: the TV said at M2 that it is locked out
            assertEquals("airplay_locked", f.code);
            assertTrue(f.getMessage(), f.getMessage().contains("try again in 4 min"));
            assertTrue(f.said.toString(), f.said.optLong("retry_s") > 190);
            assertEquals(java.util.Arrays.asList("code|null", "code|" + AirPlayPlay.wrongAt(Hap.M4)), p.asked);
            assertEquals("2 2 1", tv.shown.size() + " " + tv.setupM1s.get() + " " + tv.wrong);
            int sent = tv.log.size();
            for (int i = 0; i < 10; i++) {
                Person q = new Person();
                q.typed.add("4821");
                Object again = new Show(t, q).end();
                assertTrue(String.valueOf(again), again instanceof Link.Failure);
                assertEquals("airplay_locked", ((Link.Failure) again).code);
                assertTrue(again.toString(), again.toString().contains("try again in"));
                assertTrue("no code asked while locked out", q.asked.isEmpty());
            }
            assertEquals("nothing went to the TV while it was locked out", sent, tv.log.size());
            assertEquals("one wrong code in all", 1, tv.wrong);
            // its time over (the phone's clock and the TV's moved on)
            AirPlayGate.clock = () -> AirPlayGate.MONOTONIC.now() + 201_000;
            tv.lockedUntil = 0;
            Person later = new Person();
            later.typed.add("4821");
            assertEquals("ok", new Show(t, later).end());
            assertEquals(Collections.singletonList("code|null"), later.asked);
        }
    }

    @Test
    public void aLockoutSaysAtMostAnHourAndAMinuteWithoutADelay() {
        assertEquals(Long.valueOf(30_000), Hap.lockout(Tlv8.write(Tlv8.item(Tlv8.STATE, 2),
                Tlv8.item(Tlv8.ERROR, Tlv8.ERR_BACKOFF), Tlv8.item(Tlv8.RETRY_DELAY, 30))));
        assertEquals(Long.valueOf(60_000), Hap.lockout(Tlv8.write(Tlv8.item(Tlv8.STATE, 2),
                Tlv8.item(Tlv8.ERROR, Tlv8.ERR_BACKOFF))));
        assertEquals(Long.valueOf(60_000), Hap.lockout(Tlv8.write(Tlv8.item(Tlv8.STATE, 2),
                Tlv8.item(Tlv8.ERROR, Tlv8.ERR_MAX_TRIES))));
        assertEquals(Long.valueOf(3_600_000), Hap.lockout(Tlv8.write(Tlv8.item(Tlv8.STATE, 2),
                Tlv8.item(Tlv8.ERROR, Tlv8.ERR_BACKOFF), Tlv8.item(Tlv8.RETRY_DELAY, new byte[]{0, 0, 1, 0}))));
        assertNull(Hap.lockout(Tlv8.write(Tlv8.item(Tlv8.STATE, 2), Tlv8.item(Tlv8.ERROR, Tlv8.ERR_BUSY))));
        assertNull(Hap.lockout(Tlv8.write(Tlv8.item(Tlv8.STATE, 2), Tlv8.item(Tlv8.SALT, new byte[16]))));
        assertEquals("45 s", AirPlayGate.words(45_000));
        assertEquals("2 min", AirPlayGate.words(91_000));
    }

    @Test
    public void cancelLetsTheCodeGoAndTheNextShowAsksForANewOne() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherTv t = tv.tv();
            Person p = new Person();
            Show s = new Show(t, p);
            until("asked", () -> p.asked.size() == 1);
            p.typed.add("");   // Cancel
            Object e = s.end();
            assertTrue(String.valueOf(e), e instanceof Link.Refused);
            assertEquals("none", AirPlayGate.step(t.id));
            Person next = new Person();
            next.typed.add("1234");
            assertEquals("ok", new Show(t, next).end());
            assertEquals(2, tv.shown.size());
            assertTrue(next.askedAgain.isEmpty());
        }
    }

    @Test
    public void theTvClosingPairSetupTakesItsCodeAway() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherTv t = tv.tv();
            Person p = new Person();
            Show s = new Show(t, p);
            until("asked", () -> p.asked.size() == 1);
            synchronized (tv.open) {
                for (Socket c : tv.open) c.close();
            }
            Object e = s.end();
            assertTrue(String.valueOf(e), e instanceof Link.Failure);
            assertEquals("airplay_code_gone", ((Link.Failure) e).code);
            assertEquals("none", AirPlayGate.step(t.id));
            int sent = tv.log.size();
            p.typed.add("1234");   // typed late, into nothing
            Thread.sleep(200);
            assertEquals("a code typed with none waiting is not sent", sent, tv.log.size());
        }
    }

    @Test
    public void aCodeTypedAfterItsAskEndedGoesNowhere() throws Exception {
        CodeAsk a = new CodeAsk("Living room TV", true, false, 4, null);
        assertNull("let be", a.await(0));
        assertTrue(a.over());
        assertFalse("not taken, never a password", a.answer("4821"));
        CodeAsk b = new CodeAsk("Living room TV", true, false, 4, null);
        assertFalse("not a code", b.answer("12a4"));
        assertNull(b.await(1));
        CodeAsk c = new CodeAsk("Living room TV", true, false, 4, null);
        assertTrue(c.answer(" 48 21 "));
        assertEquals("4821", c.await(1));
    }

    @Test
    public void aTvThatShowedACodeIsAskedForItStraightAwayNextTime() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            tv.flags = 0;   // its /info says nothing of a code; transient pairing refused (an LG set so)
            tv.refuseTransient = true;
            OtherTv t = tv.tv();
            Person p = new Person();
            p.typed.add("1234");
            assertEquals("ok", new Show(t, p).end());
            assertEquals(1, tv.transientM1s.get());
            AirPlayPlay.pairings = AirPlayPairings.memory();   // forgotten here
            tv.known.clear();
            Person again = new Person();
            again.typed.add("1234");
            assertEquals("ok", new Show(t, again).end());
            assertEquals("no transient try first", 1, tv.transientM1s.get());
            assertEquals(Collections.singletonList("code|null"), again.asked);
        }
    }

    @Test
    public void aTvThatShowedACodeAndNowAsksForItsPasswordTakesThePassword() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherTv t = tv.tv();
            Person p = new Person();
            p.typed.add("1234");
            assertEquals("ok", new Show(t, p).end());
            AirPlayPlay.pairings = AirPlayPairings.memory();
            tv.known.clear();
            tv.pinStartAnswer = 401;   // its settings changed: a password, no code shown
            tv.password = "hunter2";
            Person again = new Person();
            again.typed.add("hunter2");
            assertEquals("ok", new Show(t, again).end());
            assertEquals(Collections.singletonList("password|null"), again.asked);
            assertFalse(AirPlayGate.showedCode(t.id));
            String log = String.join("\n", said);
            assertTrue(log, log.contains("password typed (7 characters)"));
            assertFalse(log, log.contains("hunter2"));
        }
    }

    @Test
    public void aSecondShowIsToldWhenItsTryGoes() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherTv t = tv.tv();
            Person p = new Person();
            List<String> told = Collections.synchronizedList(new ArrayList<>());
            Person q = new Person() {
                @Override
                public void airPlayTryGoes(String tvName) {
                    told.add(tvName);
                }
            };
            Show a = new Show(t, p);
            until("asked", () -> p.asked.size() == 1);
            Show b = new Show(t, q);
            until("asked again", () -> q.askedAgain.size() == 1);
            assertTrue(told.isEmpty());
            p.typed.add("1234");
            assertEquals("ok", a.end());
            assertEquals("ok", b.end());
            assertEquals(Collections.singletonList(t.name), told);
            a.link.close();
            b.link.close();
        }
    }

    @Test
    public void aStoppedShowGivesUpWaitingForAnothersCode() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherTv t = tv.tv();
            Person p = new Person(), q = new Person();
            Show a = new Show(t, p);
            until("asked", () -> p.asked.size() == 1);
            Show b = new Show(t, q);
            until("asked again", () -> q.askedAgain.size() == 1);
            b.link.close();
            Object e = b.end();
            assertTrue(String.valueOf(e), e instanceof Link.Refused);
            assertEquals("code", AirPlayGate.step(t.id));
            p.typed.add("1234");
            assertEquals("ok", a.end());
            a.link.close();
        }
    }
}
