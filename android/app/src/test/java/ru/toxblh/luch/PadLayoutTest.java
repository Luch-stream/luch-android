// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The on-screen gamepad: a finger beside a button presses it, and no two buttons want the same touch. */
public class PadLayoutTest {
    /** Width, height (pixels) and density: a Pixel on its side and upright, a small phone, a tablet both ways. */
    private static final float[][] SCREENS = {{2404, 1080, 2.625f}, {1080, 2404, 2.625f}, {1280, 720, 2f},
            {720, 1280, 2f}, {2560, 1600, 2f}, {1600, 2560, 2f}};

    private static PadLayout on(float[] s) {
        return new PadLayout(0, 0, s[0], s[1], s[2], false);
    }

    private static PadLayout[] both(float[] s) {
        return new PadLayout[] {on(s), new PadLayout(0, 0, s[0], s[1], s[2], true)};
    }

    @Test
    public void everyControlIsOnTheScreenAndNoneCoversAnother() {
        for (float[] s : SCREENS) for (PadLayout l : both(s)) {
            assertEquals(l.mouse ? 24 : 17, l.controls.size());
            for (PadLayout.Control c : l.controls) {
                String at = c.id + " on " + s[0] + "x" + s[1];
                assertTrue(at, c.cx - c.hw >= 0 && c.cx + c.hw <= s[0] && c.cy - c.hh >= 0 && c.cy + c.hh <= s[1]);
            }
            for (float x = 0; x < s[0]; x += 3) {
                for (float y = 0; y < s[1]; y += 3) {
                    int inside = 0, id = PadLayout.NONE;
                    for (PadLayout.Control c : l.controls) {
                        if (c.outside(x, y) == 0) {
                            inside++;
                            id = c.id;
                        }
                    }
                    assertTrue(inside + " controls drawn at " + x + "," + y + " on " + s[0] + "x" + s[1], inside <= 1);
                    if (inside == 1) assertEquals("what is seen is what is pressed", id, l.at(x, y));
                }
            }
        }
    }

    @Test
    public void aFingerThatMissesALittleStillPressesTheNearestOne() {
        for (float[] s : SCREENS) for (PadLayout l : both(s)) {
            for (PadLayout.Control c : l.controls) {
                for (int i = 0; i < 16; i++) {
                    double a = Math.PI * i / 8;
                    float dx = (float) Math.cos(a), dy = (float) Math.sin(a), d = 0;
                    while (c.outside(c.cx + dx * d, c.cy + dy * d) == 0) d++;
                    d += 5 * l.unit;
                    assertEquals("5 dp beside " + c.id + " on " + s[0] + "x" + s[1], c.id,
                            l.at(c.cx + dx * d, c.cy + dy * d));
                }
            }
            PadLayout.Control stick = l.get(l.mouse ? PadLayout.WALK : PadLayout.LEFT_STICK);
            assertEquals(stick.id, l.at(stick.cx, stick.cy + stick.hw + 20 * l.unit));
            if (s[0] > s[1]) assertEquals(PadLayout.NONE, l.at(s[0] / 2, s[1] - 40 * l.unit));
        }
    }

    private static InputWire.Pad state(PadTouch t) {
        InputWire.Pad p = new InputWire.Pad();
        t.state(p);
        return p;
    }

    @Test
    public void aFingerKeepsItsButtonAndRollsOverOnlyAmongTheFour() {
        PadLayout l = on(SCREENS[0]);
        PadTouch t = new PadTouch(l);
        PadLayout.Control a = l.get(PadLayout.A), b = l.get(PadLayout.B), rb = l.get(PadLayout.RB);
        assertEquals(PadLayout.A, t.down(3, a.cx, a.cy, 0));
        assertEquals(PadLayout.RB, t.down(4, rb.cx, rb.cy, 0));
        assertEquals(1 | 1 << 10, state(t).buttons);
        t.move(4, 0, 0);   // a thumb that drifts away holds on
        assertEquals(1 | 1 << 10, state(t).buttons);
        assertTrue(!t.move(3, (a.cx + b.cx) / 2 + l.unit, (a.cy + b.cy) / 2 - l.unit));   // on the line: no flutter
        assertTrue(t.move(3, b.cx, b.cy));
        assertEquals(1 << 1 | 1 << 10, state(t).buttons);
        t.up(3, 10);
        t.up(4, 10);
        assertTrue(state(t).neutral() && state(t).connected);
    }

    @Test
    public void theCrossHasEightWays() {
        PadLayout l = on(SCREENS[0]);
        PadLayout.Control c = l.get(PadLayout.DPAD);
        int[] want = {PadTouch.RIGHT, PadTouch.RIGHT | PadTouch.DOWN, PadTouch.DOWN, PadTouch.DOWN | PadTouch.LEFT,
                PadTouch.LEFT, PadTouch.LEFT | PadTouch.UP, PadTouch.UP, PadTouch.UP | PadTouch.RIGHT};
        for (int i = 0; i < 8; i++) {
            PadTouch t = new PadTouch(l);
            double a = Math.PI * i / 4;
            t.down(0, c.cx + (float) Math.cos(a) * 40 * l.unit, c.cy + (float) Math.sin(a) * 40 * l.unit, 0);
            assertEquals("way " + i, want[i], state(t).buttons);
        }
    }

    @Test
    public void aStickIsPushedFromWhereTheThumbCameDown() {
        PadLayout l = on(SCREENS[0]);
        PadLayout.Control c = l.get(PadLayout.LEFT_STICK);
        PadTouch t = new PadTouch(l);
        float x = c.cx + 30 * l.unit, y = c.cy;
        t.down(0, x, y, 1000);
        assertEquals(0, state(t).lx);
        t.move(0, x - c.hw / 2, y);
        assertEquals(-16384, state(t).lx, 2);
        t.move(0, x, y + 5 * c.hw);
        assertEquals(32767, state(t).ly);
        assertEquals(0, state(t).lx);
        t.up(0, 1100);
        t.down(0, x, y, 1200);
        assertEquals("steered before: no click", 0, state(t).buttons);
        t.up(0, 1250);
        t.down(0, x, y, 1350);
        assertEquals("tapped, and down again: L3", 1 << 7, state(t).buttons);
    }

    @Test
    public void theTriggersAreAllTheWayDown() {
        PadLayout l = on(SCREENS[0]);
        PadTouch t = new PadTouch(l);
        PadLayout.Control lt = l.get(PadLayout.LT);
        t.down(0, lt.cx, lt.cy, 0);
        assertEquals(65535, state(t).lt);
        assertEquals(0, state(t).rt);
    }
}
