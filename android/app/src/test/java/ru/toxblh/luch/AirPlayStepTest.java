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

    @Test
    public void eachPairSetupStepsFailureNamesItsStep() throws Exception {
        String[][] cases = {
                {"pin_start", "the TV did not show a code: it answered the request to show a code with 500 (pin-start)"},
                {"m2_busy", "it is busy pairing with another device (M2)"},
                {"m2_unavailable", "it does not pair now (M2)"},
                {"m4_bad_proof", "the TV could not prove it knows the code (M4)"},
                {"m6_no_identifier", "the TV did not confirm itself at the last step: it sent no identifier (M6)"},
                {"m6_undecryptable", "the TV did not confirm itself at the last step: its answer did not open (M6)"},
        };
        for (String[] c : cases) {
            said.clear();
            AirPlayGate.reset();
            try (FakeTvs.AirPlay2 tv = lg(c[0], null)) {
                Object end = show(tv, "6476");
                assertTrue(c[0] + ": " + end, end instanceof Exception);
                String w = ((Exception) end).getMessage();
                assertTrue(c[0] + ": " + w, w.endsWith(c[1]));
                assertTrue(c[0] + ": " + said, logged(c[1]));
                assertEquals(c[0], Hap.stepIn(c[1]), Hap.stepIn(w));
                assertNotNull(c[0] + ": the person's words", PairWords.of(w));
            }
        }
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
     * Pair-verify stays strict (pyatv's verify1 checks it too): a failure there names V2 or V4 in the log, and the TV
     * is paired again with its code (here it fails the verify again, and the show gives up).
     */
    @Test
    public void pairVerifysFailuresNameTheirStep() throws Exception {
        String[][] cases = {
                {"v2_bad_signature", "pair-verify: the TV is not the one paired with (V2)"},
                {"v4_refused", "pair-verify: the TV refused this phone's key (V4)"},
        };
        for (String[] c : cases) {
            said.clear();
            AirPlayGate.reset();
            AirPlayPlay.pairings = AirPlayPairings.memory();
            try (FakeTvs.AirPlay2 tv = lg(c[0], null)) {
                Object end = show(tv, "6476", "6476");
                assertTrue(c[0] + ": " + end, end instanceof Link.Failure);
                assertTrue(c[0] + ": " + said, logged(c[1]));
            }
        }
    }

    /** RTSP 453 while pairing is the TV busy playing, said as that with its step; HomeKit's error 7 is busy pairing. */
    @Test
    public void a453WhilePairingIsBusyPlayingWithItsStep() throws Exception {
        try (FakeTvs.AirPlay2 tv = lg(null, null)) {
            tv.busyAtVerify = true;
            Object end = show(tv, "6476");
            assertTrue(String.valueOf(end), end instanceof Link.Failure);
            assertEquals("busy", ((Link.Failure) end).code);
            assertEquals("busy: it is busy playing for another device (V4)", ((Exception) end).getMessage());
            assertNull("its own words", PairWords.of(((Exception) end).getMessage()));
        }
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
        PairWords g = PairWords.of("the TV answered out of turn (not M6) (M6)");
        assertEquals("GENERIC", g.kind.name());
        assertEquals("M6", g.step);
        assertEquals(R.string.pair_step_generic, g.text());
        assertEquals(R.string.pair_step_last,
                PairWords.of("the TV did not confirm itself at the last step: its answer did not open (M6)").text());
    }
}
