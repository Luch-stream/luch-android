// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Where a cast video sits in a series (PROTOCOL.md 4b, "Episodes: previous and next"): the {@code nav} of
 * {@code media} or {@code media_nav}, the labels of the buttons, and {@link Ending}, what happens near and at the end
 * (the "next episode" card, the switch, giving up). Plain Java: {@link MediaActivity} only wires it to the screen.
 */
final class EpisodeNav {
    /** Longer episode titles are cut to this many characters, the last one "…". */
    static final int TITLE_MAX = 40;
    /** The card counts down this long before the next episode is asked for. */
    static final long CARD_MS = 10_000;
    /** Without {@code outro_at} the card comes this long before the end... */
    static final long BEFORE_END_MS = 30_000;
    /** ...of a video longer than this. */
    static final long MIN_DUR_MS = 120_000;
    /** With the length unknown, an {@code outro_at} before this is taken for a mistake. */
    static final long OUTRO_MIN_MS = 60_000;
    /** No new {@code media} this long after {@code media_go}: the switch failed. */
    static final long GIVE_UP_MS = 40_000;

    /** One episode: season and episode number (NaN when not said) and its title ("" when not said). */
    static final class Episode {
        final double season, episode;
        final String title;

        Episode(double season, double episode, String title) {
            this.season = season;
            this.episode = episode;
            this.title = title;
        }
    }

    /** The longest text kept from the sender (PROTOCOL.md 4b, cleaning), in code points: the same on every side. */
    static final int TEXT_MAX = 200;
    /** The largest number kept, 2^53 - 1: past it a JSON number is not exact everywhere. */
    static final double NUMBER_MAX = 9_007_199_254_740_991d;
    /** {@code by} after lowercasing; anything else is dropped. */
    private static final java.util.regex.Pattern BY = java.util.regex.Pattern.compile("^[a-z0-9_.-]{1,40}$");

    final String show;
    final Episode now, prev, next;
    /** Where the end credits begin, ms; -1 when not said. */
    final long outroAtMs;
    /** Who found it, for reports; null when not said or not an id. */
    final String by;

    /** From a {@link #clean} nav. */
    private EpisodeNav(JSONObject j) {
        show = j.optString("show", "");
        now = episode(j);
        prev = side(j, "prev");
        next = side(j, "next");
        double outro = number(j, "outro_at");
        outroAtMs = Double.isNaN(outro) ? -1 : (long) (outro * 1000);
        by = j.has("by") ? j.optString("by") : null;
    }

    /** {@code nav} as it came: null when absent, null or not an object; else as {@link #clean} leaves it. */
    static EpisodeNav parse(Object nav) {
        JSONObject c = clean(nav);
        return c == null ? null : new EpisodeNav(c);
    }

