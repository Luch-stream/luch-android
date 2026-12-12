// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Each pairing step an AirPlay TV gets wrong (FakeTvs.AirPlay2's {@code fault}) is named in the failure the phone shows
 * and in its log line: /pair-pin-start, M2 (busy, unavailable, the lockout with its countdown), M4 (a wrong code, the
 * TV's proof), M6 (its identity sealed wrong or without its identifier), pair-verify's V2 and V4. A signature in M6 that
 * does not match the TV's key (a local LG test receiver on LG's AirPlay SDK "AirPlay;2.3.1-f.1"; pyatv does not check
 * it) is a warning naming M6, and the pairing is kept. As luchd's airplay tests and luch-parity pair_codes.json's
 * {@code pair_step} rows.
 */
public class AirPlayStepTest {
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

    /** A fake LG that gets {@code fault} wrong, without HomeKit's throttle (no waits between the tries here). */
    static FakeTvs.AirPlay2 lg(String fault, Integer lockedS) throws Exception {
        FakeTvs.AirPlay2 tv = FakeTvs.AirPlay2.lg("6476", lockedS);
        tv.throttle = false;
        tv.fault = fault;
        return tv;
    }

    /** A show to {@code tv} with {@code codes} typed as asked: how it ended ("ok" or the failure). */
    static Object show(FakeTvs.AirPlay2 tv, String... codes) throws Exception {
        AirPlayGateTest.Person p = new AirPlayGateTest.Person();
        for (String c : codes) p.typed.add(c);
        AirPlayGateTest.Show s = new AirPlayGateTest.Show(tv.tv(), p);
        Object end = s.end();
        s.link.close();
        return end;
    }

    private boolean logged(String words) {
        synchronized (said) {
            for (String l : said) if (l.startsWith("Living room TV: AirPlay pairing") && l.contains(words)) return true;
        }
        return false;
    }

    /**
     * Every fault the fake TV has (HapDevice.FAULTS, each one forced here): how the show ends, its words ending with
     * the step, the log line, and the person's words (null: said as it is). "ok": paired, with M6's warning.
     */
    @Test
    public void eachFaultNamesItsStep() throws Exception {
        String verifyEnd = "not_allowed: it did not take this phone's pairing";
        String[][] cases = {
                {"pin_start", "the TV did not show a code: it answered the request to show a code with 500 (pin-start)",
                        "the TV did not show a code: it answered the request to show a code with 500 (pin-start)",
                        "PIN_START"},
                {"m2_busy", "it is busy pairing with another device (M2)", "it is busy pairing with another device (M2)",
                        "BUSY"},
                {"m2_unavailable", "it does not pair now (M2)", "it does not pair now (M2)", "UNAVAILABLE"},
                {"m4_bad_proof", "the TV could not prove it knows the code (M4)",
                        "M4: the TV could not prove it knows the code (M4)", "PROOF"},
                {"m6_no_identifier", "the TV did not confirm itself at the last step: it sent no identifier (M6)",
                        "M6: the TV did not confirm itself at the last step: it sent no identifier (M6)", "LAST_STEP"},
                {"m6_undecryptable", "the TV did not confirm itself at the last step: its answer did not open (M6)",
                        "M6: the TV did not confirm itself at the last step: its answer did not open (M6)", "LAST_STEP"},
                {"m6_short_key", "the TV did not confirm itself at the last step: it sent no key (M6)",
                        "M6: the TV did not confirm itself at the last step: it sent no key (M6)", "LAST_STEP"},
                {"m6_bad_signature", "ok", "M6: warning: the TV's signature does not match its key", null},
                {"m6_no_signature", "ok", "M6: warning: the TV sent no signature", null},
                {"v2_bad_signature", verifyEnd + " (V2)", "pair-verify: the TV is not the one paired with (V2)", "VERIFY"},
                {"v2_undecryptable", verifyEnd + " (V2)", "pair-verify: the TV's answer did not open (V2)", "VERIFY"},
                {"v4_refused", verifyEnd + " (V4)", "pair-verify: the TV refused this phone's key (V4)", "VERIFY"},
                {"pin_start_drop", "(pin-start)", "(pin-start)", "GENERIC"},
                {"m4_drop", "(M4)", "M4: ", "GENERIC"},
        };
        java.util.Set<String> forced = new java.util.HashSet<>();
        for (String[] c : cases) {
            forced.add(c[0]);
            said.clear();
            AirPlayGate.reset();
            AirPlayPlay.pairings = AirPlayPairings.memory();
            try (FakeTvs.AirPlay2 tv = lg(c[0], null)) {
                Object end = show(tv, "6476", "6476");
                if ("ok".equals(c[1])) {
                    assertEquals(c[0], "ok", end);
                    assertNotNull(c[0], AirPlayPlay.pairings.get(tv.tv().id));
                } else {
                    assertTrue(c[0] + ": " + end, end instanceof java.io.IOException);
                    String w = ((Exception) end).getMessage();
                    assertTrue(c[0] + ": " + w, w.endsWith(c[1]));
                    PairWords pw = PairWords.of(w);
                    assertNotNull(c[0] + ": " + w, pw);
                    assertEquals(c[0] + ": " + w, c[3], pw.kind.name());
                    assertEquals(c[0], Hap.stepIn(c[1]), pw.step);
                }
                assertTrue(c[0] + ": " + said, logged(c[2]));
                for (String l : said) {
                    assertTrue(c[0] + ": " + l, !l.contains("code_first:") && !l.contains("busy:")
                            && !l.contains("not_allowed:"));
                }
            }
        }
        assertEquals("each fault forced", HapDevice.FAULTS, forced);
    }

