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

    /**
     * The TV's own app a sender opened (open_app, PROTOCOL.md 4f): the connection that opened it and the app's name,
     * from the app's start until a stop, another show or the screen going off. Android tells no ordinary app which app
     * is in front, so the person leaving it with the remote is not seen. Set and cleared as one (APP).
     */
    private static final java.util.concurrent.atomic.AtomicReference<App> APP =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** One app opened: who opened it and its name, set and cleared as one. */
    private static final class App {
        final MirrorSession.Control from;
        final String name;
        final android.content.Context context;

        App(MirrorSession.Control from, String name, android.content.Context context) {
            this.from = from;
            this.name = name;
            this.context = context;
        }
    }

    private static JSONObject told;
    private static long toldAt;
    private static java.util.concurrent.ScheduledExecutorService ticker;

    static void named(MirrorSession.Control c, String name) {
        if (c != null && name != null) NAMES.put(c, name);
    }

    /** A paired connection is let in: it gets show_state from now on, and the show is watched while any is. */
    static synchronized void joined(MirrorSession.Control c) {
        PAIRED.add(c);
        // A change between its welcome and now went only to those already here: it hears where things are.
        try {
            c.send(new JSONObject().put("t", "show_state").put("show", show(true)));
        } catch (JSONException ignored) {
            // cannot happen
        }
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

    /** open_app started the TV's app {@code name} for connection {@code c}: it is the TV's show now. */
    static void appOpened(android.content.Context context, MirrorSession.Control c, String name) {
        APP.set(new App(c, name, context.getApplicationContext()));
        tell();
    }

    /** The app opened is no longer the show: the screen went off, or a show of Luch's own takes the screen. */
    static void appGone() {
        if (APP.getAndSet(null) != null) tell();
    }

    /** The show's connection: a show of Luch's own, else the app a sender opened, else null. */
    private static MirrorSession.Control owner() {
        MirrorSession.Control c = ControlServer.onScreen();
        if (c != null) return c;
        App a = APP.get();
        return a == null ? null : a.from;
    }

    /**
     * Whether Luch may take the TV to its home screen from the background: Android 10+ lets such a start through only
     * with "Display over other apps" (ScreenOpener), and blocks it silently without; before 10 it may.
     */
    private static boolean mayLeaveApp(android.content.Context c) {
        return android.os.Build.VERSION.SDK_INT < 29 || (c != null && ScreenOpener.canOverlay(c));
    }

    /** Stops the app {@code a}: the TV goes to its home screen, as after the remote's Home. */
    private static void closeApp(App a) {
        if (!mayLeaveApp(a.context)) return;   // Android would block it without a word: the app stays the show
        APP.compareAndSet(a, null);   // only this one: an app opened a moment later stays
        try {
            a.context.startActivity(new android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_HOME)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "stop app: " + e);
        }
    }

    /** The show object for a welcome: all of it to a paired sender, else only none or busy. */
    static JSONObject show(boolean paired) {
        try {
            return ShowState.show(facts(), paired);
        } catch (JSONException | RuntimeException e) {
            Log.w(LuchService.TAG, "show", e);
            return none();
        }
    }

    /** Sends show_state to every paired connection when the show changed since the last one told. */
    static void tell() {
        if (PAIRED.isEmpty()) return;
        try {
            // Read, compared and queued under one lock (Conn.send only queues): two callers at once cannot send an
            // older show after a newer one.
            synchronized (ShowWatch.class) {
                JSONObject now = ShowState.show(facts(), true);
                long at = android.os.SystemClock.elapsedRealtime();
                if (!ShowState.news(told, now, (at - toldAt) / 1000.0)) return;
                told = now;
                toldAt = at;
                JSONObject msg = new JSONObject().put("t", "show_state").put("show", now);
                for (MirrorSession.Control c : PAIRED) c.send(msg);
            }
        } catch (JSONException | RuntimeException e) {
            Log.w(LuchService.TAG, "show_state", e);
        }
    }

    /** A number a sender may have sent as 1e999: anything not finite reads as unknown. */
    private static double finite(double d) {
        return Double.isInfinite(d) ? Double.NaN : d;
    }

    private static JSONObject none() {
        try {
            return new JSONObject().put("kind", "none");
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** What is on the screen now, read from the shows. */
    static ShowState.Facts facts() {
        ShowState.Facts f = new ShowState.Facts();
        MirrorSession.Control c = ControlServer.onScreen();
        String kind = ControlServer.onScreenKind();
        App app = APP.get();
        if (c == null || kind == null) {
            if (app == null) return f;
            f.kind = "app";
            f.fromId = ControlServer.senderId(app.from);
            f.fromName = NAMES.get(app.from);
            f.title = app.name;
            f.can = ShowState.appCan(mayLeaveApp(app.context));
            return f;
        }
        // A show of Luch's own is in front of the app opened before it (one that took the screen another way).
        if (app != null) APP.compareAndSet(app, null);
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
                if (np != null) f.dur = finite(np.optDouble("dur", Double.NaN));
                if (np != null && np.has("pos")) {
                    double pos = finite(np.optDouble("pos", Double.NaN));
                    if ("playing".equals(f.state)) pos += (now - nowPlayingAt) / 1000.0;
                    f.pos = Double.isNaN(f.dur) ? pos : Math.min(pos, f.dur);
                }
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
                    f.rate = finite(s.optDouble("rate", 1));
                    f.dur = s.isNull("dur") ? Double.NaN : finite(s.optDouble("dur", Double.NaN));
                    double pos = finite(s.optDouble("pos", Double.NaN));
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
    static JSONObject command(MirrorSession.Control from, boolean paired, boolean asked, String who, JSONObject cmd)
            throws JSONException {
        String what = cmd.optString("do");
        MirrorSession.Control owner = owner();
        boolean mine = owner != null && owner == from;
        MediaCast mc = MediaCast.current;
        // The cast's own sender: everything of 4b as before (rate, tracks, state, commands before the player is up).
        if (mc != null && mc.control == from && !"stop".equals(what)) {
            MediaCast.command(from, cmd);
            return null;
        }
        JSONObject show = ShowState.show(facts(), true);
        // The show changed between the two looks: as if nothing were shown, the sender asks again.
        if (owner == null || owner != owner()) show = none();
        String no = ShowState.refusal(show, what, mine, paired);
        if (no != null) {
            // Only a sender that asked for 4o (want show or control) is answered with an error: an older one would
            // take it for the answer to its next request, and was never answered here.
            if (mine || !asked) return null;
            return new JSONObject().put("t", "error").put("code", no).put("for", "media_cmd")
                    .put("detail", ShowState.refusalDetail(no, what));
        }
        Log.i(LuchService.TAG, "media_cmd " + what + " from " + who + (mine ? "" : " on another's show"));
        String kind = show.optString("kind");
        if ("stop".equals(what)) {
            if (!mine) owner.send(ShowState.stoppedElsewhere(who));
            App app = APP.get();
            if ("app".equals(kind) && app != null) closeApp(app);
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
