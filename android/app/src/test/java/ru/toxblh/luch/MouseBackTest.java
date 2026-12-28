package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MouseBackTest {
    private final MouseBack m = new MouseBack();

    @Test
    public void aRightClickThatComesOnlyAsBackIsTheRightButton() {
        m.down();
        assertEquals("not known yet", 0, m.with(0));
        assertTrue(m.settle(0));
        assertEquals(MouseBack.RIGHT, m.with(0));
        assertEquals("a drag with the left one too", MouseBack.RIGHT | 1, m.with(1));
        m.release();
        assertEquals(0, m.with(0));
    }

    @Test
    public void aButtonTheMouseSaysItselfIsNotDoubled() {
        m.down();
        assertFalse("the side button", m.settle(MouseBack.BACK));
        assertEquals(MouseBack.BACK, m.with(MouseBack.BACK));
        m.release();
        m.down();
        assertFalse("the right button, said both ways", m.settle(MouseBack.RIGHT));
        assertEquals(0, m.with(0));
    }

    @Test
    public void aLateSettleAfterTheReleaseDoesNothing() {
        m.down();
        m.release();
        assertFalse(m.settle(0));
        assertEquals(0, m.with(0));
    }

    @Test
    public void onlyAMousesBackIsTaken() {
        assertTrue(MouseBack.from(true, 0));
        assertTrue(MouseBack.from(false, MouseBack.BTN_RIGHT));
        assertFalse("a remote's", MouseBack.from(false, 158));
    }
}
