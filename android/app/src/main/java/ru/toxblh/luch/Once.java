// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * A value made the first time it is asked for and kept: what the codec list says does not change while the app runs,
 * and reading it again for every welcome (every probe of every sender's menu) costs a TV tens of milliseconds. Keep
 * only values nobody changes (unmodifiable lists, strings). Plain Java with a JVM test.
 */
final class Once<T> {
    interface Make<T> {
        T make();
    }

    private final Make<T> make;
    private volatile T value;

    Once(Make<T> make) {
        this.make = make;
    }

    T get() {
        T v = value;
        if (v == null) {
            synchronized (this) {
                v = value;
                if (v == null) value = v = make.make();
            }
        }
        return v;
    }
}
