// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.HashMap;
import java.util.Map;

/**
 * The fingers on the on-screen gamepad as a gamepad's state. A finger keeps the control it came down on until it is
 * lifted, wherever it drifts; only among A, B, X and Y does it roll over to the next one. A stick is pushed from where
 * the thumb came down, not from its middle, so a thumb put down off centre moves nothing. No Android classes.
 */
final class PadTouch {
    /** A second touch of a stick this soon is its click (L3, R3), held as long as the finger is down. */
    static final long CLICK_MS = 250;
    private static final int[] BITS = new int[PadLayout.KEYS + 256];

    static {
        BITS[PadLayout.A] = 1;
        BITS[PadLayout.B] = 1 << 1;
        BITS[PadLayout.X] = 1 << 2;
        BITS[PadLayout.Y] = 1 << 3;
        BITS[PadLayout.VIEW] = 1 << 4;
        BITS[PadLayout.STEAM] = 1 << 5;
        BITS[PadLayout.MENU] = 1 << 6;
        BITS[PadLayout.LB] = 1 << 9;
        BITS[PadLayout.RB] = 1 << 10;
    }

    static final int UP = 1 << 11, DOWN = 1 << 12, LEFT = 1 << 13, RIGHT = 1 << 14;

    private static final class Finger {
        int control;
        float x0, y0, x, y;
        boolean click;
    }

    private PadLayout layout;
    private final Map<Integer, Finger> fingers = new HashMap<>();
    private final long[] lifted = {Long.MIN_VALUE / 2, Long.MIN_VALUE / 2};

    PadTouch(PadLayout layout) {
        this.layout = layout;
    }

    /** Another size of the screen: every finger lets go. */
    void layout(PadLayout l) {
        layout = l;
        fingers.clear();
    }

    /** A finger came down: the control it has now, NONE when it is not the gamepad's. */
    int down(int id, float x, float y, long ms) {
        int control = layout.at(x, y);
        if (control == PadLayout.NONE) return control;
        Finger f = new Finger();
        f.control = control;
        f.x0 = f.x = x;
        f.y0 = f.y = y;
        if (stick(control)) f.click = ms - lifted[control - PadLayout.LEFT_STICK] <= CLICK_MS;
        fingers.put(id, f);
        return control;
    }

    boolean has(int id) {
        return fingers.containsKey(id);
    }

    /** A finger of the gamepad's moved. Returns whether it is on another button now. */
    boolean move(int id, float x, float y) {
        Finger f = fingers.get(id);
        if (f == null) return false;
        f.x = x;
        f.y = y;
        if (!PadLayout.face(f.control)) return false;
        int now = layout.at(x, y);
        // Over the line by a little is still the old one: no flutter between two buttons.
        if (!PadLayout.face(now) || now == f.control
                || layout.get(f.control).outside(x, y) - layout.get(now).outside(x, y) < 4 * layout.unit) return false;
        f.control = now;
        return true;
    }

    void up(int id, long ms) {
        Finger f = fingers.remove(id);
        if (f != null && stick(f.control)) {
            // Only a tap starts a click: a thumb that has just steered and comes back does not.
            boolean tap = Math.hypot(f.x - f.x0, f.y - f.y0) < 10 * layout.unit;
            lifted[f.control - PadLayout.LEFT_STICK] = tap ? ms : Long.MIN_VALUE / 2;
        }
    }

    void clear() {
        fingers.clear();
    }

    boolean held(int control) {
        for (Finger f : fingers.values()) if (f.control == control) return true;
        return false;
    }

    /** Sets what the fingers hold now. */
    void state(InputWire.Pad p) {
        p.connected = true;
        p.buttons = 0;
        p.lx = p.ly = p.rx = p.ry = 0;
        p.lt = p.rt = 0;
        for (Finger f : fingers.values()) {
            p.buttons |= BITS[f.control];
            switch (f.control) {
                case PadLayout.DPAD:
                    p.buttons |= cross(f.x, f.y);
                    break;
                case PadLayout.LT:
                    p.lt = 65535;
                    break;
                case PadLayout.RT:
                    p.rt = 65535;
                    break;
                case PadLayout.LEFT_STICK:
                    p.lx = tilt(f, f.x - f.x0, f.y - f.y0);
                    p.ly = tilt(f, f.y - f.y0, f.x - f.x0);
                    if (f.click) p.buttons |= 1 << 7;
                    break;
                case PadLayout.RIGHT_STICK:
                    p.rx = tilt(f, f.x - f.x0, f.y - f.y0);
                    p.ry = tilt(f, f.y - f.y0, f.x - f.x0);
                    if (f.click) p.buttons |= 1 << 8;
                    break;
                default:
                    break;
            }
        }
    }

    /** The D-pad's directions from its middle: four, and the four between them; none right in the middle. */
    private int cross(float x, float y) {
        PadLayout.Control c = layout.get(PadLayout.DPAD);
        float dx = x - c.cx, dy = y - c.cy, far = (float) Math.hypot(dx, dy);
        if (far < 10 * layout.unit) return 0;
        int b = 0;
        float part = 0.383f * far;   // sin 22.5°
        if (dy < -part) b |= UP;
        if (dy > part) b |= DOWN;
        if (dx < -part) b |= LEFT;
        if (dx > part) b |= RIGHT;
        return b;
    }

    /** One axis of a stick pushed by ({@code along}, {@code across}), at its edge when the thumb went its radius. */
    private short tilt(Finger f, float along, float across) {
        float r = layout.get(f.control).hw, far = (float) Math.hypot(along, across);
        return (short) Math.round(32767 * along / Math.max(r, far));
    }

    private static boolean stick(int control) {
        return control == PadLayout.LEFT_STICK || control == PadLayout.RIGHT_STICK;
    }
}
