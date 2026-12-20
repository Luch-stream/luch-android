// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Each show that may reach a TV without Luch asks its person what that TV asks for: the screen (SenderService) and
 * photos, documents and videos (CastService) both answer a Miracast sink's PIN and an AirPlay code, not
 * Link.Ui's defaults (no answer, which ends the show as "no PIN was typed").
 */
public class ShowUiAsksTest {
    private static Class<?> declaring(String cls, String method, Class<?>... args) throws Exception {
        Class<?> c = Class.forName(cls, false, ShowUiAsksTest.class.getClassLoader());
        return c.getMethod(method, args).getDeclaringClass();
    }

    @Test
    public void filesOverAScreenWayAskTheMiracastPinAsTheScreenDoes() throws Exception {
        for (String ui : new String[] {"ru.toxblh.luch.CastService$Session", "ru.toxblh.luch.SenderService$ScreenUi"}) {
            assertEquals(ui, declaring(ui, "micePin", String.class, boolean.class).getName());
            assertEquals(ui, declaring(ui, "airPlayCode", String.class, boolean.class, Integer.class, String.class,
                    long.class).getName());
        }
    }
}
