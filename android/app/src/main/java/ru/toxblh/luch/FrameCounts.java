// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * Frames shown and dropped since a playback's facts began (PlayFacts), from the player's decoder counters, which
 * start over when the renderer is enabled again (a seek, another item: a new counters object) or the decoder is made
 * again: what was counted until then is kept and the new counters count on from it. Plain Java.
 */
final class FrameCounts {
    private Object source;
    private int baseRendered, baseDropped, lastRendered, lastDropped, keptRendered, keptDropped;
    /** The counts as last read, to see a reset by. */
    private int rawRendered, rawDropped;

    /** The facts begin: {@code source}'s counts now are the baseline. */
    void start(Object source, int rendered, int dropped) {
        this.source = source;
        baseRendered = rendered;
        baseDropped = dropped;
        lastRendered = lastDropped = keptRendered = keptDropped = 0;
        rawRendered = rendered;
        rawDropped = dropped;
    }

    /** {@code source}'s counts now. */
    void at(Object source, int rendered, int dropped) {
        if (source != this.source || rendered < rawRendered || dropped < rawDropped) {
            keptRendered += lastRendered;
            keptDropped += lastDropped;
            this.source = source;
            baseRendered = baseDropped = 0;
        }
        lastRendered = rendered - baseRendered;
        lastDropped = dropped - baseDropped;
        rawRendered = rendered;
        rawDropped = dropped;
    }

    int rendered() {
        return keptRendered + lastRendered;
    }

    int dropped() {
        return keptDropped + lastDropped;
    }
}