    /** The special cases as they were, with their step: a wrong code (asked again, then three times), the lockout. */
    @Test
    public void aWrongCodeAndTheLockoutKeepTheirWordsWithTheStep() throws Exception {
        try (FakeTvs.AirPlay2 tv = lg(null, null)) {
            Object end = show(tv, "0000", "0000", "0000");
            assertTrue(String.valueOf(end), end instanceof Link.Failure);
            assertEquals("airplay_wrong_code", ((Link.Failure) end).code);
            assertTrue(((Exception) end).getMessage(), ((Exception) end).getMessage().endsWith("(M4)"));
            assertTrue(said.toString(), logged("M4: the code or password is wrong (M4)"));
        }
        said.clear();
        AirPlayGate.reset();
        try (FakeTvs.AirPlay2 tv = lg(null, 200)) {
            Object end = show(tv, "6476");
            assertTrue(String.valueOf(end), end instanceof Link.Failure);
            Link.Failure f = (Link.Failure) end;
            assertEquals("airplay_locked", f.code);
            assertTrue(f.detail, f.detail.startsWith(
                    "it refuses new tries for a while after wrong codes (M2): try again in "));
            assertEquals("M2", f.said.optString("step"));
            assertTrue(said.toString(), logged("(M2)"));
            assertNull("its own words", PairWords.of(f.getMessage()));
        }
    }

    /**
     * M6's signature that does not match the key the TV sent: paired all the same, a warning naming M6 logged; the
     * key it sent is the one pair-verify checks, strictly, and the next show goes in with it, no code.
     */
    @Test
    public void aTvWhoseM6SignatureIsWrongPairsWithAWarning() throws Exception {
        try (FakeTvs.AirPlay2 tv = lg("m6_bad_signature", null)) {
            assertEquals("ok", show(tv, "6476"));
            assertTrue(said.toString(), logged("M6: warning: the TV's signature does not match its key"));
            assertNotNull(AirPlayPlay.pairings.get(tv.tv().id));
            int shown = tv.shown.size();
            assertEquals("ok", show(tv));
            assertEquals("no new code", shown, tv.shown.size());
        }
    }

