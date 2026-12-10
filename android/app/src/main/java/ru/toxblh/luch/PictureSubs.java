// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Picture subtitle tracks (PGS, DVD's VobSub, DVB) a sender sends beside a converted film instead of burning one in
 * (PROTOCOL.md 4b): each a Matroska file of that one track in {@code media}'s {@code subs}, played merged with the
 * film so that it is one of its subtitle tracks. The formats Media3 reads go in the welcome's {@code sub_types}.
 * Plain Java, for JVM tests.
 */
final class PictureSubs {
    private PictureSubs() {
    }

    /** What the welcome lists in {@code sub_types}: the picture formats Media3's Matroska extractor reads. */
    static final List<String> TYPES = Collections.unmodifiableList(
            Arrays.asList("application/pgs", "application/vobsub", "application/dvbsubs"));

    static boolean is(String mime) {
        return mime != null && TYPES.contains(mime);
    }

    /** A {@code subs} entry that is a picture track's Matroska file. */
    static boolean is(JSONObject sub) {
        return is(sub.optString("mime", null));
    }

    /**
     * The sender's id of the sidecar a text track came from, by the id the outer merge gave it ("&lt;child&gt;:&lt;its
     * own&gt;", child 0 the film, child k the sidecar {@code ids.get(k - 1)}); null for a track of the film.
     */
    static String sidecarId(String formatId, List<String> ids) {
        if (formatId == null) return null;
        int c = formatId.indexOf(':');
        if (c <= 0) return null;
        int child;
        try {
            child = Integer.parseInt(formatId.substring(0, c));
        } catch (NumberFormatException e) {
            return null;
        }
        return child >= 1 && child <= ids.size() ? ids.get(child - 1) : null;
    }

    /** The text track shown from the start (its place in {@code forced}): the first forced one, else -1 (none). */
    static int shownAtStart(List<Boolean> forced) {
        for (int i = 0; i < forced.size(); i++) if (Boolean.TRUE.equals(forced.get(i))) return i;
        return -1;
    }

    /** Media3's Cue.DIMEN_UNSET. */
    private static final float UNSET = -Float.MAX_VALUE;

    /**
     * Where a picture cue goes on a video {@code pw}x{@code ph} (left, top, right, bottom), as Media3's SubtitlePainter
     * places one: {@code position} and {@code line} fractions of the video, each anchored at its start (0), middle (1)
     * or end (2); {@code size} its width as a fraction; {@code height} its height as one, else (unset) as the
     * bitmap's ({@code bw}x{@code bh}) shape. Unset, a cue is centred at the foot.
     */
    static int[] place(float position, int positionAnchor, float line, int lineAnchor, float size, float height,
            int bw, int bh, int pw, int ph) {
        if (position == UNSET) {
            position = 0.5f;
            positionAnchor = 1;
        }
        if (line == UNSET) {
            line = 1f;
            lineAnchor = 2;
        }
        int w = size == UNSET ? Math.min(bw, pw) : Math.round(size * pw);
        int h = height != UNSET ? Math.round(height * ph) : (bw > 0 ? Math.round(w * (float) bh / bw) : 0);
        float ax = position * pw, ay = line * ph;
        int x = Math.round(positionAnchor == 2 ? ax - w : positionAnchor == 1 ? ax - w / 2f : ax);
        int y = Math.round(lineAnchor == 2 ? ay - h : lineAnchor == 1 ? ay - h / 2f : ay);
        return new int[]{x, y, x + w, y + h};
    }
}
