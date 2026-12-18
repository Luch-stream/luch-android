// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * The line a dialer's call notification shows for the other side: a contact's name, or the number when it knows no
 * name. {@link CallNotes} reads it where the phone may not read the number itself (no READ_CALL_LOG: the Play build).
 * Plain Java, JVM-tested.
 */
final class CallerLine {
    /** One of the two is null: what the dialer showed was a number, or a name. Both null: nothing to tell. */
    final String number, name;

    private CallerLine(String number, String name) {
        this.number = number;
        this.name = name;
    }

    static CallerLine of(CharSequence title) {
        if (title == null) return new CallerLine(null, null);
        // Dialers wrap numbers in direction marks and no-break spaces.
        String s = title.toString().replaceAll("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]", "")
                .replace(' ', ' ').trim();
        if (s.isEmpty()) return new CallerLine(null, null);
        if (s.matches("[+]?[0-9 ()./*#-]{3,40}")) {
            String digits = s.replaceAll("[^0-9+*#]", "");
            return digits.replaceAll("[^0-9]", "").length() >= 3 ? new CallerLine(digits, null)
                    : new CallerLine(null, null);
        }
        boolean words = false;
        for (int i = 0; i < s.length() && !words; i++) words = Character.isLetterOrDigit(s.charAt(i));
        if (!words) return new CallerLine(null, null);
        return new CallerLine(null, s.length() > 200 ? s.substring(0, 200) : s);
    }
}
