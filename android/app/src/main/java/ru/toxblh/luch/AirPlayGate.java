// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * What holds tries to an AirPlay TV back, as luchd's airplay_gate (LUCH-6K, LUCH-5J): one try at a time to a TV, from
 * connecting until the code typed was checked; while its code waits to be typed (3 min, until the TV closes pair-setup's
 * connection, or the person's Cancel) a new show to it from anywhere (the share screen, the gallery, a photo, a
 * reconnect) sends it nothing, asks for the same code again and waits for that pairing; a TV that locked pair-setup out
 * after wrong codes gets nothing until its time is over ("try again in N s"). A TV that showed a code in this run is
 * asked for its code straight away next time (a transient pairing tried first may count as a wrong code there). Each
 * step is logged, a code only by its length. Plain Java: AirPlayPlay asks it, the tests and luch-parity drive it.
 */
final class AirPlayGate {
    /** How long a code waits to be typed: for a person to find the remote (luch-parity pair_codes.json ask_for_s). */
    static final long ASK_FOR_MS = 180_000;
    /** How often a show waiting on another try looks again (and whether it was stopped meanwhile). */
    static final long LOOK_MS = 200;

    /** Where the steps are written (the app's log; the tests read them). */
    interface Say {
        void line(String s);
    }

    static volatile Say say = s -> { };

    /** The time, in ms; the tests move it. */
    interface Clock {
        long now();
    }

    /** Monotonic: a clock set meanwhile (NTP, by hand) neither shortens nor lengthens a lockout. */
    static final Clock MONOTONIC = () -> System.nanoTime() / 1_000_000;

    static volatile Clock clock = MONOTONIC;

    /** One try to a TV: let through by {@link #enter}, over at {@link #leave}. */
    static final class Try {
        final String id, name;
        /** Its code is on the TV's screen, waiting to be typed. */
        volatile boolean codeWaits;

        Try(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private static final Object LOCK = new Object();
    private static final Map<String, Try> trying = new HashMap<>();
    private static final Map<String, Long> lockedUntil = new HashMap<>();
    private static final Set<String> showedCode = new HashSet<>();

    private AirPlayGate() {
    }

    /** Whether the show asking was stopped meanwhile. */
    interface Stopped {
        boolean stopped();
    }

    /**
     * Before any connection to {@code tv} for a show: the try, once no other goes on. While the TV is locked out a
     * {@code airplay_locked} failure, nothing sent. While its code waits, the person is asked for the same code again
     * ({@link Link.Ui#airPlayCodeWaits}) and this waits for that pairing to end; a stopped show gives up waiting.
     */
    static Try enter(OtherTv tv, Link.Ui ui, Stopped stopped) throws IOException {
        boolean told = false, waited = false;
        while (true) {
            boolean waits;
            synchronized (LOCK) {
                Long until = lockedUntil.get(tv.id);
                if (until != null) {
                    long left = until - clock.now();
                    if (left > 0) {
                        Link.Failure f = locked(left);
                        say.line(tv.name + ": AirPlay: not tried, " + f.getMessage());
                        throw f;
                    }
                    lockedUntil.remove(tv.id);
                }
                Try t = trying.get(tv.id);
                if (t == null) {
                    t = new Try(tv.id, tv.name);
                    trying.put(tv.id, t);
                    if (waited) say.line(tv.name + ": AirPlay: the other try is over, this one goes");
                    if (told && ui != null) ui.airPlayTryGoes(tv.name);
                    return t;
                }
                waits = t.codeWaits;
            }
            if (waits && !told) {
                told = true;
                say.line(tv.name + ": AirPlay: its code is on its screen, waiting to be typed: no new try, "
                        + "the same code asked for again");
                if (ui != null) ui.airPlayCodeWaits(tv.name);
            } else if (!waited) {
                say.line(tv.name + ": AirPlay: a try is going on already: this one waits for it");
            }
            waited = true;
            if (stopped.stopped()) throw new Link.Refused("cancelled", "stopped while another try went on", 0);
            synchronized (LOCK) {
                try {
                    if (trying.containsKey(tv.id)) LOCK.wait(LOOK_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new Link.Refused("cancelled", "interrupted", 0);
                }
            }
        }
    }

    /** The try is over: the next one waiting goes. */
    static void leave(Try t) {
        synchronized (LOCK) {
            if (trying.get(t.id) == t) trying.remove(t.id);
            t.codeWaits = false;
            LOCK.notifyAll();
        }
    }

    /**
     * The TV shows its code (/pair-pin-start done; pair-setup once it is typed), or asks for its password: it waits to be typed. A TV that showed a
     * code is asked for it straight away next time.
     */
    static void codeShown(Try t, boolean password) {
        synchronized (LOCK) {
            t.codeWaits = true;
            if (!password) showedCode.add(t.id);
        }
        say.line(t.name + ": AirPlay pairing: " + (password ? "its password asked for (pair-setup M1/M2 done)"
                : "it shows a code (pair-setup once it is typed)") + ", waiting for it to be typed");
    }

    /** The code waits no more: typed (and now checked), given up, its time up, or taken away by the TV. */
    static void codeOver(Try t, String how) {
        t.codeWaits = false;
        say.line(t.name + ": AirPlay pairing: " + how);
    }

    /** Whether {@code id} showed a code in this run (its code asked for straight away). */
    static boolean showedCode(String id) {
        synchronized (LOCK) {
            return showedCode.contains(id);
        }
    }

    /** It asks for its password now (its settings changed): what is typed for it is that. */
    static void asksPassword(String id) {
        synchronized (LOCK) {
            showedCode.remove(id);
        }
    }

    /** The TV locked pair-setup out for {@code ms}: nothing goes to it until then. */
    static void lock(String id, String name, long ms) {
        synchronized (LOCK) {
            lockedUntil.put(id, clock.now() + ms);
        }
        say.line(name + ": AirPlay pairing: it refuses new tries for " + words(ms));
    }

    /**
     * Where pairing with {@code id} stands, as luchd's Pairing step: "code" while its code waits, "locked" while it
     * refuses new tries, else "none".
     */
    static String step(String id) {
        synchronized (LOCK) {
            Long until = lockedUntil.get(id);
            if (until != null && until > clock.now()) return "locked";
            Try t = trying.get(id);
            return t != null && t.codeWaits ? "code" : "none";
        }
    }

    /** The failure of a TV that refuses new tries for {@code ms} more: its words, and {@code retry_s} for the screen. */
    static Link.Failure locked(long ms) {
        return locked(ms, null);
    }

    /** The lockout said at the pairing {@code step} (its words "... (M2): try again in 4 min"), null when none is known. */
    static Link.Failure locked(long ms, String step) {
        long s = Math.max(1, (ms + 999) / 1000);
        JSONObject said = new JSONObject();
        try {
            said.put("retry_s", s);
            if (step != null) said.put("step", step);
        } catch (JSONException impossible) {
            // a number always goes
        }
        return new Link.Failure("airplay_locked", "it refuses new tries for a while after wrong codes"
                + (step == null ? "" : " (" + step + ")") + ": try again in " + words(ms), said);
    }

    /** A wait as a person hears it: "45 s", "2 min". */
    static String words(long ms) {
        long s = Math.max(1, (ms + 999) / 1000);
        return s < 90 ? s + " s" : (s + 59) / 60 + " min";
    }

    /** For the tests: nothing held, nothing kept. */
    static void reset() {
        synchronized (LOCK) {
            trying.clear();
            lockedUntil.clear();
            showedCode.clear();
            LOCK.notifyAll();
        }
        clock = MONOTONIC;
    }
}
