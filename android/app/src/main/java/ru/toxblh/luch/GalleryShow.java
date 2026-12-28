// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What the TV is given while the gallery is paged through on the phone. A photo goes as a list of photos (PROTOCOL.md
 * 4a, at most {@link PhotoSession#MAX_ITEMS}) around it, with it up, so that the next ones are turned with a
 * {@code photo_index} and the TV's remote can page on; a video goes alone as media (4b). Videos are left out of a
 * photo list: the receiver shows pictures only. Plain Java, for JVM tests.
 */
final class GalleryShow {
    static final int MAX = PhotoSession.MAX_ITEMS;

    /** How long a show whose video has ended waits for the gallery's next thing before it ends too. */
    static final long WAIT_MS = 5 * 60_000;

    /** Whether a video paged onto starts by itself on the TV; off (the default), it waits there for Play. */
    static final String AUTOPLAY = "gallery_autoplay";

    /**
     * The receiver's {@code stop} (PROTOCOL.md 4b) that is not the end of the gallery's show: the video played to its
     * end. The person pages on and the next thing goes over the same connection; any other reason (Back on the TV's
     * remote, another device) does end it, and so does a video the TV could not play: its last {@code state} is an
     * error.
     */
    static boolean goesOnAfter(String reason, String state) {
        return "ended".equals(reason) && !"error".equals(state);
    }

    /** One thing sent: a photo list ({@code positions} in the gallery, {@code index} the one up) or one video. */
    static final class Step {
        final boolean video;
        final List<Integer> positions;
        final int index;

        Step(boolean video, List<Integer> positions, int index) {
            this.video = video;
            this.positions = Collections.unmodifiableList(positions);
            this.index = index;
        }

        /** The gallery position that is up on the TV. */
        int up() {
            return positions.get(index);
        }

        /** Where gallery position {@code p} is in this list, -1 when it is not in it. */
        int indexOf(int p) {
            return positions.indexOf(p);
        }
    }

    /** What turning to a position does: nothing, a turn within the list on the TV, or a new thing sent. */
    static final class Turn {
        /** {@code photo_index} to this, -1 when there is none. */
        final int index;
        /** What to send instead, null when nothing is sent. */
        final Step send;

        private Turn(int index, Step send) {
            this.index = index;
            this.send = send;
        }

        boolean nothing() {
            return index < 0 && send == null;
        }
    }

    private GalleryShow() {
    }

    /** Whether something paged onto waits on the TV for Play: a video, unless Autoplay is on. */
    static boolean waits(Step step, boolean autoplay) {
        return step.video && !autoplay;
    }

    /** What shows {@code items[position]} on the TV: up to {@code max} photos around it, or the video alone. */
    static Step at(List<GalleryList.Item> items, int position, int max) {
        if (items.get(position).video) {
            List<Integer> one = new ArrayList<>();
            one.add(position);
            return new Step(true, one, 0);
        }
        // About as many before as after, more on one side where the other ends; videos skipped.
        List<Integer> before = new ArrayList<>(), after = new ArrayList<>();
        int half = (max - 1) / 2;
        int back = position - 1, fwd = position + 1;
        while (before.size() < half && back >= 0) {
            if (!items.get(back).video) before.add(back);
            back--;
        }
        while (before.size() + after.size() + 1 < max && fwd < items.size()) {
            if (!items.get(fwd).video) after.add(fwd);
            fwd++;
        }
        while (before.size() + after.size() + 1 < max && back >= 0) {
            if (!items.get(back).video) before.add(back);
            back--;
        }
        List<Integer> list = new ArrayList<>();
        for (int i = before.size() - 1; i >= 0; i--) list.add(before.get(i));
        list.add(position);
        list.addAll(after);
        return new Step(false, list, before.size());
    }

    static Step at(List<GalleryList.Item> items, int position) {
        return at(items, position, MAX);
    }

    /**
     * The phone turned to {@code position} while {@code shown} is on the TV (null: nothing yet). A photo in the list on
     * the TV is turned to there; anything else is sent anew.
     */
    static Turn turn(Step shown, List<GalleryList.Item> items, int position, int max) {
        if (shown != null) {
            if (shown.up() == position) return new Turn(-1, null);
            int i = shown.video ? -1 : shown.indexOf(position);
            if (i >= 0) return new Turn(i, null);
        }
        return new Turn(-1, at(items, position, max));
    }

    static Turn turn(Step shown, List<GalleryList.Item> items, int position) {
        return turn(shown, items, position, MAX);
    }
}
