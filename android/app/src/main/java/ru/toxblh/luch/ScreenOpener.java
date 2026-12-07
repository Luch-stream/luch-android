// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Brings a show's screen up from the background and makes sure it came (mirroring, sound only, media, photo, doc,
 * open_app). {@link ScreenPlan} decides when to start it again, tell the sender, ask the person; this does it.
 *
 * <ul>
 * <li>The screen is always started, also when its activity exists: after Home it is in the background, and a show
 *     handed to it there plays to nobody. Each screen is singleTask and takes the new show in onNewIntent or take().
 * <li>With "display over other apps" a black plate ("Luch: opening the video from …") goes up just before the start
 *     and comes down when the screen is in front ({@link #resumed}). Android 15+ lets an app with that permission
 *     start its screen from the background only while one of its overlay windows is visible; the plate is that window,
 *     and shows the person that something is coming.
 * <li>A screen not up is said to the sender ({@code screen_not_shown}), a toast asks the person to open Luch, and the
 *     show waits a minute: {@link StatusActivity} opens it as soon as it is in front ({@link #openPending}).
 * </ul>
 */
final class ScreenOpener {
    private ScreenOpener() {
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long TICK_MS = 250;
    /** The plate comes down by itself after this, whether the screen came or not. */
    private static final long PLATE_MS = 4000;
    /** Time for the plate's window to be drawn before the start, so that the system sees it. */
    private static final long PLATE_SETTLE_MS = 150;

    // ---- which screens are in front ----

    private static final Set<Class<?>> FRONT = new HashSet<>();
    private static final Map<Class<?>, Long> RESUMED_AT = new HashMap<>();

    /** From each show screen's onResume (OpenAppActivity: its onCreate). */
    static void resumed(Activity a) {
        synchronized (FRONT) {
            FRONT.add(a.getClass());
            RESUMED_AT.put(a.getClass(), SystemClock.uptimeMillis());
        }
        MAIN.post(ScreenOpener::hidePlate);
        // Its ready at once, before anything the screen itself says (photo_index, media_state).
        Cast c = current;
        if (c != null && c.screen == a.getClass()) c.check();
    }

    /** From each show screen's onStop. */
    static void stopped(Activity a) {
        synchronized (FRONT) {
            FRONT.remove(a.getClass());
        }
    }

    /** Whether {@code screen} is in front now, or came to the front at {@code since} or later (and left already). */
    static boolean up(Class<?> screen, long since) {
        synchronized (FRONT) {
            Long at = RESUMED_AT.get(screen);
            return FRONT.contains(screen) || at != null && at >= since;
        }
    }

    /** One of Luch's own screens is in front: Android lets it start another without the plate, nothing to cover. */
    private static boolean luchInFront() {
        synchronized (FRONT) {
            if (!FRONT.isEmpty()) return true;
        }
        return StatusActivity.inFront;
    }

    static boolean inFront(Class<?> screen) {
        synchronized (FRONT) {
            return FRONT.contains(screen);
        }
    }

    // ---- a cast: media, photo, doc, open_app ----

    interface Alive {
        /** Whether the show is still the one asked for (not stopped, not replaced). */
        boolean still();
    }

    /** One cast at a time, as the screen shows one thing at a time. */
    private static volatile Cast current;

    static final class Cast implements Runnable {
        final Context context;
        final String what;
        final Class<? extends Activity> screen;
        final Intent intent;
        final MirrorSession.Control control;
        final String who;
        final String app;
        final Alive alive;
        final Runnable drop;
        /** Sends the ready itself, instead of {@link ScreenPlan#ready} (a video: with the states held till then). */
        Runnable ready;
        final ScreenPlan plan;
        final long since = SystemClock.uptimeMillis();

        Cast(Context context, String what, Class<? extends Activity> screen, Intent intent,
                MirrorSession.Control control, String who, String app, Alive alive, Runnable drop) {
            this.context = context.getApplicationContext();
            this.what = what;
            this.screen = screen;
            this.intent = intent;
            this.control = control;
            this.who = who == null || who.isEmpty() ? context.getString(R.string.offer_someone) : who;
            this.app = app;
            this.alive = alive;
            this.drop = drop;
            this.plan = new ScreenPlan(ScreenPlan.CAST, since);
        }

        /** The tick, on the main thread, until the screen is up or the show over. */
        @Override
        public void run() {
            if (check()) MAIN.postDelayed(this, TICK_MS);
        }

        /** One step on the main thread; false once there is nothing more to do. */
        boolean check() {
            if (current != this || !alive.still()) {
                plan.cancel();
                if (current == this) current = null;
                return false;
            }
            for (ScreenPlan.Act a : plan.step(SystemClock.uptimeMillis(), up(screen, since))) act(a);
            if (plan.unseen()) return true;
            if (current == this) current = null;
            return false;
        }

        private void act(ScreenPlan.Act a) {
            switch (a) {
                case LAUNCH:
                    Log.i(LuchService.TAG, what + " screen not shown yet: starting it again");
                    launch(context, intent, plateText(context, what, who), !plan.waiting());
                    break;
                case READY: {
                    if (ready != null) {
                        ready.run();
                        break;
                    }
                    org.json.JSONObject r = ScreenPlan.ready(what, app);
                    if (r != null) control.send(r);
                    break;
                }
                case NOT_SHOWN:
                    Log.w(LuchService.TAG, what + " screen not shown: told the sender, waiting for the person");
                    control.send(ScreenPlan.notShown(what));
                    hidePlate();   // the person is asked instead: the home screen is theirs again
                    break;
                case TOAST:
                    toast(context, what, who);
                    break;
                case END:
                    Log.w(LuchService.TAG, what + " screen never shown: the show ends");
                    if (drop == null) break;   // open_app: nothing to stop, its error said it all
                    control.send(ScreenPlan.gaveUp());
                    drop.run();
                    break;
                default:
                    break;
            }
        }
    }

    /**
     * Opens {@code screen} for a cast that {@code alive} says is still wanted; its ready goes to the sender once the
     * screen is up. {@code drop} ends the show when nobody opened it.
     */
    static void cast(Context c, String what, Class<? extends Activity> screen, MirrorSession.Control control,
            String who, Alive alive, Runnable drop) {
        cast(c, what, screen, control, who, alive, drop, null);
    }

    /** The same, {@code ready} sending the ready itself. */
    static void cast(Context c, String what, Class<? extends Activity> screen, MirrorSession.Control control,
            String who, Alive alive, Runnable drop, Runnable ready) {
        Intent i = new Intent(c, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        Cast cast = new Cast(c, what, screen, i, control, who, null, alive, drop);
        cast.ready = ready;
        begin(cast);
    }

    /** {@code open_app}: the app is started from {@link OpenAppActivity}, which can only start while Luch may. */
    static void openApp(Context c, MirrorSession.Control control, String who, String app, Intent target) {
        Intent i = new Intent(c, OpenAppActivity.class).putExtra(OpenAppActivity.TARGET, target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        begin(new Cast(c, "open_app", OpenAppActivity.class, i, control, who, app, () -> true, null));
    }

    private static void begin(Cast cast) {
        Cast old = current;
        if (old != null) old.plan.cancel();
        current = cast;
        launch(cast.context, cast.intent, plateText(cast.context, cast.what, cast.who), true);
        MAIN.postDelayed(cast, TICK_MS);
    }

    /** Whether {@code control}'s show was not shown and waits for the person: nobody sees it, nobody is asked about it. */
    static boolean waiting(MirrorSession.Control control) {
        Cast c = current;
        if (c != null && c.control == control && c.plan.waiting() && c.alive.still()) return true;
        MirrorSession m = MirrorSession.current;
        return m != null && m.control == control && m.screenWaiting();
    }

    /** From StatusActivity.onResume: Luch is in front, so the waiting show's screen may start; it does. */
    static void openPending(Activity from) {
        Cast c = current;
        if (c != null && c.plan.unseen() && c.alive.still()) {
            from.startActivity(c.intent);
            return;
        }
        MirrorSession m = MirrorSession.current;
        if (m != null && !m.ended() && m.screenUnseen()) from.startActivity(m.screenIntent());
    }

    /** What is shown, for a launcher's question (StateQueryReceiver): "mirror", "audio", "media", "photo", "doc". */
    static String kindNow() {
        MirrorSession m = MirrorSession.current;
        if (m != null && !m.ended()) return m.audioOnly ? "audio" : "mirror";
        if (MediaCast.current != null) return "media";
        if (PhotoSession.current != null) return "photo";
        return DocActivity.current != null ? "doc" : null;
    }

    static Class<?> screenOf(String kind) {
        switch (kind) {
            case "mirror":
                return MirrorActivity.class;
            case "audio":
                return NowPlayingActivity.class;
            case "media":
                return MediaActivity.class;
            case "photo":
                return PhotoActivity.class;
            default:
                return DocActivity.class;
        }
    }

    // ---- the start itself ----

    /**
     * On-device tests only: every start from the background is dropped, as Android 10+ drops one without the
     * permission (an instrumented app may always start its screens, so the refusal cannot be had otherwise).
     */
    static volatile boolean refuseForTest;

    /** Starts {@code intent} from the background, the plate up first when {@code plate} and Luch may draw it. */
    static void launch(Context c, Intent intent, String text, boolean plate) {
        Context app = c.getApplicationContext();
        MAIN.post(() -> {
            Runnable go = () -> {
                if (refuseForTest) return;
                try {
                    app.startActivity(intent);
                } catch (RuntimeException e) {
                    Log.w(LuchService.TAG, "could not start the screen: " + e);
                }
            };
            if (plate && !luchInFront() && showPlate(app, text)) MAIN.postDelayed(go, PLATE_SETTLE_MS);
            else go.run();
        });
    }

    /** {@code "%s is showing a video: open Luch"}, said again until the screen is up or the show is over. */
    static void toast(Context c, String what, String who) {
        MAIN.post(() -> {
            if (StatusActivity.inFront) return;   // it opens the show itself
            Toast.makeText(c, c.getString(waitText(what), who), Toast.LENGTH_LONG).show();
        });
    }

    static String plateText(Context c, String what, String who) {
        return c.getString(plateRes(what), who);
    }

    private static int plateRes(String what) {
        switch (what) {
            case "media":
                return R.string.screen_opening_media;
            case "photo":
                return R.string.screen_opening_photo;
            case "doc":
                return R.string.screen_opening_doc;
            case "open_app":
                return R.string.screen_opening_open_app;
            case "audio":
                return R.string.screen_opening_audio;
            default:
                return R.string.screen_opening_start;
        }
    }

    private static int waitText(String what) {
        switch (what) {
            case "media":
                return R.string.screen_wait_media;
            case "photo":
                return R.string.screen_wait_photo;
            case "doc":
                return R.string.screen_wait_doc;
            case "open_app":
                return R.string.screen_wait_open_app;
            case "audio":
                return R.string.screen_wait_audio;
            default:
                return R.string.screen_wait_start;
        }
    }

    // ---- the plate ----

    private static View plate;
    private static final Runnable PLATE_TIMEOUT = ScreenOpener::hidePlate;

    /** "Display over other apps": granted at install before Android 6, by the person (or adb) after. */
    static boolean canOverlay(Context c) {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c);
    }

    /** On the main thread. False when Luch may not draw over other apps (or the system refused the window). */
    @SuppressWarnings("deprecation")   // TYPE_PHONE: the overlay type before Android 8
    private static boolean showPlate(Context c, String text) {
        if (!canOverlay(c)) return false;
        if (plate != null) {
            ((TextView) ((ViewGroup) plate).getChildAt(0)).setText(text);
        } else {
            FrameLayout frame = new FrameLayout(c);
            frame.setBackgroundColor(Color.BLACK);
            TextView t = new TextView(c);
            t.setText(text);
            t.setTextColor(0xFFC8C8C8);   // on black whatever the palette in use
            t.setTextSize(22);
            t.setGravity(Gravity.CENTER);
            frame.addView(t, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_PHONE,
                    // Keys and touches go past it to whatever is in front, then to the screen it opens.
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.OPAQUE);
            WindowManager wm = Compat.service(c, WindowManager.class);
            try {
                wm.addView(frame, lp);
            } catch (RuntimeException e) {
                Log.w(LuchService.TAG, "no plate: " + e);
                return false;
            }
            plate = frame;
        }
        MAIN.removeCallbacks(PLATE_TIMEOUT);
        MAIN.postDelayed(PLATE_TIMEOUT, PLATE_MS);
        return true;
    }

    private static void hidePlate() {
        View p = plate;
        plate = null;
        MAIN.removeCallbacks(PLATE_TIMEOUT);
        if (p == null) return;
        try {
            Compat.service(p.getContext(), WindowManager.class).removeView(p);
        } catch (RuntimeException ignored) {
            // gone already
        }
    }

    // ---- the permission, from the settings ----

    /** The adb line that grants it to this very build (the dev build is another package). */
    static String adbLine() {
        return "adb shell appops set " + BuildConfig.APPLICATION_ID + " SYSTEM_ALERT_WINDOW allow";
    }

    private static long askedAt;

    /**
     * The settings row's press: Android's page for the permission, else the app's page, else how to grant it with adb.
     * Back on the status screen still without it, the adb way is shown too ({@link #afterAsking}).
     */
    static void ask(Activity a) {
        Uri pkg = Uri.parse("package:" + a.getPackageName());
        if (Build.VERSION.SDK_INT >= 23 && start(a, new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))) return;
        if (start(a, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))) return;
        explain(a);
    }

    /** From StatusActivity.onResume: back from the settings page and still without it: the adb way. */
    static void afterAsking(Activity a) {
        long at = askedAt;
        askedAt = 0;
        if (at != 0 && !canOverlay(a)) explain(a);
    }

    private static boolean start(Activity a, Intent i) {
        try {
            if (i.resolveActivity(a.getPackageManager()) == null) return false;
            a.startActivity(i);
            askedAt = SystemClock.uptimeMillis();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void explain(Activity a) {
        new AlertDialog.Builder(a, Compat.alertTheme())
                .setTitle(R.string.open_shows_title)
                .setMessage(a.getString(R.string.open_shows_text, adbLine()))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }
}
