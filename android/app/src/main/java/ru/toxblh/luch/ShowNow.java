// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.media.session.PlaybackState;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What a show on this receiver looks like to the system's media controls (the TV's {@link TvSession}: Google TV's
 * "Now playing", the remote's media keys when the show's screen does not take them, Google Assistant's "pause",
 * "next", "rewind 30 seconds"), and what each of the system's commands becomes. Plain Java with a JVM test.
 *
 * <p>Every command turns into a protocol message the show already knows, run as the remote would run it:
 * <ul>
 *   <li>media (4b): {@code media_cmd} (play, pause, toggle, seek, skip ±10 s); next and previous are the episodes'
 *       {@code media_go}, offered only when {@code nav} has that side;</li>
 *   <li>photos (4a): {@code photo_index} one either way; documents (4g): {@code doc_page} one either way;</li>
 *   <li>mirroring and sound only (4d): {@code media_key} to the sender's own player (play, pause, play_pause, next,
 *       previous, seek_forward, seek_back), as the remote's media keys during a session. There is no absolute seek
 *       in 4d, so the system's seek bar is not offered; pause is the sender's player pausing, never the stream: the
 *       picture and the sound of the screen go on (a mirror shows the whole screen, not one player);</li>
 *   <li>stop: a video, photos or a document end, as Back ends them ({@code stop} to the sender); a mirror or sound
 *       only sends {@code media_key} stop, as the remote's stop key there does: the sender's player stops, the
 *       session goes on (Back ends it).</li>
 * </ul>
 * A still (a photo, a page, a mirror the sender says nothing about) counts as playing at speed 0: shown, not moving.
 */
final class ShowNow {
    enum Kind { MEDIA, PHOTO, DOC, MIRROR, SOUND }

    enum Cmd { PLAY, PAUSE, TOGGLE, SEEK, FORWARD, BACK, NEXT, PREV, STOP }

    /** A step of fast forward and rewind on a video, as left and right on the remote. */
    static final double SKIP_S = 10;

    final Kind kind;
    /** The big line and the small one under it (the series, "Photo 2 of 5", the artist); never null. */
    final String title, subtitle;
    /** A picture for it (a video's poster, a song's cover), a link already checked for this sender; "" when none. */
    final String art;
    /** PlaybackState.STATE_*. */
    final int state;
    /** Where it is (ms), how long (ms, -1: unknown or live) and at what speed it moves (0 when it does not). */
    final long posMs, durMs;
    final float speed;
    /** PlaybackState.ACTION_* it takes. */
    final long actions;
    /** The photo or page up and how many there are (-1: not known yet). */
    final int index, count;

    private ShowNow(Kind kind, String title, String subtitle, String art, int state, long posMs, long durMs,
            float speed, long actions, int index, int count) {
        this.kind = kind;
        this.title = title == null ? "" : title;
        this.subtitle = subtitle == null ? "" : subtitle;
        this.art = art == null ? "" : art;
        this.state = state;
        this.posMs = Math.max(0, posMs);
        this.durMs = durMs;
        this.speed = speed;
        this.actions = actions;
        this.index = index;
        this.count = count;
    }

    private static final long PLAY = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE;

