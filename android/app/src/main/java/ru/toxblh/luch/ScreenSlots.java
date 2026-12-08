// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * What {@link ScreenOpener} is opening: a show (media, photo, doc), one at a time as the screen shows one thing, and
 * an open_app, apart: it is no show (nothing on Luch's screen is ended for it), so it must never cancel a show's plan,
 * which would leave that show neither ready nor stopped. Plain Java ({@code ScreenSlotsTest}).
 */
final class ScreenSlots<T> {
    private T show, app;

    /** {@code c} in its slot; returns the one it replaces there (its plan to cancel), or null. */
    synchronized T put(boolean isApp, T c) {
        T old = isApp ? app : show;
        if (isApp) app = c;
        else show = c;
        return old;
    }

    synchronized T get(boolean isApp) {
        return isApp ? app : show;
    }

    /** {@code c} is done: its slot is free, unless another took it meanwhile. */
    synchronized void leave(boolean isApp, T c) {
        if (isApp) {
            if (app == c) app = null;
        } else if (show == c) {
            show = null;
        }
    }
}
