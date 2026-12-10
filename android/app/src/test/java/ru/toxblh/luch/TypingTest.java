// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** A TV keyboard typing into a field on this phone: the keys as characters (KeyText), the edits (TextEdit). */
public class TypingTest {
    private static String typed(KeyText k, int... codes) {
        StringBuilder b = new StringBuilder();
        for (int c : codes) {
            if (k.modifier(Math.abs(c), c > 0)) continue;
            if (c > 0 && k.kind(c) == KeyText.Kind.CHAR) b.append(k.typed(c));
        }
        return b.toString();
    }

    @Test
    public void theUsLayout() {
        KeyText k = new KeyText();
        // h e l l o , space W (shift) o r l d ! (shift 1)
        assertEquals("hello, World!", typed(k, 35, 18, 38, 38, 24, 51, 57, 42, 17, -42, 24, 19, 38, 32, 42, 2, -42));
        assertEquals("1234567890-=[];'`\\,./", typed(k, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 26, 27, 39, 40, 41, 43,
                51, 52, 53));
        assertEquals("!@#$%^&*()_+{}:\"~|<>?", typed(k, 54, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 26, 27, 39, 40, 41,
                43, 51, 52, 53, -54));
        assertEquals("qazxsw", typed(k, 16, 30, 44, 45, 31, 17));
        assertEquals("7/*-+.0", typed(k, 71, 98, 55, 74, 78, 83, 82));   // the keypad
    }

    @Test
    public void capsLockTurnsLettersOnly() {
        KeyText k = new KeyText();
        assertEquals("AB1a!", typed(k, 58, -58, 30, 48, 2, 42, 30, 2, -42));
        assertEquals("a", typed(k, 58, -58, 30));   // off again
    }

    @Test
    public void shortcutsTypeNothing() {
        KeyText k = new KeyText();
        k.modifier(KeyText.KEY_LEFTCTRL, true);
        assertEquals(KeyText.Kind.SELECT_ALL, k.kind(KeyText.KEY_A));
        assertEquals(KeyText.Kind.PASTE, k.kind(KeyText.KEY_V));
        assertEquals(KeyText.Kind.NONE, k.kind(KeyText.KEY_Z));
        assertEquals(KeyText.Kind.BACKSPACE, k.kind(KeyText.KEY_BACKSPACE));
        k.releaseAll();
        assertEquals(KeyText.Kind.CHAR, k.kind(KeyText.KEY_Z));
        k.modifier(KeyText.KEY_LEFTALT, true);
        assertEquals(KeyText.Kind.NONE, k.kind(KeyText.KEY_Z));
        assertEquals(KeyText.Kind.NONE, new KeyText().kind(KeyText.KEY_ESC));   // Back, not text: ControlService's
        assertEquals(KeyText.Kind.ENTER, new KeyText().kind(KeyText.KEY_KPENTER));
    }

    private static String show(TextEdit e) {
        String t = e.text;
        int lo = Math.min(e.start, e.end), hi = Math.max(e.start, e.end);
        return lo == hi ? t.substring(0, lo) + "|" + t.substring(lo) : t.substring(0, lo) + "[" + t.substring(lo, hi) + "]"
                + t.substring(hi);
    }

    private static TextEdit key(String t, int s, int e, KeyText.Kind k) {
        return TextEdit.apply(t, s, e, k, (char) 0, false, false);
    }

    @Test
    public void typingReplacesTheSelection() {
        TextEdit e = TextEdit.apply("hello", 5, 5, KeyText.Kind.CHAR, '!', false, false);
        assertTrue(e.changed);
        assertEquals("hello!|", show(e));
        assertEquals("hX|lo", show(TextEdit.apply("hello", 1, 3, KeyText.Kind.CHAR, 'X', false, false)));
        assertEquals("ab|", show(TextEdit.apply("a", -1, -1, KeyText.Kind.CHAR, 'b', false, false)));
        assertEquals("b|", show(TextEdit.apply(null, -1, -1, KeyText.Kind.CHAR, 'b', false, false)));
    }