    /**
     * A video or a sound this receiver plays (4b), from its last {@code media_state}; {@code title} the sender's,
     * {@code nav} where it sits in a series (null: none).
     */
    static ShowNow media(JSONObject mediaState, String title, EpisodeNav nav, String poster) {
        String st = mediaState == null ? "loading" : mediaState.optString("state", "loading");
        boolean live = mediaState != null && mediaState.optBoolean("live", false);
        double dur = mediaState == null || mediaState.isNull("dur") ? -1 : mediaState.optDouble("dur", -1);
        long durMs = live || Double.isNaN(dur) || dur <= 0 ? -1 : Math.round(dur * 1000);
        double pos = mediaState == null ? 0 : mediaState.optDouble("pos", 0);
        double rate = mediaState == null ? 1 : mediaState.optDouble("rate", 1);
        int state;
        switch (st) {
            case "playing": state = PlaybackState.STATE_PLAYING; break;
            case "paused": state = PlaybackState.STATE_PAUSED; break;
            case "ended": state = PlaybackState.STATE_STOPPED; break;
            case "error": state = PlaybackState.STATE_ERROR; break;
            default: state = PlaybackState.STATE_BUFFERING; break;
        }
        long actions = PlaybackState.ACTION_STOP;
        if (state != PlaybackState.STATE_ERROR) actions |= PLAY;
        if (durMs > 0) actions |= PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND;
        if (nav != null && nav.has("next")) actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        if (nav != null && nav.has("prev")) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        String big = title == null ? "" : title;
        String small = "";
        if (nav != null) {
            // "Show · S1 E5 · Episode title", what the player's own line says, cut as there
            String episode = EpisodeNav.label(nav.now);
            small = nav.show.isEmpty() ? episode : episode.isEmpty() ? nav.show : nav.show + " · " + episode;
            if (big.isEmpty()) {
                big = small;
                small = "";
            }
        }
        float speed = state == PlaybackState.STATE_PLAYING ? (float) (Double.isNaN(rate) || rate <= 0 ? 1 : rate) : 0f;
        return new ShowNow(Kind.MEDIA, big, small, poster, state, Math.round((Double.isNaN(pos) ? 0 : pos) * 1000),
                durMs, speed, actions, -1, -1);
    }

    /** Photo {@code index} of {@code count} (4a); {@code title} its name, {@code position} "Photo 2 of 5". */
    static ShowNow photo(int index, int count, String title, String position) {
        return still(Kind.PHOTO, index, count, title, position);
    }

    /** Page {@code index} of {@code count} (-1: not counted yet) of a document (4g). */
    static ShowNow doc(int index, int count, String title, String position) {
        return still(Kind.DOC, index, count, title, position);
    }

    private static ShowNow still(Kind kind, int index, int count, String title, String position) {
        long actions = PlaybackState.ACTION_STOP;
        if (index > 0) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        if (count < 0 || index < count - 1) actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        String big = title == null || title.isEmpty() ? position : title;
        String small = title == null || title.isEmpty() ? "" : position;
        return new ShowNow(kind, big, small, "", PlaybackState.STATE_PLAYING, 0, -1, 0f, actions, index, count);
    }

    /**
     * A mirroring session or sound only (4d), from the sender's last {@code now_playing} (null: it said nothing);
     * {@code fallback} the title then ("Sound from the computer", the sender's name).
     */
    static ShowNow remote(boolean soundOnly, JSONObject nowPlaying, String fallback) {
        JSONObject n = nowPlaying;
        String title = n == null ? "" : n.optString("title");
        String artist = n == null ? "" : n.optString("artist");
        String album = n == null ? "" : n.optString("album");
        String app = n == null ? "" : n.optString("app");
        String small = artist.isEmpty() ? album : album.isEmpty() ? artist : artist + " · " + album;
        if (small.isEmpty()) small = app;
        if (title.isEmpty()) {
            title = fallback;
            if (small.equals(fallback)) small = "";
        }
        JSONArray can = n == null ? null : n.optJSONArray("can");
        boolean playPause = can == null || has(can, "play_pause");
        long actions = PlaybackState.ACTION_STOP;
        if (playPause) actions |= PLAY;
        if (can == null || has(can, "next")) actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        if (can == null || has(can, "previous")) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        if (can != null && has(can, "seek")) actions |= PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND;
        String st = n == null ? "" : n.optString("state");
        int state = "paused".equals(st) ? PlaybackState.STATE_PAUSED
                : "stopped".equals(st) ? PlaybackState.STATE_STOPPED : PlaybackState.STATE_PLAYING;
        double dur = n == null ? -1 : n.optDouble("dur", -1);
        double pos = n == null ? 0 : n.optDouble("pos", 0);
        long durMs = Double.isNaN(dur) || dur <= 0 ? -1 : Math.round(dur * 1000);
        boolean moves = "playing".equals(st) && durMs > 0;
        return new ShowNow(soundOnly ? Kind.SOUND : Kind.MIRROR, title, small, n == null ? "" : n.optString("art"),
                state, Math.round((Double.isNaN(pos) ? 0 : pos) * 1000), durMs, moves ? 1f : 0f, actions, -1, -1);
    }

    private static boolean has(JSONArray a, String s) {
        for (int i = 0; i < a.length(); i++) if (s.equals(a.optString(i))) return true;
        return false;
    }

