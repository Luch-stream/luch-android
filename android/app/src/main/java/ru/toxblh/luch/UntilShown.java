// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * What a show's screen says before it is in front waits for it: a sender hears the ready only once the screen is up
 * ({@link ScreenOpener}), so a doc's {@code doc_ready} or a video's {@code media_state} said in the background is held
 * until then, in order. Plain Java ({@code UntilShownTest}).
 */
final class UntilShown {
    private List<JSONObject> held = new ArrayList<>();

    /** Holds {@code m} while the screen is not up; false once it is: send it now. */
    synchronized boolean hold(JSONObject m) {
        if (held == null) return false;
        held.add(m);
        return true;
    }

    /** The screen is up (or the show ends): what was held, in order, the first time; null after. */
    synchronized List<JSONObject> release() {
        List<JSONObject> out = held;
        held = null;
        return out;
    }
}
