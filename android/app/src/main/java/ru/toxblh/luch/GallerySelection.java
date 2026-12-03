// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The photos and videos picked in the grid (a long press starts, taps add and take away) to show together on the TV:
 * in the gallery's order, as the TV turns through them, whatever order they were picked in. At most a photo list's
 * worth ({@link GalleryShow#MAX}). Plain Java, for JVM tests.
 */
final class GallerySelection {
    private final Set<String> uris = new LinkedHashSet<>();

    boolean active() {
        return !uris.isEmpty();
    }

    int size() {
        return uris.size();
    }

    boolean has(GalleryList.Item it) {
        return uris.contains(it.uri);
    }

    /** Adds or takes away {@code it}; false when it could not be added (the list is full). */
    boolean toggle(GalleryList.Item it) {
        if (uris.remove(it.uri)) return true;
        if (uris.size() >= GalleryShow.MAX) return false;
        uris.add(it.uri);
        return true;
    }

    void clear() {
        uris.clear();
    }

    /** The picked ones among {@code all}, in its order; files gone meanwhile are left out. */
    List<GalleryList.Item> in(List<GalleryList.Item> all) {
        List<GalleryList.Item> out = new ArrayList<>();
        for (GalleryList.Item it : all) if (uris.contains(it.uri)) out.add(it);
        return out;
    }

    /** Keeps only what is still in {@code all} (a reload after files went). */
    void keepIn(List<GalleryList.Item> all) {
        Set<String> there = new LinkedHashSet<>();
        for (GalleryList.Item it : all) there.add(it.uri);
        uris.retainAll(there);
    }
}
