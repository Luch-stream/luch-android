// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * An AirPlay pairing failure in the person's words: its kind, read from the English words the pairing says (Hap,
 * AirPlayPlay; the same as luchd's, luch-win's and the Mac's), and the step it happened at ("pin-start", "M2", "M4",
 * "M6", "V2", "V4": {@link Hap#stepIn}). A wrong code and the lockout keep their own words (CastService.failureText,
 * PairCode), with the step in them. Plain Java: the strings are {@link #text}'s.
 */
final class PairWords {
    enum Kind { PIN_START, BUSY, UNAVAILABLE, START, PROOF, LAST_STEP, VERIFY, GENERIC }

    final Kind kind;
    final String step;

    private PairWords(Kind kind, String step) {
        this.kind = kind;
        this.step = step;
    }

    /**
     * Words said as they are, never as a step's (as luchd keeps them): a refusal that says what to do, a wrong code, the
     * lockout, a TV busy playing, a pairing for one session (no code shown: none comes after it).
     */
    static final String[] OWN = {"code or password is wrong", "the code was wrong", "refuses new tries", "Anyone on the Same Network",
            "allow AirPlay", "lets only the people of its Apple Home", "asks for a code first",
            "does not take the fixed code", "cannot take more paired devices", "busy playing for another device",
            AirPlayPlay.ONE_SESSION};

    /**
     * A kept pairing the TV would not take at pair-verify (Hap.Unpaired's words, AirPlayPlay.linkGated's last): only
     * these say the TV no longer knows this phone; any other failure at V2/V4 (a timeout, a reset) is said as it is.
     */
    static final String[] UNPAIRED = {"the TV's answer did not open", "another device answers at this address",
            "the TV is not the one paired with", "the TV refused this phone's key", "did not take this phone's pairing"};

    static boolean unpaired(String words) {
        for (String u : UNPAIRED) if (words.contains(u)) return true;
        return false;
    }

    /**
     * The kind of {@code words}, or null for words that are no named pairing step (said as they are): a wrong code and
     * the lockout keep their own words, and so do a refusal's own (a 403's "allow AirPlay for everyone", a 453's "busy
     * playing"). Only for words surely of an AirPlay pairing (CastService asks only for an AirPlay TV's show).
     */
    static PairWords of(String words) {
        String step = Hap.stepIn(words);
        if (step == null) return null;
        Kind k;
        for (String own : OWN) if (words.contains(own)) return null;   // their own words, as written
        if ("pin-start".equals(step) && words.contains("did not show a code")) k = Kind.PIN_START;
        else if (words.contains("busy pairing with another device")) k = Kind.BUSY;
        else if (words.contains("does not pair now")) k = Kind.UNAVAILABLE;
        else if (words.contains("did not start the pairing")) k = Kind.START;
        else if (words.contains("could not prove it knows the code")) k = Kind.PROOF;
        else if (words.contains("did not confirm itself at the last step")) k = Kind.LAST_STEP;
        else if (step.startsWith("V")) {
            if (!unpaired(words)) return null;
            k = Kind.VERIFY;
        }
        else k = Kind.GENERIC;
        return new PairWords(k, step);
    }

    /** Its string, formatted with the step. */
    int text() {
        switch (kind) {
            case PIN_START: return R.string.pair_step_pin_start;
            case BUSY: return R.string.pair_step_busy;
            case UNAVAILABLE: return R.string.pair_step_unavailable;
            case START: return R.string.pair_step_start;
            case PROOF: return R.string.pair_step_proof;
            case LAST_STEP: return R.string.pair_step_last;
            case GENERIC: return R.string.pair_step_generic;
            default: return R.string.pair_step_verify;
        }
    }
}
