// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

/**
 * What the person is told when a TV asks to control this phone and cannot (PROTOCOL.md 4i): the phone answers
 * {@code "grant":"no"} and says why, as luchd's notification "<TV> cannot control this computer" does. Which reason
 * and its English words are plain Java ({@link #reason}, {@link #cannot}); {@link #local} says them from the app's
 * strings.
 */
final class InputWords {
    enum Reason {
        /** Luch's control service is not turned on in Settings › Accessibility. */
        SERVICE_OFF,
        /** Before Android 7 an accessibility service cannot make gestures: nothing can control this phone. */
        ANDROID_TOO_OLD
    }

    /** dispatchGesture is Android 7 (API 24). */
    static final int MIN_SDK = 24;

    private InputWords() {
    }

    /** Why this phone cannot be controlled now, or null when it can: the service on and Android new enough. */
    static Reason reason(int sdk, boolean serviceOn) {
        if (sdk < MIN_SDK) return Reason.ANDROID_TOO_OLD;
        return serviceOn ? null : Reason.SERVICE_OFF;
    }

    /** The notification's summary and body, in English. */
    static String[] cannot(Reason r, String tv) {
        String body = r == Reason.ANDROID_TOO_OLD
                ? "This phone has Android older than 7, where no app can tap or swipe on the screen: it cannot be"
                        + " controlled from a TV."
                : "Turn on “Luch: control from a TV” in Settings › Accessibility, then show the screen again.";
        return new String[] {name(tv) + " cannot control this phone", body};
    }

    /** The same in the person's language. */
    static String[] local(Context c, Reason r, String tv) {
        return new String[] {c.getString(R.string.input_cannot_title, name(tv)), c.getString(
                r == Reason.ANDROID_TOO_OLD ? R.string.input_cannot_old : R.string.input_cannot_off)};
    }

    static String name(String tv) {
        return tv == null || tv.trim().isEmpty() ? "The TV" : tv.trim();
    }
}