    /** Whether the system may send {@code cmd}: what {@link #actions} lists for it. */
    boolean takes(Cmd cmd) {
        switch (cmd) {
            case PLAY: return (actions & PlaybackState.ACTION_PLAY) != 0;
            case PAUSE: return (actions & PlaybackState.ACTION_PAUSE) != 0;
            case TOGGLE: return (actions & PlaybackState.ACTION_PLAY_PAUSE) != 0;
            case SEEK: return (actions & PlaybackState.ACTION_SEEK_TO) != 0;
            case FORWARD: return (actions & PlaybackState.ACTION_FAST_FORWARD) != 0;
            case BACK: return (actions & PlaybackState.ACTION_REWIND) != 0;
            case NEXT: return (actions & PlaybackState.ACTION_SKIP_TO_NEXT) != 0;
            case PREV: return (actions & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0;
            case STOP: return (actions & PlaybackState.ACTION_STOP) != 0;
            default: return false;
        }
    }

    /**
     * The protocol message {@code cmd} becomes for this show (the show's screen runs it as the remote's own), or
     * null when the show does not take it. {@code posMs}: where to, for SEEK.
     */
    JSONObject message(Cmd cmd, long posMs) {
        if (!takes(cmd)) return null;
        try {
            boolean sendersPlayer = kind == Kind.MIRROR || kind == Kind.SOUND;
            if (cmd == Cmd.STOP && !sendersPlayer) return new JSONObject().put("t", "stop");
            switch (kind) {
                case MEDIA:
                    switch (cmd) {
                        case PLAY: return mediaCmd("play");
                        case PAUSE: return mediaCmd("pause");
                        case TOGGLE: return mediaCmd("toggle");
                        case SEEK: return mediaCmd("seek").put("pos", Math.max(0, posMs) / 1000.0);
                        case FORWARD: return mediaCmd("skip").put("by", SKIP_S);
                        case BACK: return mediaCmd("skip").put("by", -SKIP_S);
                        case NEXT: return new JSONObject().put("t", "media_go").put("to", "next");
                        case PREV: return new JSONObject().put("t", "media_go").put("to", "prev");
                        default: return null;
                    }
                case PHOTO:
                case DOC: {
                    int step = cmd == Cmd.NEXT ? 1 : cmd == Cmd.PREV ? -1 : 0;
                    if (step == 0) return null;
                    return kind == Kind.PHOTO ? new JSONObject().put("t", "photo_index").put("index", index + step)
                            : new JSONObject().put("t", "doc_page").put("page", index + step);
                }
                default: {
                    String key;
                    switch (cmd) {
                        case PLAY: key = "play"; break;
                        case PAUSE: key = "pause"; break;
                        case TOGGLE: key = "play_pause"; break;
                        case NEXT: key = "next"; break;
                        case PREV: key = "previous"; break;
                        case FORWARD: key = "seek_forward"; break;
                        case BACK: key = "seek_back"; break;
                        case STOP: key = "stop"; break;
                        default: return null;
                    }
                    return new JSONObject().put("t", "media_key").put("key", key);
                }
            }
        } catch (JSONException e) {
            return null;
        }
    }

    private static JSONObject mediaCmd(String what) throws JSONException {
        return new JSONObject().put("t", "media_cmd").put("do", what);
    }

    /** The same with {@code where} after the small line ("Photo 2 of 5 · Living room TV"): the phone's say which TV. */
    ShowNow on(String where) {
        if (where == null || where.isEmpty()) return this;
        return new ShowNow(kind, title, subtitle.isEmpty() ? where : subtitle + " · " + where, art, state, posMs, durMs,
                speed, actions, index, count);
    }

    /** The same at {@code posMs} (a position carried on to now). */
    ShowNow at(long posMs) {
        return new ShowNow(kind, title, subtitle, art, state, posMs, durMs, speed, actions, index, count);
    }

    /** Whether {@code o} would show anything different in the system's controls (a new picture, title or state). */
    boolean same(ShowNow o) {
        return o != null && o.kind == kind && o.title.equals(title) && o.subtitle.equals(subtitle) && o.art.equals(art)
                && o.state == state && o.posMs == posMs && o.durMs == durMs && o.speed == speed && o.actions == actions;
    }
}
