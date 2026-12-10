// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.List;

/**
 * The line under the player's controls when a video starts, and with up (PROTOCOL.md 4b, "On the TV"): the subtitles
 * (the one chosen or off, only when there are any), the quality playing and the speed.
 */
final class PlayerLine {
    static final class Words {
        final String subtitles, off, speed;

        Words(String subtitles, String off, String speed) {
            this.subtitles = subtitles;
            this.off = off;
            this.speed = speed;
        }
    }

    private PlayerLine() {
    }

    private static final int[] STEPS = {360, 480, 540, 720, 1080, 1440, 2160, 4320};

    /**
     * The "p" of a picture: its short side, or for a landscape one wider than 16:9 (a film's 2.4:1) the short side
     * its width would have at 16:9, so 1920x800 is 1080p and 3840x1600 2160p, as people name them; within 3% of a
     * usual step (a cropped 1916x796), that step. An upright picture is its width.
     */
    static int lines(int w, int h) {
        int p = w > h ? Math.max(h, Math.round(w * 9f / 16f)) : Math.min(w, h);
        for (int s : STEPS) if (Math.abs(p - s) <= s * 0.03f) return s;
        return p;
    }

    /**
     * @param hasSubs  whether the video has subtitles at all
     * @param sub      the label of the subtitles shown, or null for off
     * @param w        the picture's size as decoded, 0 when not known yet
     * @param source   the quality's label of the source playing ("" or "—" for none), used until the size is known
     */
    static String text(Words words, boolean hasSubs, String sub, int w, int h, String source, float rate) {
        List<String> parts = new ArrayList<>();
        if (hasSubs) parts.add(words.subtitles + ": " + (sub == null || sub.isEmpty() ? words.off : sub));
        if (w > 0 && h > 0) parts.add(lines(w, h) + "p");
        else if (source != null && !source.isEmpty() && !"—".equals(source)) parts.add(source);
        parts.add(words.speed + " " + MediaActivity.speed(rate));
        return String.join("  ·  ", parts);
    }
}
