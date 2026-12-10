// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * A TV keyboard's keys (evdev {@code KEY_*}, PROTOCOL.md 4i) as what they do in a text field on this phone: the
 * character of the US layout with Shift and Caps Lock, or an editing key. The modifiers are this class's state, kept
 * from the key events as they are carried out. Plain Java with a JVM test.
 */
final class KeyText {
    static final int KEY_ESC = 1, KEY_BACKSPACE = 14, KEY_TAB = 15, KEY_ENTER = 28, KEY_LEFTCTRL = 29,
            KEY_LEFTSHIFT = 42, KEY_RIGHTSHIFT = 54, KEY_LEFTALT = 56, KEY_SPACE = 57, KEY_CAPSLOCK = 58,
            KEY_KPENTER = 96, KEY_RIGHTCTRL = 97, KEY_RIGHTALT = 100, KEY_HOME = 102, KEY_UP = 103, KEY_PAGEUP = 104,
            KEY_LEFT = 105, KEY_RIGHT = 106, KEY_END = 107, KEY_DOWN = 108, KEY_PAGEDOWN = 109, KEY_DELETE = 111,
            KEY_LEFTMETA = 125, KEY_RIGHTMETA = 126, KEY_A = 30, KEY_C = 46, KEY_V = 47, KEY_X = 45, KEY_Z = 44;

    /** What a key does in a text field. */
    enum Kind { NONE, CHAR, BACKSPACE, DELETE, ENTER, TAB, LEFT, RIGHT, UP, DOWN, HOME, END, SELECT_ALL, COPY, CUT, PASTE }

    /** The US layout, by evdev code: without Shift, then with it; 0 where the key types nothing. */
    private static final char[] PLAIN = new char[128], SHIFTED = new char[128];

    static {
        put("1234567890-=", "!@#$%^&*()_+", 2);
        put("qwertyuiop[]", "QWERTYUIOP{}", 16);
        put("asdfghjkl;'`", "ASDFGHJKL:\"~", 30);
        put("\\zxcvbnm,./", "|ZXCVBNM<>?", 43);
        PLAIN[KEY_SPACE] = SHIFTED[KEY_SPACE] = ' ';
        // the keypad, as with Num Lock on: digits and its signs
        put("789-456+1230.", "789-456+1230.", 71);
        PLAIN[55] = SHIFTED[55] = '*';   // KEY_KPASTERISK
        PLAIN[98] = SHIFTED[98] = '/';   // KEY_KPSLASH
        PLAIN[117] = SHIFTED[117] = '=';   // KEY_KPEQUAL
    }

    private static void put(String plain, String shifted, int first) {
        for (int i = 0; i < plain.length(); i++) {
            PLAIN[first + i] = plain.charAt(i);
            SHIFTED[first + i] = shifted.charAt(i);
        }
    }

    private boolean leftShift, rightShift, leftCtrl, rightCtrl, leftAlt, rightAlt, leftMeta, rightMeta, capsLock;

    /** The character of {@code code} with these modifiers, 0 for none. Caps Lock turns letters only. */
    static char character(int code, boolean shift, boolean caps) {
        if (code < 0 || code >= PLAIN.length) return 0;
        char c = shift ? SHIFTED[code] : PLAIN[code];
        if (caps && Character.isLetter(c)) c = shift ? Character.toLowerCase(c) : Character.toUpperCase(c);
        return c;
    }

    /** A key went down or up: the modifiers follow; true when it was one (it does nothing else). */
    boolean modifier(int code, boolean down) {
        switch (code) {
            case KEY_LEFTSHIFT: leftShift = down; return true;
            case KEY_RIGHTSHIFT: rightShift = down; return true;
            case KEY_LEFTCTRL: leftCtrl = down; return true;
            case KEY_RIGHTCTRL: rightCtrl = down; return true;
            case KEY_LEFTALT: leftAlt = down; return true;
            case KEY_RIGHTALT: rightAlt = down; return true;
            case KEY_LEFTMETA: leftMeta = down; return true;
            case KEY_RIGHTMETA: rightMeta = down; return true;
            case KEY_CAPSLOCK:
                if (down) capsLock = !capsLock;
                return true;
            default:
                return false;
        }
    }

    boolean shift() {
        return leftShift || rightShift;
    }

    boolean ctrl() {
        return leftCtrl || rightCtrl;
    }

    /** Everything let go, Caps Lock too (control ends or another session takes it). */
    void releaseAll() {
        capsLock = false;
        leftShift = rightShift = leftCtrl = rightCtrl = leftAlt = rightAlt = leftMeta = rightMeta = false;
    }

    /** What a key's press does in a text field with the modifiers held now. */
    Kind kind(int code) {
        boolean ctrl = ctrl(), other = leftAlt || rightAlt || leftMeta || rightMeta;
        if (ctrl && !other) {
            switch (code) {
                case KEY_A: return Kind.SELECT_ALL;
                case KEY_C: return Kind.COPY;
                case KEY_X: return Kind.CUT;
                case KEY_V: return Kind.PASTE;
                default: break;
            }
        }
        switch (code) {
            case KEY_BACKSPACE: return Kind.BACKSPACE;
            case KEY_DELETE: return Kind.DELETE;
            case KEY_ENTER:
            case KEY_KPENTER:
                return Kind.ENTER;
            case KEY_TAB: return Kind.TAB;
            case KEY_LEFT: return Kind.LEFT;
            case KEY_RIGHT: return Kind.RIGHT;
            case KEY_UP: return Kind.UP;
            case KEY_DOWN: return Kind.DOWN;
            case KEY_HOME: return Kind.HOME;
            case KEY_END: return Kind.END;
            default: break;
        }
        if (ctrl || other) return Kind.NONE;   // a shortcut of the TV's keyboard types nothing
        return character(code, shift(), capsLock) != 0 ? Kind.CHAR : Kind.NONE;
    }

    /** The character a {@link Kind#CHAR} key types now. */
    char typed(int code) {
        return character(code, shift(), capsLock);
    }
}
