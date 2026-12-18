// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.List;

/**
 * The phone's calls as PROTOCOL.md 4r lists them, made from what Android's public API tells an app: the phone is
 * idle, ringing or off the hook, and, when the person allowed it, who the other side is. Plain logic, JVM-tested
 * against protocol/examples/calls.
 *
 * <p>What Android does not tell is not made up: an outgoing call is {@code active} from the moment it is dialled (no
 * {@code dialing}), a held call stays {@code active} (never {@code held}), and who hung up is not known ({@code end}
 * is {@code local} only for a hangup asked for through Luch, else {@code ended}). A call that stopped ringing with
 * nobody answering is {@code missed}, unless it was declined through Luch ({@code declined}). An ended call is in one
 * snapshot ({@link #take}) and then gone.
 */
final class CallTracker {
    enum Phone { IDLE, RINGING, OFFHOOK }

    /** One call of a snapshot; the fields a phone does not know stay null. */
    static final class Call {
        final String id;
        String state, dir, end, number, name, line;

        Call(String id, String state, String dir) {
            this.id = id;
            this.state = state;
            this.dir = dir;
        }

        Call copy() {
            Call c = new Call(id, state, dir);
            c.end = end;
            c.number = number;
            c.name = name;
            c.line = line;
            return c;
        }
    }

    private final List<Call> calls = new ArrayList<>();
    private Phone phone = Phone.IDLE;
    private int nextId;
    private boolean muted;
    /** Asked for through Luch since the last change of state: how the call that ends next ended. */
    private boolean declined, hungUp, answered;
    /** The number a computer asked to dial: the next outgoing call's. */
    private String dialed;
    /** Who the other side is, heard before the call it belongs to (the dialer's notification may come first). */
    private String earlyNumber, earlyName;
    private String line;

    CallTracker() {
        this(1);
    }

    /** {@code firstId}: the first call's id; ids count up from it and are never used again. */
    CallTracker(int firstId) {
        nextId = firstId;
    }

    /** The telephony's state changed. True when the list did. */
    synchronized boolean phone(Phone now) {
        Phone was = phone;
        if (now == was) return false;
        phone = now;
        switch (now) {
            case RINGING: {
                // From idle: an incoming call. While off the hook: a second one waiting.
                add("ringing", "in");
                break;
            }
            case OFFHOOK:
                if (was == Phone.RINGING) {
                    Call ringing = find("ringing");
                    boolean busy = find("active") != null;
                    if (ringing != null && (!busy || answered)) {
                        ringing.state = "active";
                    } else if (ringing != null) {
                        // A waiting call gone while the first goes on: declined here, or nobody took it.
                        end(ringing, declined ? "declined" : "missed");
                    }
                } else {
                    Call c = add("active", "out");
                    if (c.number == null) c.number = dialed;
                }
                dialed = null;
                break;
            default:
                for (Call c : calls) {
                    if (c.end != null) continue;
                    if ("ringing".equals(c.state)) end(c, declined ? "declined" : "missed");
                    else end(c, hungUp ? "local" : "ended");
                }
                dialed = null;
                earlyNumber = null;
                earlyName = null;
                muted = false;
                break;
        }
        declined = false;
        hungUp = false;
        answered = false;
        return true;
    }

    private Call add(String state, String dir) {
        Call c = new Call(String.valueOf(nextId++), state, dir);
        c.number = earlyNumber;
        c.name = earlyName;
        c.line = line;
        earlyNumber = null;
        earlyName = null;
        calls.add(c);
        return c;
    }

    private static void end(Call c, String how) {
        c.state = "ended";
        c.end = how;
    }

    private Call find(String state) {
        for (int i = calls.size() - 1; i >= 0; i--) if (state.equals(calls.get(i).state)) return calls.get(i);
        return null;
    }

    /** The newest call that is not over: whom a late number or name belongs to. */
    private Call newest() {
        Call ringing = find("ringing");
        return ringing != null ? ringing : find("active");
    }

    /**
     * Who the other side of the newest call is; null leaves what is known. Before any call it is kept for the next
     * one. True when the list changed.
     */
    synchronized boolean identity(String number, String name) {
        number = blank(number);
        name = blank(name);
        Call c = newest();
        if (c == null) {
            if (number != null) earlyNumber = number;
            if (name != null) earlyName = name;
            return false;
        }
        boolean changed = false;
        if (number != null && !number.equals(c.number)) {
            c.number = number;
            changed = true;
        }
        if (name != null && !name.equals(c.name)) {
            c.name = name;
            changed = true;
        }
        return changed;
    }

    /** The SIM or account the calls are on, in words; null on a phone with one. True when the list changed. */
    synchronized boolean line(String label) {
        line = blank(label);
        Call c = newest();
        if (c == null || (line == null ? c.line == null : line.equals(c.line))) return false;
        c.line = line;
        return true;
    }

    /** Luch declined the ringing call: when it stops ringing it was {@code declined}, not {@code missed}. */
    synchronized void declined() {
        declined = true;
    }

    /** Luch hung up: the calls that end next ended {@code local}. */
    synchronized void hungUp() {
        hungUp = true;
    }

    /** Luch answered the ringing call: a waiting one becomes the active one. */
    synchronized void answered() {
        answered = true;
    }

    /** What Luch asked for did not happen: the next end is the phone's own again. */
    synchronized void unmarked() {
        declined = false;
        hungUp = false;
        answered = false;
        dialed = null;
    }

    /** A computer asked to dial {@code number}: the outgoing call that follows is to it. */
    synchronized void dialed(String number) {
        dialed = blank(number);
    }

    /** The microphone's mute in the call. True when it changed. */
    synchronized boolean muted(boolean on) {
        if (muted == on) return false;
        muted = on;
        return true;
    }

    synchronized boolean muted() {
        return muted;
    }

    /** The call {@code id} names when it is not over, else null. */
    synchronized Call live(String id) {
        for (Call c : calls) if (c.id.equals(id) && c.end == null) return c.copy();
        return null;
    }

    /** Whether any call is not over. */
    synchronized boolean any() {
        for (Call c : calls) if (c.end == null) return true;
        return false;
    }

    /** The calls that are not over: what a computer that joins now is told. */
    synchronized List<Call> current() {
        List<Call> out = new ArrayList<>();
        for (Call c : calls) if (c.end == null) out.add(c.copy());
        return out;
    }

    /** Every call, the ones that just ended too; those are then forgotten (listed once). */
    synchronized List<Call> take() {
        List<Call> out = new ArrayList<>();
        for (java.util.Iterator<Call> i = calls.iterator(); i.hasNext(); ) {
            Call c = i.next();
            out.add(c.copy());
            if (c.end != null) i.remove();
        }
        return out;
    }

    private static String blank(String s) {
        if (s == null) return null;
        s = s.trim();
        return s.isEmpty() ? null : s;
    }
}
