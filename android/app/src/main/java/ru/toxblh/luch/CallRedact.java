// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * What the log and the reports may say of a phone call (PROTOCOL.md 4r, Privacy): its id, state and direction, its
 * number only as a count of digits, of its name only that there is one. Everything the calls code logs goes through
 * here; numbers and names themselves travel only inside {@code calls} and {@code call_cmd}.
 */
final class CallRedact {
    private CallRedact() {
    }

    /** "a number of 11 digits", "no number". */
    static String number(String number) {
        int digits = 0;
        for (int i = 0; number != null && i < number.length(); i++) {
            if (Character.isDigit(number.charAt(i))) digits++;
        }
        return digits == 0 ? "no number" : "a number of " + digits + " digits";
    }

    /** "call 3 ringing in, a number of 11 digits, a name". */
    static String call(CallTracker.Call c) {
        StringBuilder sb = new StringBuilder("call ").append(c.id).append(' ').append(c.state);
        if (c.end != null) sb.append(" (").append(c.end).append(')');
        if (c.dir != null) sb.append(' ').append(c.dir);
        sb.append(", ").append(number(c.number)).append(c.name == null ? ", no name" : ", a name");
        if (c.line != null) sb.append(", a line");
        return sb.toString();
    }

    /** The calls of a snapshot in one line. */
    static String calls(java.util.List<CallTracker.Call> calls) {
        if (calls.isEmpty()) return "no calls";
        StringBuilder sb = new StringBuilder();
        for (CallTracker.Call c : calls) sb.append(sb.length() == 0 ? "" : "; ").append(call(c));
        return sb.toString();
    }

    /** A {@code call_cmd} for the log: what it asks, never the number or the tones it carries. */
    static String cmd(CallsWire.Cmd c) {
        StringBuilder sb = new StringBuilder(String.valueOf(c.what));
        if (c.id != null) sb.append(" call ").append(c.id);
        if (c.number != null) sb.append(' ').append(number(c.number));
        if (c.tones != null) sb.append(' ').append(c.tones.length()).append(" tones");
        if (c.on != null) sb.append(c.on ? " on" : " off");
        return sb.toString();
    }

    /** A failure for the log: its kind only, since a telephony exception's message may name a number. */
    static String failure(Throwable e) {
        return e == null ? "unknown" : e.getClass().getSimpleName();
    }
}
