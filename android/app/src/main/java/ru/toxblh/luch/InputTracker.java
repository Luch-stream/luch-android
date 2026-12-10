// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The sender's side of PROTOCOL.md 4i: the receiver's successive states turned into input events (what went down,
 * what moved, what was let go), as luchd's {@code input/state.rs} and the Mac's {@code InputTracker} do. A datagram
 * that is late, repeated or under another token brings nothing; key events count by their numbers (u16, wrap-around),
 * the held list lets go of keys whose up was lost; nothing heard for 500 ms with something held lets everything go.
 * Gamepads and the pen's details are read but not tracked: a phone injects neither. No Android classes: JVM-tested,
 * and luch-parity's input table runs through {@link #take} as the phone's receiving thread does.
 */
final class InputTracker {
    /** No datagram for this long while something is held: everything is let go. */
    static final long WATCHDOG_MS = 500;
    /** Logical pixels one notch scrolls on a smooth (touchpad) wheel, libinput's figure, as luchd. */
    static final double PX_PER_NOTCH = 15.0;
    static final int BTN_LEFT = 0x110, BTN_RIGHT = 0x111, BTN_MIDDLE = 0x112, BTN_SIDE = 0x113, BTN_EXTRA = 0x114,
            BTN_FORWARD = 0x115, BTN_BACK = 0x116;
    /** Pointer buttons in the order of the record's bits: left, right, middle, back, forward (as luchd). */
    private static final int[] BUTTONS = {BTN_LEFT, BTN_RIGHT, BTN_MIDDLE, BTN_BACK, BTN_FORWARD};

    /** One input event. Positions are fractions of the picture (0…1), relative motion and scrolling logical pixels. */
    static final class Event {
        enum Type { TOUCH_DOWN, TOUCH_MOVE, TOUCH_UP, PEN, PEN_OUT, POINTER_ABS, POINTER_REL, BUTTON, SCROLL, NOTCHES, KEY }

        final Type type;
        /** TOUCH_*: the contact's id. BUTTON, KEY: the evdev code. NOTCHES: vertical notches. */
        final int code;
        final boolean down;
        /** Positions (TOUCH_*, PEN, POINTER_ABS), motion (POINTER_REL, SCROLL), NOTCHES: horizontal in x. */
        final double x, y;
        /** PEN: touching (not hovering). SCROLL: the run ends. */
        final boolean flag;

        Event(Type type, int code, boolean down, double x, double y, boolean flag) {
            this.type = type;
            this.code = code;
            this.down = down;
            this.x = x;
            this.y = y;
            this.flag = flag;
        }

        static Event at(Type t, int id, double x, double y) {
            return new Event(t, id, false, x, y, false);
        }

        static Event button(Type t, int code, boolean down) {
            return new Event(t, code, down, 0, 0, false);
        }

        @Override
        public String toString() {
            switch (type) {
                case POINTER_ABS:
                    return String.format(java.util.Locale.ROOT, "pointer %.4f %.4f", x, y);
                case BUTTON:
                    return "button " + code + (down ? " down" : " up");
                case KEY:
                    return "key " + code + (down ? " down" : " up");
                default:
                    return String.format(java.util.Locale.ROOT, "%s %d %b %.4f %.4f %b", type, code, down, x, y, flag);
            }
        }
    }

    final long token;
    /** The last datagram taken, -1 before the first. */
    private long lastSeq = -1;
    /** When the last datagram was taken, -1 before the first. */
    private long lastRx = -1;
    private final TreeMap<Integer, int[]> fingers = new TreeMap<>();
    /** The stylus on or near the screen: x, y, touching (1/0); null when away. */
    private int[] pen;
    private InputWire.Pointer pointer;
    private int wheelRestY, wheelRestX;
    private boolean scrolling;
    /** The number of the last key event applied, -1 before the first. */
    private int keysApplied = -1;
    private final TreeSet<Integer> held = new TreeSet<>();

    InputTracker(long token) {
        this.token = token;
    }

    static double norm(int v) {
        return v / 65535.0;
    }

    /**
     * What the sender's receiving thread does with one datagram off its video socket: read it ({@code seal}: the
     * session's media key when sealed input was granted, so one in the clear is dropped), then {@link #apply} it. A
     * datagram of another kind, one that does not read or does not open brings nothing.
     */
    List<Event> take(byte[] buf, int len, MediaCrypt seal, long nowMs) {
        if (len < 1 || (buf[0] & 0xff) != InputWire.KIND) return Collections.emptyList();
        try {
            return apply(InputWire.parse(buf, len, seal), nowMs);
        } catch (InputWire.Bad dropped) {
            return Collections.emptyList();
        }
    }

    /** Whether anything is down: a contact, the stylus, a button, a key. */
    boolean busy() {
        return !fingers.isEmpty() || (pen != null && pen[2] != 0) || (pointer != null && pointer.buttons != 0)
                || !held.isEmpty();
    }

    /** The events a datagram brings, or none when it is late, repeated or not ours. */
    List<Event> apply(InputWire.Packet p, long nowMs) {
        if (p.token != token || (lastSeq >= 0 && !InputWire.newer(p.seq, lastSeq))) return Collections.emptyList();
        lastSeq = p.seq;
        lastRx = nowMs;
        List<Event> out = new ArrayList<>();
        for (Object r : p.records) {
            if (r instanceof InputWire.Touch) touch(((InputWire.Touch) r).contacts, out);
            else if (r instanceof InputWire.Pointer) pointer((InputWire.Pointer) r, out);
            else if (r instanceof InputWire.Keys) keys((InputWire.Keys) r, out);
        }
        return out;
    }

