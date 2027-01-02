// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The fingers on the on-screen trackpads and keys, for a game that takes no gamepad. The right pad is a trackball, as a
 * Steam Controller's: it moves the mouse, rolls on after a flick and ticks as it turns; a tap is a click, a tap and a
 * press hold the button. The left pad is a wheel, a tick for each notch. The left stick is W, A, S and D. A finger that
 * holds a mouse button aims too. No Android classes: JVM-tested.
 */
final class PadMouse {
    interface Out {
        /** Relative motion in the sender's logical pixels, whole ones: a sender may round each step. */
        void moveBy(int dx, int dy);

        /** Wheel notches, positive down. */
        void notches(int down);

        void buttons(int b);

        void key(int code, boolean down);

        /** The ball turned on by a step, 0…1 as it is slow or fast. */
        void tick(float speed);

        /** A notch of the wheel, another way of the stick. */
        void detent();

        void later(Runnable r, long ms);
    }

    static final int KEY_W = 17, KEY_A = 30, KEY_S = 31, KEY_D = 32;
    static final long TAP_MS = 220, HOLD_AFTER_TAP_MS = 280, CLICK_MS = 60;
    /** Units (a dp or so) of a thumb's way between two ticks, and for a notch of the wheel. */
    static final float TICK = 10, NOTCH = 20;
    /** A thumb that wobbles less than this has not moved. */
    static final float SLOP = 4;
    /** The ball loses most of its speed in this time (to 1/e), and stands below STILL units a millisecond. */
    static final float ROLL_MS = 190, STILL = 0.03f, FLICK = 0.25f;
    /** Logical pixels of a screen 1280 of them wide, for a unit of the thumb's way. */
    static final float GAIN = 2.2f;
    /** Time over which the speed at which a thumb leaves is taken. */
    private static final long SPEED_MS = 50;

    private static final class Finger {
        PadLayout.Control c;
        float x0, y0, x, y, scrolled;
        long downAt, lastAt;
        boolean moved, holds;
        int keys;
        /** The newest steps: when, x, y. */
        final float[] sx = new float[16], sy = new float[16];
        final long[] st = new long[16];
        int steps;
    }

    private final Out out;
    private float unit = 1;
    private double area = 1;
    private final Map<Integer, Finger> fingers = new HashMap<>();
    private final Set<Integer> down = new HashSet<>();
    private double restX, restY;
    private float turned;
    private float vx, vy;
    private long rolledAt;
    private long tapAt = Long.MIN_VALUE / 2;
    private int click, buttons;
    private int clicks;

    PadMouse(Out out) {
        this.out = out;
    }

    void unit(float pixels) {
        unit = pixels;
    }

    /** How wide the sender's screen is, in its logical pixels. */
    void area(int width) {
        area = width > 0 ? Math.max(0.5, width / 1280.0) : 1;
    }

    static boolean mine(PadLayout.Control c) {
        return c.id == PadLayout.BALL || c.id == PadLayout.WHEEL || c.id == PadLayout.WALK || c.key != 0 || c.button != 0;
    }

    boolean has(int id) {
        return fingers.containsKey(id);
    }

    boolean held(int control) {
        for (Finger f : fingers.values()) if (f.c.id == control) return true;
        return false;
    }

    /** Where the thumb on this control is; null with none. */
    float[] thumb(int control) {
        for (Finger f : fingers.values()) if (f.c.id == control) return new float[] {f.x, f.y, f.x0, f.y0};
        return null;
    }

    void down(int id, PadLayout.Control c, float x, float y, long t) {
        Finger f = new Finger();
        f.c = c;
        f.x0 = f.x = x;
        f.y0 = f.y = y;
        f.downAt = f.lastAt = t;
        if (c.id == PadLayout.BALL) {
            stop();   // a thumb on the ball holds it
            f.holds = t - tapAt < HOLD_AFTER_TAP_MS;
            tapAt = Long.MIN_VALUE / 2;
        }
        step(f, t);
        fingers.put(id, f);
        tell();
    }

    void move(int id, float x, float y, long t) {
        Finger f = fingers.get(id);
        if (f == null) return;
        float dx = x - f.x, dy = y - f.y;
        if (c(f, PadLayout.WALK)) {
            f.x = x;
            f.y = y;
            int keys = ways(f);
            if (keys != f.keys) {
                f.keys = keys;
                if (keys != 0) out.detent();
                tell();
            }
            return;
        }
        if (!f.moved && Math.hypot(x - f.x0, y - f.y0) < SLOP * unit) return;
        f.moved = true;   // from here on, without a jump: what the wobble took is in this step
        f.x = x;
        f.y = y;
        step(f, t);
        if (c(f, PadLayout.BALL) || f.c.button != 0) {
            turn(dx, dy, Math.max(1, t - f.lastAt));
        } else if (c(f, PadLayout.WHEEL)) {
            f.scrolled += dy;
            int n = (int) (f.scrolled / (NOTCH * unit));
            if (n != 0) {
                f.scrolled -= n * NOTCH * unit;
                out.notches(n);
                out.detent();
            }
        }
        f.lastAt = t;
    }

