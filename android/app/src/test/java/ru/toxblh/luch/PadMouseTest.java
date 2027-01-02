// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.Test;

/** The on-screen trackpads: a ball that rolls on and ticks, a wheel, W A S D, and nothing held when it is let go. */
public class PadMouseTest {
    private final PadLayout l = new PadLayout(0, 0, 2404, 1080, 2.625f, true);
    private int x, y, notches, ticks, detents, buttons;
    private final Set<Integer> held = new TreeSet<>();
    private final List<Integer> pressed = new ArrayList<>();
    private final List<Runnable> later = new ArrayList<>();
    private final PadMouse m = new PadMouse(new PadMouse.Out() {
        @Override
        public void moveBy(int dx, int dy) {
            x += dx;
            y += dy;
        }

        @Override
        public void notches(int down) {
            notches += down;
        }

        @Override
        public void buttons(int b) {
            buttons = b;
            pressed.add(b);
        }

        @Override
        public void key(int code, boolean down) {
            assertTrue("each key once", down ? held.add(code) : held.remove(code));
        }

        @Override
        public void tick(float speed) {
            assertTrue(speed >= 0 && speed <= 1);
            ticks++;
        }

        @Override
        public void detent() {
            detents++;
        }

        @Override
        public void later(Runnable r, long ms) {
            later.add(r);
        }
    });

    public PadMouseTest() {
        m.unit(l.unit);
        m.area(1280);
    }

    private PadLayout.Control on(int id, int finger, long t) {
        PadLayout.Control c = l.get(id);
        assertTrue(PadMouse.mine(c));
        m.down(finger, c, c.cx, c.cy, t);
        return c;
    }

    /** Moves by units over ms, a step each 8 ms; returns the time at its end. */
    private long slide(PadLayout.Control c, int finger, float dx, float dy, long t, int ms) {
        for (int i = 8; i <= ms; i += 8) m.move(finger, c.cx + dx * l.unit * i / ms, c.cy + dy * l.unit * i / ms, t + i);
        return t + ms;
    }

    @Test
    public void aSlowThumbIsNotLostAndTicksByItsWay() {
        PadLayout.Control c = on(PadLayout.BALL, 0, 0);
        long t = slide(c, 0, 50, 0, 0, 4000);   // 0.1 unit a step
        assertEquals("slow: 0.7 of the gain", 50 * PadMouse.GAIN * 0.7, x, 4);
        assertEquals(0, y);
        assertEquals(5, ticks, 1);
        assertFalse("put down gently: no roll", m.up(0, t + 100));
        assertTrue(pressed.isEmpty());
    }

    @Test
    public void aFlickRollsOnSlowsDownAndAThumbStopsIt() {
        PadLayout.Control c = on(PadLayout.BALL, 0, 0);
        long t = slide(c, 0, -80, 0, 0, 80);
        int byThumb = x, its = ticks;
        assertTrue(m.up(0, t));
        int before = x, first = 0, frames = 0;
        while (m.roll(t += 16)) {
            if (frames++ == 0) first = before - x;
            assertTrue("it comes to rest", frames < 200);
        }
        assertTrue("rolled on: " + x + " after " + byThumb, x < byThumb - 100);
        assertTrue("ticks as it rolls", ticks > its + 3);
        assertTrue("fastest at first", first * frames > before - x);
        c = on(PadLayout.BALL, 0, t + 1000);
        t = slide(c, 0, 80, 0, t + 1000, 80);
        assertTrue(m.up(0, t));
        m.roll(t + 16);
        on(PadLayout.BALL, 0, t + 20);
        int at = x;
        assertFalse(m.roll(t + 32));
        assertEquals(at, x);
    }

    @Test
    public void aTapClicksAndATapAndAPressHold() {
        on(PadLayout.BALL, 0, 0);
        m.up(0, 80);
        assertEquals(InputWire.LEFT, buttons);
        PadLayout.Control c = on(PadLayout.BALL, 0, 200);
        later.get(0).run();
        assertEquals("held on", InputWire.LEFT, buttons);
        long t = slide(c, 0, 40, 0, 200, 80);
        assertTrue(x > 0);
        assertFalse(m.up(0, t));
        assertEquals(0, buttons);
        on(PadLayout.WHEEL, 1, 2000);
        m.up(1, 2050);
        assertEquals(InputWire.MIDDLE, buttons);
        later.get(later.size() - 1).run();
        assertEquals(0, buttons);
    }

    @Test
    public void theFingerOnAMouseButtonAims() {
        PadLayout.Control c = on(PadLayout.LEFT_CLICK, 0, 0);
        assertEquals(InputWire.LEFT, buttons);
        slide(c, 0, 0, 30, 0, 80);
        assertTrue(y > 0);
        on(PadLayout.RIGHT_CLICK, 1, 90);
        assertEquals(InputWire.LEFT | InputWire.RIGHT, buttons);
        m.up(0, 100);
        assertEquals(InputWire.RIGHT, buttons);
        m.up(1, 110);
        assertEquals(0, buttons);
    }

    @Test
    public void theWheelTicksAtEachNotch() {
        PadLayout.Control c = on(PadLayout.WHEEL, 0, 0);
        slide(c, 0, 0, 3.5f * PadMouse.NOTCH, 0, 400);
        assertEquals(3, notches);
        assertEquals(3, detents);
        assertEquals(0, x);
    }

    @Test
    public void theStickIsFourKeysAndEverythingIsLetGo() {
        PadLayout.Control c = on(PadLayout.WALK, 0, 0);
        assertTrue(held.isEmpty());
        m.move(0, c.cx, c.cy - c.hw, 10);
        assertEquals("[17]", held.toString());
        m.move(0, c.cx + c.hw, c.cy - c.hw, 20);
        assertEquals("[17, 32]", held.toString());
        m.move(0, c.cx - c.hw, c.cy, 30);
        assertEquals("[30]", held.toString());
        assertEquals(3, detents);
        on(PadLayout.KEYS + 42, 1, 40);
        on(PadLayout.LEFT_CLICK, 2, 50);
        assertEquals("[30, 42]", held.toString());
        m.clear();
        assertTrue(held.isEmpty());
        assertEquals(0, buttons);
    }
}
