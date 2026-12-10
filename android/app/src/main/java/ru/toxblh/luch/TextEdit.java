// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * One key of a TV's keyboard applied to the text field being edited on this phone (ControlService): the field's text
 * and selection before, the text and selection after, or what the field itself is asked to do (the Enter action of
 * a one-line field, the next field for Tab, copy, cut, paste). Plain Java with a JVM test.
 */
final class TextEdit {
    /** What the field is asked to do besides its text. */
    enum Action { NONE, IME_ENTER, NEXT_FIELD, PREVIOUS_FIELD, COPY, CUT, PASTE }

    final String text;
    /** The selection after (start == end: the cursor). */
    final int start, end;
    /** Whether the text changed (it is set), else only the selection moved, or nothing. */
    final boolean changed;
    final Action action;

    private TextEdit(String text, int start, int end, boolean changed, Action action) {
        this.text = text;
        this.start = start;
        this.end = end;
        this.changed = changed;
        this.action = action;
    }

    private static TextEdit text(String t, int cursor) {
        return new TextEdit(t, cursor, cursor, true, Action.NONE);
    }

    private static TextEdit select(String t, int start, int end) {
        return new TextEdit(t, start, end, false, Action.NONE);
    }

    private static TextEdit act(String t, int start, int end, Action a) {
        return new TextEdit(t, start, end, false, a);
    }

    /**
     * {@code kind} (with {@code ch} for a character) on {@code text} whose selection is {@code selStart}…{@code
     * selEnd} (-1, or out of range: the end). {@code shift}: arrows, Home and End extend the selection, Tab goes back.
     * {@code multiline}: Enter is a new line there, else the field's Enter action.
     */
    static TextEdit apply(String text, int selStart, int selEnd, KeyText.Kind kind, char ch, boolean shift,
            boolean multiline) {
        String t = text == null ? "" : text;
        int n = t.length();
        int a = selStart < 0 || selStart > n ? n : selStart, b = selEnd < 0 || selEnd > n ? a : selEnd;
        // a: where the selection was anchored, b: where it ends now (its moving end); lo…hi what it covers
        int lo = Math.min(a, b), hi = Math.max(a, b);
        switch (kind) {
            case CHAR:
                return text(t.substring(0, lo) + ch + t.substring(hi), lo + 1);
            case ENTER:
                if (!multiline) return act(t, a, b, Action.IME_ENTER);
                return text(t.substring(0, lo) + '\n' + t.substring(hi), lo + 1);
            case BACKSPACE:
                if (lo != hi) return text(t.substring(0, lo) + t.substring(hi), lo);
                if (lo == 0) return select(t, 0, 0);
                int back = Character.isLowSurrogate(t.charAt(lo - 1)) && lo >= 2
                        && Character.isHighSurrogate(t.charAt(lo - 2)) ? 2 : 1;
                return text(t.substring(0, lo - back) + t.substring(hi), lo - back);
            case DELETE:
                if (lo != hi) return text(t.substring(0, lo) + t.substring(hi), lo);
                if (hi >= n) return select(t, n, n);
                int fwd = Character.isHighSurrogate(t.charAt(hi)) && hi + 1 < n
                        && Character.isLowSurrogate(t.charAt(hi + 1)) ? 2 : 1;
                return text(t.substring(0, lo) + t.substring(hi + fwd), lo);
            case LEFT:
                if (shift) return select(t, a, step(t, b, -1));
                return lo != hi ? select(t, lo, lo) : select(t, step(t, lo, -1), step(t, lo, -1));
            case RIGHT:
                if (shift) return select(t, a, step(t, b, 1));
                return lo != hi ? select(t, hi, hi) : select(t, step(t, hi, 1), step(t, hi, 1));
            case UP:
            case DOWN: {
                int to = line(t, b, kind == KeyText.Kind.UP ? -1 : 1);
                return shift ? select(t, a, to) : select(t, to, to);
            }
            case HOME: {
                int to = t.lastIndexOf('\n', b - 1) + 1;
                return shift ? select(t, a, to) : select(t, to, to);
            }
            case END: {
                int nl = t.indexOf('\n', b);
                int to = nl < 0 ? n : nl;
                return shift ? select(t, a, to) : select(t, to, to);
            }
            case SELECT_ALL:
                return select(t, 0, n);
            case TAB:
                return act(t, a, b, shift ? Action.PREVIOUS_FIELD : Action.NEXT_FIELD);
            case COPY:
                return act(t, a, b, Action.COPY);
            case CUT:
                return act(t, a, b, Action.CUT);
            case PASTE:
                return act(t, a, b, Action.PASTE);
            default:
                return act(t, a, b, Action.NONE);
        }
    }

    /** One character from {@code at} towards {@code dir}, a surrogate pair as one. */
    private static int step(String t, int at, int dir) {
        if (dir < 0) {
            if (at <= 0) return 0;
            return at >= 2 && Character.isLowSurrogate(t.charAt(at - 1)) && Character.isHighSurrogate(t.charAt(at - 2))
                    ? at - 2 : at - 1;
        }
        if (at >= t.length()) return t.length();
        return at + 1 < t.length() && Character.isHighSurrogate(t.charAt(at)) && Character.isLowSurrogate(t.charAt(at + 1))
                ? at + 2 : at + 1;
    }

    /** The same column on the line above ({@code dir} -1) or below (1), as far as that line goes; the ends past them. */
    private static int line(String t, int at, int dir) {
        int to = column(t, at, dir);
        // the column counts UTF-16 units: never between the halves of a pair
        return to > 0 && to < t.length() && Character.isLowSurrogate(t.charAt(to))
                && Character.isHighSurrogate(t.charAt(to - 1)) ? to - 1 : to;
    }

    private static int column(String t, int at, int dir) {
        int start = t.lastIndexOf('\n', at - 1) + 1, col = at - start;
        if (dir < 0) {
            if (start == 0) return 0;
            int prevStart = t.lastIndexOf('\n', start - 2) + 1;
            return Math.min(prevStart + col, start - 1);
        }
        int nl = t.indexOf('\n', at);
        if (nl < 0) return t.length();
        int nextEnd = t.indexOf('\n', nl + 1);
        if (nextEnd < 0) nextEnd = t.length();
        return Math.min(nl + 1 + col, nextEnd);
    }
}