    /**
     * The nav cleaning rule (PROTOCOL.md 4b), the same on every side: null when {@code nav} is not an object, else a
     * new object of only show, title, by (strings), season, episode, outro_at (numbers), prev and next (each an object
     * of season, episode and title, or null when it is not an object). Numbers: JSON numbers, finite, 0 to 2^53 - 1.
     * Text: {@link #oneLine}, cut to {@link #TEXT_MAX} code points; {@code by} lowercased and an id. Anything else,
     * and a field whose value fails its rule, is dropped.
     */
    static JSONObject clean(Object nav) {
        if (!(nav instanceof JSONObject)) return null;
        JSONObject j = (JSONObject) nav, c = new JSONObject();
        try {
            copyText(j, c, "show");
            copyEpisode(j, c);
            copyNumber(j, c, "outro_at");
            Object by = j.opt("by");
            if (by instanceof String) {
                String b = ((String) by).toLowerCase(Locale.ROOT);
                if (BY.matcher(b).matches()) c.put("by", b);
            }
            for (String side : new String[] {"prev", "next"}) {
                if (!j.has(side)) continue;
                Object o = j.opt(side);
                if (o instanceof JSONObject) {
                    JSONObject e = new JSONObject();
                    copyEpisode((JSONObject) o, e);
                    c.put(side, e);
                } else {
                    c.put(side, JSONObject.NULL);
                }
            }
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);   // only for a non-finite number, which never gets here
        }
        return c;
    }

    private static void copyEpisode(JSONObject from, JSONObject to) throws org.json.JSONException {
        copyNumber(from, to, "season");
        copyNumber(from, to, "episode");
        copyText(from, to, "title");
    }

    private static void copyNumber(JSONObject from, JSONObject to, String key) throws org.json.JSONException {
        Object o = from.opt(key);
        if (!(o instanceof Number)) return;
        double d = ((Number) o).doubleValue();
        if (!Double.isNaN(d) && d >= 0 && d <= NUMBER_MAX) to.put(key, o);
    }

    private static void copyText(JSONObject from, JSONObject to, String key) throws org.json.JSONException {
        Object o = from.opt(key);
        if (!(o instanceof String)) return;
        String t = text((String) o, TEXT_MAX);
        if (!t.isEmpty()) to.put(key, t);
    }

    /** The longest {@code nav_failed} detail kept, in code points. */
    static final int DETAIL_MAX = 300;

    /** A {@code nav_failed} detail by the same text rule, cut to {@link #DETAIL_MAX}; "" for none. */
    static String detail(String d) {
        return d == null ? "" : text(d, DETAIL_MAX);
    }

    /** The text rule: {@link #oneLine}, cut to {@code max} code points (a surrogate pair whole), trimmed again. */
    private static String text(String s, int max) {
        String t = oneLine(s);
        return t.codePointCount(0, t.length()) > max ? t.substring(0, t.offsetByCodePoints(0, max)).trim() : t;
    }

    private static Episode side(JSONObject j, String key) {
        Object o = j.opt(key);
        return o instanceof JSONObject ? episode((JSONObject) o) : null;
    }

    private static Episode episode(JSONObject j) {
        return new Episode(number(j, "season"), number(j, "episode"), j.optString("title", ""));
    }

    /** A number of a clean nav, NaN when absent. */
    private static double number(JSONObject j, String key) {
        Object o = j.opt(key);
        return o instanceof Number ? ((Number) o).doubleValue() : Double.NaN;
    }

    /**
     * The sender's text on one line: control characters (C0, C1), line and paragraph separators, zero-width and
     * invisible characters (U+200B-200D, U+2060-2065, U+FEFF, U+FFF9-FFFB) and bidi controls (U+200E/F,
     * U+202A-202E, U+2066-2069, U+061C) become a space, so a title cannot break the button or turn the text around;
     * runs of white space become one space; trimmed.
     */
    static String oneLine(String s) {
        StringBuilder b = new StringBuilder(s.length());
        boolean space = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean blank = Character.isWhitespace(c) || Character.isSpaceChar(c) || control(c);
            if (blank) {
                space = b.length() > 0;
            } else {
                if (space) b.append(' ');
                space = false;
                b.append(c);
            }
        }
        return b.toString();
    }

    private static boolean control(char c) {
        return c <= 0x1F || (c >= 0x7F && c <= 0x9F) || c == '\u2028' || c == '\u2029'
                || (c >= '\u200B' && c <= '\u200F') || (c >= '\u202A' && c <= '\u202E')
                || (c >= '\u2060' && c <= '\u2069') || c == '\uFEFF' || (c >= '\uFFF9' && c <= '\uFFFB')
                || c == '\u061C';
    }

    /** Whether there is a {@code "prev"} or {@code "next"} episode to go to. */
    boolean has(String to) {
        return "next".equals(to) ? next != null : "prev".equals(to) && prev != null;
    }

    /** "S1 E6 · Title", "E6 · Title" without a season, the title alone without numbers; "" for nothing. */
    static String label(Episode e) {
        if (e == null) return "";
        StringBuilder b = new StringBuilder();
        if (!Double.isNaN(e.season)) b.append('S').append(num(e.season));
        if (!Double.isNaN(e.episode)) b.append(b.length() > 0 ? " " : "").append('E').append(num(e.episode));
        String t = cut(e.title);
        if (!t.isEmpty()) b.append(b.length() > 0 ? " · " : "").append(t);
        return b.toString();
    }

    /** A button: "◀ Previous episode · S1 E4 · Title" or "Next episode · S2 E1 · Title ▶". */
    static String button(String word, Episode e, boolean next) {
        String l = label(e);
        String s = l.isEmpty() ? word : word + " · " + l;
        return next ? s + " ▶" : "◀ " + s;
    }

    private static String num(double d) {
        return d == Math.rint(d) && d < 1e15 ? String.valueOf((long) d) : String.format(Locale.ROOT, "%s", d);
    }

    private static String cut(String t) {
        if (t.length() <= TITLE_MAX) return t;
        int end = TITLE_MAX - 1;
        if (Character.isHighSurrogate(t.charAt(end - 1))) end--;
        return t.substring(0, end) + "…";
    }

    /**
     * Where (ms) the "next episode" card comes up for a video {@code durMs} long (-1 unknown): at {@code outro_at}
     * when it is in the second half, before the end (with the length unknown: from a minute on), else 30 s before
     * the end of a video longer than two minutes; never for a live stream or without a next episode. -1: no card.
     * An {@code outro_at} too early is taken for a mistake (an intro's end, say) that would cut the episode short.
     */
    long cardAt(long durMs, boolean live) {
        if (live || next == null) return -1;
        boolean outro = durMs > 0 ? outroAtMs >= durMs / 2 && outroAtMs < durMs : outroAtMs >= OUTRO_MIN_MS;
        if (outroAtMs >= 0 && outro) return outroAtMs;
        return durMs > MIN_DUR_MS ? durMs - BEFORE_END_MS : -1;
    }

    /**
     * The end of one video: the card and its countdown, the switch asked for and waited on. One per video; times are
     * the caller's clock (elapsed ms), positions the player's.
     */
    static final class Ending {
        private boolean cancelled, ended;
        /** Whether the card is up; how long it has counted (played, not paused), ms; the last tick's time. */
        private boolean cardUp;
        private long shownMs, lastTick;
        /** When media_go went, or -1. */
        private long askedAt = -1;

        /**
         * The card's seconds left at position {@code pos}: -1 no card, 0 time to ask for the next episode. Seeking
         * back before the card's place takes it away; cancelled, or after a switch was asked for, it does not come.
         */
        int card(EpisodeNav nav, long pos, long durMs, boolean live, long now) {
            return card(nav, pos, durMs, live, now, true);
        }

        /**
         * As {@link #card(EpisodeNav, long, long, boolean, long)}, and paused ({@code playing} false) the count holds:
         * only the time it plays counts, so it goes on from where it held when played again.
         */
        int card(EpisodeNav nav, long pos, long durMs, boolean live, long now, boolean playing) {
            long at = nav == null || cancelled || askedAt >= 0 ? -1 : nav.cardAt(durMs, live);
            if (at < 0 || pos < at) {
                cardUp = false;
                return -1;
            }
            if (!cardUp) {
                cardUp = true;
                shownMs = 0;
            } else if (playing) {
                shownMs += Math.max(0, now - lastTick);
            }
            lastTick = now;
            long left = CARD_MS - shownMs;
            return left <= 0 ? 0 : (int) ((left + 999) / 1000);
        }

        /**
         * Whether the video really plays, so the card counts: ready, asked to play and not held back (by a lost audio
         * focus, say). Paused, buffering, ended: the count holds. {@link androidx.media3.common.Player}'s values.
         */
        static boolean counts(int state, boolean playWhenReady, int suppression) {
            return state == androidx.media3.common.Player.STATE_READY && playWhenReady
                    && suppression == androidx.media3.common.Player.PLAYBACK_SUPPRESSION_REASON_NONE;
        }

        boolean cardUp() {
            return cardUp;
        }

        /** Cancel on the card (OK or Back): no card and no switch at the end for this video. */
        void cancel() {
            cancelled = true;
            cardUp = false;
        }

        /** The video ended: true to ask for the next episode (or keep waiting for it), false to end as before. */
        boolean atEnd(EpisodeNav nav) {
            ended = true;
            return askedAt >= 0 || (!cancelled && nav != null && nav.next != null);
        }

        boolean ended() {
            return ended;
        }

        /** media_go went at {@code now}. */
        void asked(long now) {
            askedAt = now;
            cardUp = false;
        }

        boolean waiting() {
            return askedAt >= 0;
        }

        /** True once, when 40 s have passed since media_go without a new video. */
        boolean gaveUp(long now) {
            if (askedAt < 0 || now - askedAt < GIVE_UP_MS) return false;
            stop();
            return true;
        }

        /** The sender said nav_failed: true when a switch was being waited on. */
        boolean failed() {
            if (askedAt < 0) return false;
            stop();
            return true;
        }

        /** A switch that failed is not tried again by itself. */
        private void stop() {
            askedAt = -1;
            cancelled = true;
            cardUp = false;
        }
    }
}