    /**
     * RTSP 453 while pairing is the TV busy playing, said as that with its step (at /pair-pin-start too: not "did not
     * show a code"); HomeKit's error 7 is busy pairing.
     */
    @Test
    public void a453WhilePairingIsBusyPlayingWithItsStep() throws Exception {
        for (String at : new String[]{"pin-start", "M2", "V2", "V4"}) {
            said.clear();
            AirPlayGate.reset();
            AirPlayPlay.pairings = AirPlayPairings.memory();
            try (FakeTvs.AirPlay2 tv = lg(null, null)) {
                if ("V4".equals(at)) tv.busyAtVerify = true;
                else tv.busyAt = at;
                Object end = show(tv, "6476");
                assertTrue(at + ": " + end, end instanceof Link.Failure);
                assertEquals(at, "busy", ((Link.Failure) end).code);
                assertEquals(at, "busy: it is busy playing for another device (" + at + ")",
                        ((Exception) end).getMessage());
                assertNull(at + ": its own words", PairWords.of(((Exception) end).getMessage()));
                assertEquals(at, at, Hap.stepIn(((Exception) end).getMessage()));
                assertTrue(at + ": " + said, logged("it is busy playing for another device (" + at + ")"));
            }
        }
    }

    /**
     * A transient pairing (no code shown) names its step too, said as it is (no "it will show a new code": none comes);
     * a 470 there is the next step, logged as one, and the code is asked.
     */
    @Test
    public void aTransientPairingNamesItsStepAsItIs() throws Exception {
        String[][] cases = {
                {"m2_busy", "busy: the pairing for this session: it is busy pairing with another device (M2)"},
                {"m4_bad_proof", "the pairing for this session: the TV could not prove it knows the code (M4)"},
                {"m4_drop", "(M4)"},
        };
        for (String[] c : cases) {
            said.clear();
            AirPlayGate.reset();
            try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
                tv.flags = 0;
                tv.fault = c[0];
                Object end = show(tv);
                assertTrue(c[0] + ": " + end, end instanceof java.io.IOException);
                String w = ((Exception) end).getMessage();
                assertTrue(c[0] + ": " + w, w.endsWith(c[1]));
                assertTrue(c[0] + ": " + w, w.contains(AirPlayPlay.ONE_SESSION));
                assertNull(c[0] + ": said as it is", PairWords.of(w));
                assertTrue(c[0] + ": " + said, logged("(for this session)"));
            }
        }
        said.clear();
        AirPlayGate.reset();
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            tv.flags = 0;
            tv.refuseTransient = true;
            tv.code = "1234";
            assertEquals("ok", show(tv, "1234"));
            assertTrue(said.toString(), logged("(for this session): M2: it asks for a code first (M2): pairing with its code"));
            for (String l : said) assertTrue(l, !l.contains("code_first"));
        }
    }

    /** A wrong code's why names the step the TV said it at; M4 when it names none. */
    @Test
    public void aWrongCodesWhyNamesItsStep() {
        assertEquals("wrong (M4)", AirPlayPlay.wrongAt(Hap.M4));
        assertEquals("M6", AirPlayPlay.wrongStep(AirPlayPlay.wrongAt(Hap.M6)));
        assertEquals("M4", AirPlayPlay.wrongStep(AirPlayPlay.WRONG_CODE));
        assertNull(AirPlayPlay.wrongStep(AirPlayPlay.FORGOTTEN));
        assertNull(AirPlayPlay.wrongStep(null));
    }

    /** A refusal of the request to show a code (403: a TV for its Home only) keeps its words, with "(pin-start)". */
    @Test
    public void aRefusedCodeKeepsTheAllowEveryoneWordsWithPinStart() throws Exception {
        try (FakeTvs.AirPlay2 tv = lg(null, null)) {
            tv.pinStartAnswer = 403;
            Object end = show(tv, "6476");
            assertTrue(String.valueOf(end), end instanceof Link.Failure);
            String w = ((Exception) end).getMessage();
            assertTrue(w, w.contains("allow AirPlay from everyone") && w.endsWith("(pin-start)"));
            assertNull("its own words", PairWords.of(w));
        }
    }

    /** The step is the last mark in the words, only one of the six: a TV's own name cannot supply it. */
    @Test
    public void theStepIsTheLastMarkAndOnlyOneOfTheSix() {
        assertEquals("M6", Hap.stepIn("Den (M2) TV: the TV did not confirm itself at the last step: it sent no key (M6)"));
        assertNull(Hap.stepIn("the TV answered out of turn (not M3)"));
        assertNull(Hap.stepIn("it broke (M3)"));
        assertEquals("the TV answered out of turn (not M6) (M6)", Hap.at("the TV answered out of turn (not M6)", "M6"));
        assertEquals("a (M2) b (M6)", Hap.at("a (M2) b", "M6"));
        assertEquals("x (M4)", Hap.at("x (M4)", "M6"));
    }

    /** The person's words for each step's failure, matched on the English words every sender says. */
    @Test
    public void thePersonsWordsForEachStep() {
        String[][] cases = {
                {"the TV did not show a code: it answered the request to show a code with 500 (pin-start)", "PIN_START", "pin-start"},
                {"busy: it is busy pairing with another device (M2)", "BUSY", "M2"},
                {"not_allowed: it does not pair now (M2)", "UNAVAILABLE", "M2"},
                {"the TV did not start the pairing: it sent no salt (M2)", "START", "M2"},
                {"the TV could not prove it knows the code (M4)", "PROOF", "M4"},
                {"the TV did not confirm itself at the last step: it sent no identifier (M6)", "LAST_STEP", "M6"},
                {"the TV is not the one paired with (V2)", "VERIFY", "V2"},
                {"it no longer knows this phone: the TV refused this phone's key (V4)", "VERIFY", "V4"},
        };
        for (String[] c : cases) {
            PairWords w = PairWords.of(c[0]);
            assertNotNull(c[0], w);
            assertEquals(c[0], c[1], w.kind.name());
            assertEquals(c[0], c[2], w.step);
        }
        assertNull(PairWords.of("the code or password is wrong (M4)"));
        assertNull(PairWords.of("airplay_locked: it refuses new tries for a while after wrong codes (M2): try again in 4 min"));
        assertNull(PairWords.of("it does not answer"));
        assertNull("not a code shown", PairWords.of("not_allowed: it refused this phone: allow AirPlay from everyone on "
                + "the same network in its AirPlay settings (pin-start)"));
        assertNull(PairWords.of("busy: it is busy playing for another device (M2)"));
        for (String own : new String[]{"code_first: it asks for a code first (M2)",
                "code_first: it does not take the fixed code of a pairing for one session (M4)",
                "not_allowed: it cannot take more paired devices (M2)",
                "not_allowed: it lets only the people of its Apple Home use it: allow everyone on the same network in "
                        + "its AirPlay settings or in the Home app (M2)",
                "it refused this computer: set \"Allow AirPlay for\" to \"Anyone on the Same Network\" (pin-start)",
                "the code or password is wrong (M4)",
                "it refuses new tries for a while after wrong codes (M2): try again in 4 min"}) {
            assertNull(own, PairWords.of(own));
        }
        // pair-verify: only a pairing the TV would not take is "no longer recognises"; a timeout, a reset as it is
        assertEquals("VERIFY", PairWords.of("not_allowed: it did not take this phone's pairing (V4)").kind.name());
        assertNull(PairWords.of("Read timed out (V2)"));
        assertNull(PairWords.of("Connection reset (V4)"));
        assertNull(PairWords.of("the pairing for this session: the TV could not prove it knows the code (M4)"));
        assertNull(PairWords.of("airplay_wrong_code: the code was wrong 3 times (M6)"));
        PairWords g = PairWords.of("the TV answered out of turn (not M6) (M6)");
        assertEquals("GENERIC", g.kind.name());
        assertEquals("M6", g.step);
        assertEquals(R.string.pair_step_generic, g.text());
        assertEquals(R.string.pair_step_last,
                PairWords.of("the TV did not confirm itself at the last step: its answer did not open (M6)").text());
    }
}
