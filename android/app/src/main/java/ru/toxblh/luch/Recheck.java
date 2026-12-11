// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What a refresh of the list of TVs drops (luch-parity spec/refresh.json, `merge`): the keys listed when it began and
 * not heard from again by its end, of the sources that finished looking whole. The registry itself keeps adding and
 * changing as finds come (a changed TV keeps its place, a new one goes last), so the list stays on the screen
 * meanwhile. Plain Java.
 */
final class Recheck {
    /** The source a key was found by (a look that finished whole may drop its own keys only). */
    interface Sources {
        String of(String key);
    }

    private final Sources sources;
    /** Listed at the beginning and not heard from since; null between refreshes. */
    private Set<String> pending;

    Recheck(Sources sources) {
        this.sources = sources;
    }

    /** The part of a key before its first colon (luch-parity's keys, OtherTvs' "mdns:" and "ssdp:"). */
    static String prefix(String key) {
        int at = key.indexOf(':');
        return at < 0 ? "" : key.substring(0, at);
    }

    synchronized void begin(Collection<String> listed) {
        pending = new LinkedHashSet<>(listed);
    }

    synchronized boolean running() {
        return pending != null;
    }

    /** Heard from again (found, changed, or answered): stays. */
    synchronized void seen(String key) {
        if (pending != null) pending.remove(key);
    }

    /** The refresh is over: the keys to drop, those not heard from whose source is in {@code finished}. */
    synchronized List<String> end(Collection<String> finished) {
        List<String> out = new ArrayList<>();
        if (pending != null) for (String k : pending) if (finished.contains(sources.of(k))) out.add(k);
        pending = null;
        return out;
    }
}
