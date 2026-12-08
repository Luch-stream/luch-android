// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The reports being sent now, by the report's id. The form is an activity and may be made again while its Send is
 * on its way (a turn, a theme change): the new one must not send the same report a second time, and hears here how
 * the first ended. Plain Java.
 */
final class ReportSends {
    /** How a send ended: what came back, or null when the report did not go in. */
    interface Done {
        void done(ReportUpload.Sent sent);
    }

    private static final Map<String, List<Done>> FLYING = new HashMap<>();

    private ReportSends() {
    }

    /** True when this report was not being sent and now is; false when a send of it is on its way already. */
    static synchronized boolean begin(String id) {
        if (FLYING.containsKey(id)) return false;
        FLYING.put(id, new ArrayList<>());
        return true;
    }

    static synchronized boolean flying(String id) {
        return FLYING.containsKey(id);
    }

    /** {@code d} hears the end of the send of this report; false (and nothing kept) when none is on its way. */
    static synchronized boolean whenDone(String id, Done d) {
        List<Done> l = FLYING.get(id);
        if (l == null) return false;
        l.add(d);
        return true;
    }

    /** The send of this report is over ({@code sent} null: not in); whoever waits hears it, once. */
    static void end(String id, ReportUpload.Sent sent) {
        List<Done> l;
        synchronized (ReportSends.class) {
            l = FLYING.remove(id);
        }
        if (l != null) for (Done d : l) d.done(sent);
    }
}
