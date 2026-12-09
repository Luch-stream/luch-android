// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Every paired device sees what the TV shows and controls it (PROTOCOL.md 4o): reads the show on the screen into
 * {@link ShowState}, tells each paired connection when it changes, and carries out another device's media_cmd.
 */
final class ShowWatch {
    private ShowWatch() {
    }

    /** Paired connections let in (a show's, another's, a quiet want-control one's): they get show_state. */
    static final Set<MirrorSession.Control> PAIRED = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** The hello name behind each connection, for "from" and for who stopped a show. */
    private static final java.util.Map<MirrorSession.Control, String> NAMES =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** The last now_playing (4d), the connection it came on and when (elapsedRealtime). */
    private static volatile JSONObject nowPlaying;
    private static volatile MirrorSession.Control nowPlayingFrom;
    private static volatile long nowPlayingAt;

    private static JSONObject told;
    private static long toldAt;
    private static java.util.concurrent.ScheduledExecutorService ticker;

    static void named(MirrorSession.Control c, String name) {
        if (c != null && name != null) NAMES.put(c, name);
    }

    /** A paired connection is let in: it gets show_state from now on, and the show is watched while any is. */
    static synchronized void joined(MirrorSession.Control c) {
        PAIRED.add(c);
        if (ticker == null) {
            ticker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "luch-show-watch");
                t.setDaemon(true);
                return t;
            });
            // The shows tell no one of every change (a page turned, a photo, a session ending): looked at once a
            // second, and only what is news is sent.
            ticker.scheduleWithFixedDelay(ShowWatch::tell, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    static synchronized void left(MirrorSession.Control c) {
        PAIRED.remove(c);
        if (PAIRED.isEmpty() && ticker != null) {
            ticker.shutdownNow();
            ticker = null;
            told = null;
        }
    }

    static void heardNowPlaying(MirrorSession.Control from, JSONObject msg) {
        nowPlayingFrom = from;
        nowPlayingAt = android.os.SystemClock.elapsedRealtime();
        nowPlaying = msg;
        tell();
    }

    /** The show object for a welcome: all of it to a paired sender, else only none or busy. */
    static JSONObject show(boolean paired) {
        try {
            return ShowState.show(facts(), paired);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** Sends show_state to every paired connection when the show changed since the last one told. */
    static void tell() {
        if (PAIRED.isEmpty()) return;
        try {
            JSONObject now = ShowState.show(facts(), true);
            JSONObject msg;
            synchronized (ShowWatch.class) {
                long at = android.os.SystemClock.elapsedRealtime();
                if (!ShowState.news(told, now, (at - toldAt) / 1000.0)) return;
                told = now;
                toldAt = at;
                msg = new JSONObject().put("t", "show_state").put("show", now);
            }
            for (MirrorSession.Control c : PAIRED) c.send(msg);
        } catch (JSONException | RuntimeException e) {
            Log.w(LuchService.TAG, "show_state", e);
        }
    }

    /** What is on the screen now, read from the shows. */
    static ShowState.Facts facts() {
        ShowState.Facts f = new ShowState.Facts();
        MirrorSession.Control c = ControlServer.onScreen();
        String kind = ControlServer.onScreenKind();
        if (c == null || kind == null) return f;
        f.fromId = ControlServer.senderId(c);
        f.fromName = NAMES.get(c);
        long now = android.os.SystemClock.elapsedRealtime();
        switch (kind) {
            case "start": {
                MirrorSession m = MirrorSession.current;
                if (m == null) return f;
                f.kind = m.audioOnly ? "audio" : "mirror";
                JSONObject np = nowPlayingFrom == m.control ? nowPlaying : null;
                f.title = ShowState.nowPlayingTitle(np);
                f.state = ShowState.nowPlayingState(np);
                if (np != null && np.has("pos")) {
                    double pos = np.optDouble("pos", Double.NaN);
                    if ("playing".equals(f.state)) pos += (now - nowPlayingAt) / 1000.0;
                    f.pos = pos;
                }
                if (np != null) f.dur = np.optDouble("dur", Double.NaN);
                f.can = ShowState.sessionCan(np);
                break;
            }
            case "media": {
                MediaCast mc = MediaCast.current;
                if (mc == null) return f;
                f.kind = "media";
                f.title = mc.title;
                JSONObject s = mc.lastState;
                String st = s == null ? "loading" : s.optString("state");
                f.state = "loading".equals(st) || "playing".equals(st) || "paused".equals(st) ? st : null;
                boolean live = s != null && s.optBoolean("live");
                if (s != null) {
                    f.live = live;
                    f.rate = s.optDouble("rate", 1);
                    f.dur = s.isNull("dur") ? Double.NaN : s.optDouble("dur", Double.NaN);
                    double pos = s.optDouble("pos", Double.NaN);
                    if ("playing".equals(f.state)) pos += (now - mc.lastStateAt) / 1000.0 * f.rate;
                    if (!Double.isNaN(f.dur)) pos = Math.min(pos, f.dur);
                    f.pos = pos;
                }
                EpisodeNav nav = mc.nav;
                f.can = ShowState.mediaCan(live, nav != null && nav.has("prev"), nav != null && nav.has("next"));
                break;
            }
            case "photo": {
                PhotoSession p = PhotoSession.current;
                if (p == null) return f;
                f.kind = "photo";
                int i = Math.max(0, Math.min(p.index, p.items.size() - 1));
                f.title = p.items.get(i).name;
                f.at = i;
                f.of = p.items.size();
                f.can = ShowState.pagesCan(f.at, f.of);
                break;
            }
            case "doc": {
                DocActivity.Doc d = DocActivity.current;
                if (d == null) return f;
                f.kind = "doc";
                f.title = d.name;
                f.at = Math.max(0, d.page);
                f.of = Math.max(0, d.pages);
                f.can = ShowState.pagesCan(f.at, f.of);
                break;
            }
            default:
                break;
        }
        return f;
    }

    /**
     * A media_cmd on connection {@code from} ({@code paired}: TLS, let in; {@code who}: its hello name). The show's
     * own connection keeps 4b as it was; anyone else paired does what the show's can says. Returns the error to send,
     * or null.
     */
    static JSONObject command(MirrorSession.Control from, boolean paired, String who, JSONObject cmd)
            throws JSONException {
        String what = cmd.optString("do");
        MirrorSession.Control owner = ControlServer.onScreen();
        boolean mine = owner != null && owner == from;
        MediaCast mc = MediaCast.current;
        // The cast's own sender: everything of 4b as before (rate, tracks, state, commands before the player is up).
        if (mc != null && mc.control == from && !"stop".equals(what)) {
            MediaCast.command(from, cmd);
            return null;
        }
        JSONObject show = ShowState.show(facts(), true);
        String no = ShowState.refusal(show, what, mine, paired);
        if (no != null) {
            // The show's own sender was never answered with errors here: it still is not.
            if (mine) return null;
            return new JSONObject().put("t", "error").put("code", no).put("for", "media_cmd")
                    .put("detail", ShowState.refusalDetail(no, what));
        }
        Log.i(LuchService.TAG, "media_cmd " + what + " from " + who + (mine ? "" : " on another's show"));
        String kind = show.optString("kind");
        if ("stop".equals(what)) {
            if (!mine) owner.send(ShowState.stoppedElsewhere(who));
            MirrorSession.stopFromSender(owner);
            PhotoSession.closeFrom(owner);
            MediaCast.closeFrom(owner);
            DocActivity.closeFrom(owner);
        } else if ("media".equals(kind)) {
            MediaCast.commandFromElsewhere(cmd);
        } else if ("mirror".equals(kind) || "audio".equals(kind)) {
            String key = ShowState.mediaKey(what, cmd.optDouble("by", 0));
            if (key != null) owner.send(new JSONObject().put("t", "media_key").put("key", key));
        } else if ("photo".equals(kind)) {
            PhotoActivity.turnTo(owner, show.optInt("at") + ("next".equals(what) ? 1 : -1));
        } else if ("doc".equals(kind)) {
            DocActivity.turnTo(owner, show.optInt("at") + ("next".equals(what) ? 1 : -1));
        }
        tell();
        return null;
    }
}