    /** A finger lifted. Returns whether the ball rolls on: {@link #roll} then, at each frame. */
    boolean up(int id, long t) {
        Finger f = fingers.remove(id);
        if (f == null) return false;
        boolean tap = !f.moved && t - f.downAt < TAP_MS;
        boolean rolls = false;
        if (c(f, PadLayout.BALL)) {
            if (tap && !f.holds) {
                click(InputWire.LEFT);
                tapAt = t;
            } else if (f.moved && !f.holds) {
                rolls = flick(f, t);
            }
        } else if (c(f, PadLayout.WHEEL) && tap) {
            click(InputWire.MIDDLE);
        }
        tell();
        return rolls;
    }

    /** The ball's next frame. Returns whether it still turns. */
    boolean roll(long t) {
        if (vx == 0 && vy == 0) return false;
        long dt = Math.max(0, Math.min(50, t - rolledAt));
        rolledAt = t;
        if (dt == 0) return true;
        float k = (float) Math.exp(-dt / ROLL_MS);
        turn((vx + vx * k) / 2 * dt, (vy + vy * k) / 2 * dt, dt);
        vx *= k;
        vy *= k;
        if (Math.hypot(vx, vy) < STILL * unit) stop();
        return vx != 0 || vy != 0;
    }

    /** Everything let go. */
    void clear() {
        fingers.clear();
        stop();
        click = 0;
        clicks++;
        tapAt = Long.MIN_VALUE / 2;
        tell();
    }

    private void stop() {
        vx = vy = 0;
    }

    private static boolean c(Finger f, int id) {
        return f.c.id == id;
    }

    private static void step(Finger f, long t) {
        int i = f.steps++ % f.st.length;
        f.st[i] = t;
        f.sx[i] = f.x;
        f.sy[i] = f.y;
    }

    /** The speed of the last moments; a thumb that stood still before it left does not roll the ball. */
    private boolean flick(Finger f, long t) {
        int oldest = -1;
        for (int i = f.steps - 1; i >= 0 && i > f.steps - f.st.length; i--) {
            if (t - f.st[i % f.st.length] > SPEED_MS) break;
            oldest = i % f.st.length;
        }
        if (oldest < 0) return false;
        long dt = t - f.st[oldest];
        if (dt < 4) return false;
        vx = (f.x - f.sx[oldest]) / dt;
        vy = (f.y - f.sy[oldest]) / dt;
        if (Math.hypot(vx, vy) < FLICK * unit) stop();
        rolledAt = t;
        return vx != 0 || vy != 0;
    }

    /** The ball turned by so many pixels of the thumb's screen in {@code dt} ms. */
    private void turn(float dx, float dy, long dt) {
        double way = Math.hypot(dx, dy) / unit, speed = way / dt;
        double k = GAIN * area * Touchpad.accel(speed) / unit;
        restX += dx * k;
        restY += dy * k;
        int ix = (int) restX, iy = (int) restY;
        restX -= ix;
        restY -= iy;
        if (ix != 0 || iy != 0) out.moveBy(ix, iy);
        turned += way;
        if (turned >= TICK) {
            turned %= TICK;   // one tick for a step, however far it went: they never queue up
            out.tick((float) Math.min(1, speed / 1.5));
        }
    }

    private int ways(Finger f) {
        float dx = f.x - f.x0, dy = f.y - f.y0, far = (float) Math.hypot(dx, dy);
        if (far < 0.28f * f.c.hw) return 0;
        float part = 0.383f * far;   // sin 22.5°
        return (dy < -part ? 1 : 0) | (dx < -part ? 2 : 0) | (dy > part ? 4 : 0) | (dx > part ? 8 : 0);
    }

    private void click(int button) {
        click = button;
        int n = ++clicks;
        tell();
        out.later(() -> {
            if (n != clicks) return;
            click = 0;
            tell();
        }, CLICK_MS);
    }

    /** Sends what changed of the keys and buttons the fingers hold. */
    private void tell() {
        Set<Integer> now = new HashSet<>();
        int b = click;
        for (Finger f : fingers.values()) {
            if (f.c.key != 0) now.add(f.c.key);
            b |= f.c.button;
            if (f.holds) b |= InputWire.LEFT;
            if ((f.keys & 1) != 0) now.add(KEY_W);
            if ((f.keys & 2) != 0) now.add(KEY_A);
            if ((f.keys & 4) != 0) now.add(KEY_S);
            if ((f.keys & 8) != 0) now.add(KEY_D);
        }
        for (Integer k : new HashSet<>(down)) {
            if (now.contains(k)) continue;
            down.remove(k);
            out.key(k, false);
        }
        for (Integer k : now) if (down.add(k)) out.key(k, true);
        if (b != buttons) {
            buttons = b;
            out.buttons(b);
        }
    }
}
