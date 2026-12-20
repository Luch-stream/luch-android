// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which receiver "Show on TV" goes to: the only one at once, else a list with the one used last on top. A TV seen
 * twice (on two interfaces, or IPv6 and IPv4) is one entry, under its IPv4 address (PROTOCOL.md 2). Plain Java.
 */
final class ReceiverChoice {
    private ReceiverChoice() {
    }

    /** One entry per id, the last used first, the rest as found. */
    static List<Luch.Receiver> order(List<Luch.Receiver> found, String lastId) {
        Map<String, Luch.Receiver> byId = new LinkedHashMap<>();
        for (Luch.Receiver r : found) {
            Luch.Receiver seen = byId.get(r.id);
            if (seen == null || (!ipv4(seen.address) && ipv4(r.address))) byId.put(r.id, r);
        }
        List<Luch.Receiver> out = new ArrayList<>();
        Luch.Receiver last = lastId == null ? null : byId.remove(lastId);
        if (last != null) out.add(last);
        out.addAll(byId.values());
        return out;
    }

    /** Whether two lists hold the same TVs in the same order (an open list is redrawn only when they differ). */
    static boolean sameIds(List<Luch.Receiver> a, List<Luch.Receiver> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).id.equals(b.get(i).id)) return false;
        return true;
    }

    /** The receiver to go to without asking: the only one there is; null when the person picks. */
    static Luch.Receiver auto(List<Luch.Receiver> ordered) {
        return ordered.size() == 1 ? ordered.get(0) : null;
    }

    /**
     * Whether to wait for the TV the gallery named before taking another: it is not in the list yet (the list fills one
     * TV at a time), and taking the only one found meanwhile would show on the wrong TV. Once {@code waited} the
     * rest of the rules apply.
     */
    static boolean waitFor(List<Luch.Receiver> ordered, String wanted, boolean waited) {
        if (wanted == null || waited) return false;
        for (Luch.Receiver r : ordered) if (r.id.equals(wanted)) return false;
        return true;
    }

    private static boolean ipv4(String a) {
        return a != null && a.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }
}
