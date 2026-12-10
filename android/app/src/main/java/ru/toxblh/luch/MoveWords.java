// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

/**
 * A move's words in the person's language (PROTOCOL.md 4p). Handover says them in English, as every sender's parity
 * holds it to; here they are read back ({@link #parse}, plain Java) and said again from the app's strings.
 */
final class MoveWords {
    static final String NOT_STARTED = "it did not start";
    static final String TIMEOUT = "it did not start within 30 s";

    private MoveWords() {
    }

    /**
     * What Handover said of the move from {@code from} to {@code to}: {"done", null, "false"} for "Moved to",
     * {"failed", why, still} for "Could not move to" (still: "true" when it says "Still on"); null for other words.
     */
    static String[] parse(String english, String to, String from) {
        String t = Handover.name(to), f = Handover.name(from);
        if (english.equals("Moved to " + t)) return new String[] {"done", null, "false"};
        String head = "Could not move to " + t + ": ";
        if (!english.startsWith(head)) return null;
        String rest = english.substring(head.length());
        String still = " Still on " + f + ".";
        boolean on = rest.endsWith(still);
        if (on) rest = rest.substring(0, rest.length() - still.length());
        if (rest.endsWith(".")) rest = rest.substring(0, rest.length() - 1);
        return new String[] {"failed", rest, String.valueOf(on)};
    }

    /** The words for the person: from the app's strings when they are Handover's, else as they are. */
    static String local(Context c, String english, String to, String from) {
        String[] w = parse(english, to, from);
        if (w == null) return english;
        String t = Handover.name(to), f = Handover.name(from);
        if ("done".equals(w[0])) return c.getString(R.string.move_done, t);
        String why = NOT_STARTED.equals(w[1]) ? c.getString(R.string.move_why_not_started)
                : TIMEOUT.equals(w[1]) ? c.getString(R.string.move_why_timeout) : w[1];
        return "true".equals(w[2]) ? c.getString(R.string.move_failed_still, t, why, f)
                : c.getString(R.string.move_failed, t, why);
    }

    /** A greyed-out TV's reason (Handover.NO_VIDEO, NO_SCREEN, NO_SOUND) in the person's language. */
    static String reason(Context c, String english) {
        if (Handover.NO_VIDEO.equals(english)) return c.getString(R.string.move_no_video);
        if (Handover.NO_SCREEN.equals(english)) return c.getString(R.string.move_no_screen);
        if (Handover.NO_SOUND.equals(english)) return c.getString(R.string.move_no_sound);
        return english;
    }
}
