// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A video or a sound a sender asked this device to play itself (PROTOCOL.md, section 4b). Holds what to play and who
 * asked; {@link MediaActivity} plays it and reports back through {@link #state}. One at a time.
 */
final class MediaCast {
    static volatile MediaCast current;

    final MirrorSession.Control control;
    final String sender;
    final boolean direct;
    final String url;
    final String title;
    /** The sender's poster for the system's media controls (TvSession), a link checked as the media's; "" when none. */
    final String poster;
    final Map<String, String> headers;
    final double start;
    final float rate;
    final boolean paused;
    final List<JSONObject> subs = new ArrayList<>();
    /**
     * The sources this receiver may play in the criteria's order (MediaLink.choices: hardware, then software, then
     * lowered; the biggest first within each); the first is {@link #url}. The quality menu's choices.
     */
    final List<JSONObject> qualities = new ArrayList<>();
    /** The browser tab it was cast from (PROTOCOL.md 4b, "The page"), or null. */
    final TabPage page;
    /** Where it sits in a series (PROTOCOL.md 4b, episodes), or null; a media_nav replaces it. */
    volatile EpisodeNav nav;
    /** A command that came before the player was ready, with who sent it ("sender" or "receiver", 4o). */
    static final class Early {
        final JSONObject cmd;
        final String by;

        Early(JSONObject cmd, String by) {
            this.cmd = cmd;
            this.by = by;
        }
    }

    /** Commands that came before the player was ready, applied once it is, each as by whom it came. */
    private final List<Early> early = new ArrayList<>();
    /** The player's states before media_ready went (it says "loading" before its screen is in front). */
    private final UntilShown held = new UntilShown();
    private MediaActivity player;

    MediaCast(MirrorSession.Control control, String sender, JSONObject msg, String url) {
        this.control = control;
        this.sender = sender;
        this.direct = !"sender".equals(msg.optString("via", "direct"));
        this.url = url;
        this.title = msg.optString("title");
        // fetched for the system's media controls only: a link-local IPv6 one through the relay (PROTOCOL.md 2)
        this.poster = SenderPath.fetchUrl(SenderPath.of(control), poster(msg.optString("poster"), sender, direct));
        this.headers = MediaLink.headers(msg.optJSONObject("headers"));
        this.start = Math.max(0, msg.optDouble("start", 0));
        double r = msg.optDouble("rate", 1);
        this.rate = (float) (Double.isNaN(r) || r <= 0 ? 1 : Math.min(4, Math.max(0.25, r)));
        this.paused = msg.optBoolean("paused", false);
        this.nav = EpisodeNav.parse(msg.opt("nav"));
        this.page = TabPage.parse(msg.opt("page"), sender, direct, MediaLink.SYSTEM_DNS);
    }

    private static String poster(String url, String sender, boolean direct) {
        if (url.isEmpty()) return "";
        try {
            MediaLink.check(url, sender, direct, MediaLink.SYSTEM_DNS);
            return url;
        } catch (MediaLink.BadLink | RuntimeException bad) {
            return "";   // a poster that may not be fetched is not shown; the video still plays
        }
    }

    /**
     * Checks the message and every link in it, then makes it the show; a player up already takes it. The caller opens
     * the screen ({@link ScreenOpener}: also when a player exists, as after Home it is in the background). Runs on the
     * connection's thread: resolving a direct link's host may take a moment.
     */
    static MediaCast open(Context context, MirrorSession.Control control, String sender, JSONObject msg)
            throws MediaLink.BadLink, NoSource {
        int[] screen = screen(context);
        PlayCaps caps = PlayProbe.caps(context);
        JSONArray sources = msg.optJSONArray("src");
        List<JSONObject> choices = MediaLink.choices(sources, caps, screen[0], screen[1]);
        if (choices.isEmpty()) {
            JSONObject why = MediaLink.refusal(sources, caps, screen[0], screen[1]);
            if (why != null) {
                PlayProbe.cannotDecode(context, why.optString("codec"), why.optInt("w"), why.optInt("h"),
                        why.optDouble("fps", 0), "src");
            }
            throw new NoSource(why);
        }
        boolean direct = !"sender".equals(msg.optString("via", "direct"));
        JSONObject src = choices.get(0);
        MediaLink.check(src.optString("url"), sender, direct, MediaLink.SYSTEM_DNS);
        MediaCast m = new MediaCast(control, sender, msg, src.optString("url"));
        m.qualities.add(src);
        for (JSONObject q : choices.subList(1, choices.size())) {
            try {
                MediaLink.check(q.optString("url"), sender, direct, MediaLink.SYSTEM_DNS);
                m.qualities.add(q);
            } catch (MediaLink.BadLink skip) {
                // a quality that may not be fetched is not offered
            }
        }
        JSONArray subs = msg.optJSONArray("subs");
        for (int i = 0; subs != null && i < subs.length() && i < 20; i++) {
            JSONObject s = subs.optJSONObject(i);
            if (s == null) continue;
            try {
                MediaLink.check(s.optString("url"), sender, direct, MediaLink.SYSTEM_DNS);
                m.subs.add(s);
            } catch (MediaLink.BadLink skip) {
                // a subtitle link that may not be fetched is left out, the video still plays
            }
        }
        MediaCast old = current;
        current = m;
        if (old != null) {
            // Another sender took over: it is told. The same sender (another quality, from the same moment) is not.
            if (old.control != control) old.control.send(PhotoSession.stop("replaced"));
            MediaActivity a = old.player;
            if (a != null) a.runOnUiThread(() -> a.take(m));
        }
        return m;
    }

    static final class NoSource extends Exception {
        /** When the TV's decoders are why: {"detail":"this TV cannot decode VP9 2160p","codec":..,"w":..,"h":..}. */
        final JSONObject cannotDecode;

        NoSource(JSONObject cannotDecode) {
            super(cannotDecode != null ? cannotDecode.optString("detail") : "no source this receiver can play");
            this.cannotDecode = cannotDecode;
        }
    }

    /**
     * The biggest picture worth fetching: the display's largest physical mode (a 4K TV whose UI runs at 1080p still
     * shows 4K video), or the AVC decoder's limit where the modes are unknown.
     */
    static int[] screen(Context context) {
        int w = 0, h = 0;
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display d = dm == null ? null : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (d != null) {
                for (android.view.Display.Mode m : d.getSupportedModes()) {
                    if ((long) m.getPhysicalWidth() * m.getPhysicalHeight() > (long) w * h) {
                        w = m.getPhysicalWidth();
                        h = m.getPhysicalHeight();
                    }
                }
            }
        }
        if (w > 0) return new int[]{Math.max(w, h), Math.min(w, h)};
        String max = Luch.maxSize();
        int x = max == null ? -1 : max.indexOf('x');
        try {
            if (x > 0) return new int[]{Integer.parseInt(max.substring(0, x)), Integer.parseInt(max.substring(x + 1))};
        } catch (NumberFormatException ignored) {
        }
        return new int[]{1920, 1080};
    }

    /** A {@code media_cmd}: to the player, or kept until it is there. */
    static void command(MirrorSession.Control from, JSONObject cmd) {
        MediaCast m = current;
        if (m == null || m.control != from) return;
        m.give(cmd, "sender");
    }

    /** Another paired device's {@code media_cmd} (PROTOCOL.md 4o): the sender's media_state says "by":"receiver". */
    static void commandFromElsewhere(JSONObject cmd) {
        MediaCast m = current;
        if (m != null) m.give(cmd, "receiver");
    }

    void give(JSONObject cmd, String by) {
        synchronized (this) {
            MediaActivity a = player;
            if (a == null) {
                early.add(new Early(cmd, by));
                return;
            }
            a.runOnUiThread(() -> a.command(cmd, by));
        }
    }

    /** A {@code media_nav} from the cast's sender: the player's buttons change, or it finds the new one when it is up. */
    static void nav(MirrorSession.Control from, JSONObject msg) {
        MediaCast m = current;
        if (m == null || m.control != from) return;
        synchronized (m) {
            m.nav = EpisodeNav.parse(msg.opt("nav"));
            MediaActivity a = m.player;
            if (a != null) a.runOnUiThread(() -> a.navChanged(m));
        }
    }

    /** The cast's sender could not switch the episode ({@code nav_failed} for {@code media_go}). */
    static void navFailed(MirrorSession.Control from, String detail) {
        MediaCast m = current;
        if (m == null || m.control != from) return;
        MediaActivity a = m.player;
        String d = EpisodeNav.detail(detail);   // the sender's text, cleaned as nav's (PROTOCOL.md 4b)
        if (a != null) a.runOnUiThread(() -> a.navFailed(m, d));
    }

    /** Asks the sender for the {@code "next"} or {@code "prev"} episode (media_go). */
    void go(String to) {
        try {
            control.send(new JSONObject().put("t", "media_go").put("to", to));
        } catch (JSONException ignored) {
        }
    }

    /** The player is up; it gets the commands that waited. */
    List<Early> attach(MediaActivity a) {
        synchronized (this) {
            player = a;
            List<Early> out = new ArrayList<>(early);
            early.clear();
            return out;
        }
    }

    void detach(MediaActivity a) {
        synchronized (this) {
            if (player == a) player = null;
        }
    }

    void state(JSONObject s) {
        lastState = s;
        lastStateAt = android.os.SystemClock.elapsedRealtime();
        if (!held.hold(s)) control.send(s);
        ShowWatch.tell();
    }

    /** The player's last media_state and when (elapsedRealtime): what other devices see of it (PROTOCOL.md 4o). */
    volatile JSONObject lastState;
    volatile long lastStateAt;

    /** The player is in front (ScreenOpener): media_ready, then what it said meanwhile. */
    void ready() {
        List<JSONObject> out = held.release();
        if (out == null) return;
        try {
            control.send(new JSONObject().put("t", "media_ready"));
        } catch (JSONException ignored) {
        }
        for (JSONObject s : out) control.send(s);
    }

    /** The sender said stop, or its connection went. */
    static void closeFrom(MirrorSession.Control control) {
        MediaCast m = current;
        if (m == null || m.control != control) return;
        current = null;
        MediaActivity a = m.player;
        if (a != null) a.runOnUiThread(a::finish);
    }

    /** The player ended it (Back, the end of the file, an error): tells the sender. */
    void endedHere(String reason) {
        if (current == this) current = null;
        // Never up: what it said meanwhile (an error's detail) goes before the stop, not lost.
        List<JSONObject> unsaid = held.release();
        if (unsaid != null) for (JSONObject s : unsaid) control.send(s);
        try {
            control.send(new JSONObject().put("t", "stop").put("by", "receiver").put("reason", reason));
        } catch (JSONException ignored) {
        }
    }
}