    /** Lets everything go when the receiver has fallen silent with something held. */
    List<Event> watchdog(long nowMs) {
        if (lastRx >= 0 && nowMs - lastRx >= WATCHDOG_MS && busy()) return releaseAll();
        return Collections.emptyList();
    }

    /** Everything up: the end of a session, control taken back, or a silent receiver. */
    List<Event> releaseAll() {
        List<Event> out = new ArrayList<>();
        touch(Collections.<InputWire.Contact>emptyList(), out);
        if (pointer != null) {
            InputWire.Pointer p = pointer;
            pointer(new InputWire.Pointer(0, p.absValid, p.smooth, p.x, p.y, p.relX, p.relY, p.wheelY, p.wheelX), out);
        }
        for (int code : held) out.add(Event.button(Event.Type.KEY, code, false));
        held.clear();
        return out;
    }

    private void touch(List<InputWire.Contact> cs, List<Event> out) {
        TreeMap<Integer, int[]> now = new TreeMap<>();
        InputWire.Contact stylus = null;
        for (InputWire.Contact c : cs) {
            if ((c.tool & 0x3f) == InputWire.TOOL_FINGER) now.put(c.id, new int[] {c.x, c.y});
            else if (stylus == null) stylus = c;   // one stylus at a time: the first one listed
        }
        for (int id : fingers.keySet()) {
            if (!now.containsKey(id)) out.add(Event.at(Event.Type.TOUCH_UP, id, 0, 0));
        }
        for (Map.Entry<Integer, int[]> e : now.entrySet()) {
            int[] raw = e.getValue(), old = fingers.get(e.getKey());
            if (old == null) {
                out.add(Event.at(Event.Type.TOUCH_DOWN, e.getKey(), norm(raw[0]), norm(raw[1])));
            } else if (old[0] != raw[0] || old[1] != raw[1]) {
                out.add(Event.at(Event.Type.TOUCH_MOVE, e.getKey(), norm(raw[0]), norm(raw[1])));
            }
        }
        fingers.clear();
        fingers.putAll(now);
        int[] next = stylus == null ? null
                : new int[] {stylus.x, stylus.y, (stylus.tool & InputWire.TOOL_HOVER) != 0 ? 0 : 1};
        if (pen != null && next == null) {
            out.add(Event.at(Event.Type.PEN_OUT, 0, 0, 0));
        } else if (next != null && (pen == null || !java.util.Arrays.equals(pen, next))) {
            out.add(new Event(Event.Type.PEN, 0, false, norm(next[0]), norm(next[1]), next[2] != 0));
        }
        pen = next;
    }

    private void pointer(InputWire.Pointer p, List<Event> out) {
        InputWire.Pointer old = pointer;
        pointer = p;
        if (old == null) {
            // The first record only sets where the running totals start; its position and buttons still count.
            if (p.absValid) out.add(Event.at(Event.Type.POINTER_ABS, 0, norm(p.x), norm(p.y)));
            for (int bit = 0; bit < BUTTONS.length; bit++) {
                if ((p.buttons & 1 << bit) != 0) out.add(Event.button(Event.Type.BUTTON, BUTTONS[bit], true));
            }
            return;
        }
        if (p.absValid && (!old.absValid || old.x != p.x || old.y != p.y)) {
            out.add(Event.at(Event.Type.POINTER_ABS, 0, norm(p.x), norm(p.y)));
        }
        int dx = p.relX - old.relX, dy = p.relY - old.relY;   // int arithmetic wraps as the totals do
        if (dx != 0 || dy != 0) out.add(Event.at(Event.Type.POINTER_REL, 0, dx / 16.0, dy / 16.0));
        int wy = p.wheelY - old.wheelY, wx = p.wheelX - old.wheelX;
        if (p.smooth) {
            if (wy != 0 || wx != 0) {
                scrolling = true;
                out.add(new Event(Event.Type.SCROLL, 0, false, wx / 120.0 * PX_PER_NOTCH, wy / 120.0 * PX_PER_NOTCH, false));
            } else if (scrolling) {
                // A repeat with the same totals: the fingers stopped or left.
                scrolling = false;
                out.add(new Event(Event.Type.SCROLL, 0, false, 0, 0, true));
            }
        } else if (wy != 0 || wx != 0) {
            // Whole notches only; a high-resolution wheel's part-notches wait for the rest.
            int ry = wheelRestY + wy, rx = wheelRestX + wx;
            int vertical = ry / 120, horizontal = rx / 120;
            wheelRestY = ry % 120;
            wheelRestX = rx % 120;
            if (vertical != 0 || horizontal != 0) {
                out.add(new Event(Event.Type.NOTCHES, vertical, false, horizontal, 0, false));
            }
        }
        for (int bit = 0; bit < BUTTONS.length; bit++) {
            boolean was = (old.buttons & 1 << bit) != 0, is = (p.buttons & 1 << bit) != 0;
            if (was != is) out.add(Event.button(Event.Type.BUTTON, BUTTONS[bit], is));
        }
    }

    private void keys(InputWire.Keys k, List<Event> out) {
        for (int i = 0; i < k.codes.length; i++) {
            int n = (k.first + i) & 0xffff;
            if (keysApplied >= 0 && !InputWire.newer16(n, keysApplied)) continue;
            keysApplied = n;
            int code = k.codes[i];
            boolean changed = k.down[i] ? held.add(code) : held.remove(code);
            if (changed) out.add(Event.button(Event.Type.KEY, code, k.down[i]));
        }
        // Up events lost with every repeat of them: the held list lets those keys go.
        List<Integer> stale = new ArrayList<>();
        outer:
        for (int code : held) {
            for (int h : k.held) if (h == code) continue outer;
            stale.add(code);
        }
        for (int code : stale) {
            held.remove(code);
            out.add(Event.button(Event.Type.KEY, code, false));
        }
    }
}
