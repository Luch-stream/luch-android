// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the on-screen gamepad's controls are, and whose a touch is. A finger beside a button still presses it: each
 * control reaches past what is drawn, and a touch in the reach of several is the nearest one's, so their zones never
 * overlap. No Android classes: JVM-tested.
 */
final class PadLayout {
    static final int NONE = -1, DPAD = 0, LEFT_STICK = 1, RIGHT_STICK = 2, A = 3, B = 4, X = 5, Y = 6, LB = 7, RB = 8,
            LT = 9, RT = 10, VIEW = 11, STEAM = 12, QUICK = 13, MENU = 14, PANEL = 15;

    /** One control as it is drawn: a circle of radius {@code hw}, or a rectangle of half sides hw and hh. */
    static final class Control {
        final int id;
        final float cx, cy, hw, hh, reach;
        final boolean round;

        Control(int id, float cx, float cy, float hw, float hh, boolean round, float reach) {
            this.id = id;
            this.cx = cx;
            this.cy = cy;
            this.hw = hw;
            this.hh = hh;
            this.round = round;
            this.reach = reach;
        }

        /** How far outside what is drawn a point is, 0 inside. */
        float outside(float x, float y) {
            float dx = Math.abs(x - cx), dy = Math.abs(y - cy);
            if (round) return Math.max(0, (float) Math.hypot(dx, dy) - hw);
            return (float) Math.hypot(Math.max(0, dx - hw), Math.max(0, dy - hh));
        }
    }

    /** One unit of the drawing (a dp on a screen 360 of them high), in pixels. */
    final float unit;
    final List<Control> controls = new ArrayList<>();

    /** The space that is free for the controls (the camera and the bars left out), in pixels. */
    PadLayout(float left, float top, float right, float bottom, float density) {
        float w = right - left, h = bottom - top;
        // As large as the screen has room for, up to a third more than on a small phone: thumbs do not grow.
        float s = Math.min(w / density / 340f, h / density / 360f);
        unit = density * Math.max(0.6f, Math.min(1.3f, s));
        float stickY = bottom - 80 * unit, crossY = bottom - 214 * unit, shoulderY = bottom - 314 * unit;
        add(DPAD, left + 80 * unit, crossY, 62, 62, true, 26);
        add(LEFT_STICK, left + 108 * unit, stickY, 52, 52, true, 28);
        add(RIGHT_STICK, right - 108 * unit, stickY, 52, 52, true, 28);
        float faceX = right - 82 * unit, apart = 43 * unit;
        add(A, faceX, crossY + apart, 23, 23, true, 24);
        add(B, faceX + apart, crossY, 23, 23, true, 24);
        add(X, faceX - apart, crossY, 23, 23, true, 24);
        add(Y, faceX, crossY - apart, 23, 23, true, 24);
        add(LT, left + 46 * unit, shoulderY, 32, 20, false, 20);
        add(LB, left + 126 * unit, shoulderY, 32, 20, false, 20);
        add(RB, right - 126 * unit, shoulderY, 32, 20, false, 20);
        add(RT, right - 46 * unit, shoulderY, 32, 20, false, 20);
        // Between the shoulder buttons, or above them where the screen is upright.
        float middle = (left + right) / 2, y = w / unit >= 590 ? shoulderY : shoulderY - 56 * unit;
        int[] row = {VIEW, STEAM, QUICK, MENU, PANEL};
        for (int i = 0; i < row.length; i++) {
            add(row[i], middle + (i - 2) * 54 * unit, y, 19, 17, false, 12);
        }
    }

    private void add(int id, float cx, float cy, float hw, float hh, boolean round, float reach) {
        controls.add(new Control(id, cx, cy, hw * unit, hh * unit, round, reach * unit));
    }

    Control get(int id) {
        for (Control c : controls) if (c.id == id) return c;
        throw new IllegalArgumentException("control " + id);
    }

    /** Whose a touch here is: the nearest control whose reach it is in, NONE away from them all. */
    int at(float x, float y) {
        int best = NONE;
        float near = Float.MAX_VALUE;
        for (Control c : controls) {
            float d = c.outside(x, y);
            if (d <= c.reach && d < near) {
                near = d;
                best = c.id;
            }
        }
        return best;
    }

    static boolean face(int id) {
        return id >= A && id <= Y;
    }
}