    @Test
    public void backspaceAndDelete() {
        assertEquals("hell|", show(key("hello", 5, 5, KeyText.Kind.BACKSPACE)));
        assertEquals("|hello", show(key("hello", 0, 0, KeyText.Kind.BACKSPACE)));
        assertFalse(key("hello", 0, 0, KeyText.Kind.BACKSPACE).changed);
        assertEquals("h|o", show(key("hello", 1, 4, KeyText.Kind.BACKSPACE)));
        assertEquals("|ello", show(key("hello", 0, 0, KeyText.Kind.DELETE)));
        assertEquals("hello|", show(key("hello", 5, 5, KeyText.Kind.DELETE)));
        assertEquals("a|", show(key("a😀", 3, 3, KeyText.Kind.BACKSPACE)));   // an emoji is one
        assertEquals("|a", show(key("😀a", 0, 0, KeyText.Kind.DELETE)));
    }

    @Test
    public void enterIsANewLineOrTheFieldsAction() {
        assertEquals(TextEdit.Action.IME_ENTER, key("hi", 2, 2, KeyText.Kind.ENTER).action);
        assertEquals("hi\n|", show(TextEdit.apply("hi", 2, 2, KeyText.Kind.ENTER, (char) 0, false, true)));
        assertEquals(TextEdit.Action.NEXT_FIELD, key("", 0, 0, KeyText.Kind.TAB).action);
        assertEquals(TextEdit.Action.PREVIOUS_FIELD, TextEdit.apply("", 0, 0, KeyText.Kind.TAB, (char) 0, true, false).action);
        assertEquals(TextEdit.Action.PASTE, key("", 0, 0, KeyText.Kind.PASTE).action);
    }

    @Test
    public void arrowsMoveAndShiftSelects() {
        assertEquals("hel|lo", show(key("hello", 4, 4, KeyText.Kind.LEFT)));
        assertEquals("|hello", show(key("hello", 0, 0, KeyText.Kind.LEFT)));
        assertEquals("h|ello", show(key("hello", 1, 4, KeyText.Kind.LEFT)));   // a selection collapses to its start
        assertEquals("hell|o", show(key("hello", 1, 4, KeyText.Kind.RIGHT)));
        TextEdit s = TextEdit.apply("hello", 4, 4, KeyText.Kind.LEFT, (char) 0, true, false);
        assertEquals(4, s.start);
        assertEquals(3, s.end);
        assertEquals("hel[l]o", show(s));
        assertEquals("[hello]", show(key("hello", 2, 2, KeyText.Kind.SELECT_ALL)));
        assertEquals("|hello", show(key("hello", 3, 3, KeyText.Kind.HOME)));
        assertEquals("hello|", show(key("hello", 3, 3, KeyText.Kind.END)));
    }

    @Test
    public void upAndDownKeepTheColumn() {
        String t = "abcd\nxy\nlonger";
        assertEquals("abcd\nxy|\nlonger", show(key(t, 3, 3, KeyText.Kind.DOWN)));   // col 3 on "xy": its end
        assertEquals("abcd\nxy\nlo|nger", show(key(t, 7, 7, KeyText.Kind.DOWN)));
        assertEquals("ab|cd\nxy\nlonger", show(key(t, 7, 7, KeyText.Kind.UP)));
        assertEquals("|abcd\nxy\nlonger", show(key(t, 2, 2, KeyText.Kind.UP)));
        assertEquals("abcd\nxy\nlonger|", show(key(t, 10, 10, KeyText.Kind.DOWN)));
        assertEquals("abcd\n|xy\nlonger", show(key(t, 6, 6, KeyText.Kind.HOME)));
        assertEquals("abcd\nxy|\nlonger", show(key(t, 5, 5, KeyText.Kind.END)));
    }

    /** Up or Down never stops between the halves of an emoji: the column counts UTF-16 units. */
    @Test
    public void upAndDownNeverSplitAPair() {
        String t = "\uD83D\uDE00\uD83D\uDE00\nabc";   // two emoji (4 units), then a line from 5
        assertEquals(0, key(t, 6, 6, KeyText.Kind.UP).start);   // column 1 is inside the first emoji: before it
        assertEquals(2, key(t, 8, 8, KeyText.Kind.UP).start);   // column 3 is inside the second
        assertEquals(7, key(t, 2, 2, KeyText.Kind.DOWN).start);  // a whole pair before: column 2 below
    }

    /** Caps Lock is let go with the rest when control ends: the next TV does not type in capitals. */
    @Test
    public void releaseAllTurnsCapsLockOff() {
        KeyText k = new KeyText();
        k.modifier(58, true);
        k.modifier(58, false);
        k.releaseAll();
        assertEquals("a", typed(k, 30));
    }
}
