// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Whether a show's screen came up, and what to do while it has not (plain Java, {@code ScreenPlanTest}). Android may
 * refuse to bring an app's screen up from the background without saying so (Android 10+, without "display over other
 * apps"), or hold it back for a few seconds after Home. So the screen is started, looked for, started again, and when
 * it is still not there the sender is told and the TV asks the person to open Luch ({@link ScreenOpener} does each
 * act).
 *
 * <p>Two kinds. A cast (media, photo, doc, open_app) says it is ready only once its screen is up; not up after
 * {@link Rules#giveUpMs} (6.5 s) it tells the sender {@code screen_not_shown} and waits {@link #WAIT_MS} for the person, then
 * ends. A session (mirroring, sound only) said ready with its ports already: not up after 8 s it ends, as it always
 * has, unless the notification to tap is up, which gives the person a minute from the start.
 */
final class ScreenPlan {
    enum Act {
        /** Start the screen (again). */
        LAUNCH,
        /** The screen is up: the cast's ready goes to the sender. */
        READY,
        /** Tell the sender {@code screen_not_shown}; the show waits for the person. */
        NOT_SHOWN,
        /** Put the notification to tap up; say {@link #offered} whether it is. */
        OFFER,
        /** A toast on the TV: open Luch. */
        TOAST,
        /** Give up: the show ends with {@code stop reason=screen_not_shown}. */
        END
    }

    static final class Rules {
        /** Not up this long after the start: said, then waited for or ended. */
        final long giveUpMs;
        /** Whether this kind's ready waits for the screen (a cast) or went already (a session, with its ports). */
        final boolean readyWhenShown;
        /** Whether the sender is told {@code screen_not_shown} at {@link #giveUpMs}, the show kept waiting. */
        final boolean errorAtGiveUp;
        /** When to ask for the notification to tap, -1 never. */
        final long offerAtMs;
        /** When the toasts start. */
        final long toastFromMs;

        Rules(long giveUpMs, boolean readyWhenShown, boolean errorAtGiveUp, long offerAtMs, long toastFromMs) {
            this.giveUpMs = giveUpMs;
            this.readyWhenShown = readyWhenShown;
            this.errorAtGiveUp = errorAtGiveUp;
            this.offerAtMs = offerAtMs;
            this.toastFromMs = toastFromMs;
        }
    }

    /**
     * media, photo, doc, open_app: said not shown at 6.5 s, past the 5 s Android before 10 holds a start after Home,
     * so that a screen it lets up at 5 s is not reported.
     */
    static final Rules CAST = new Rules(6500, true, true, -1, 6500);
    /**
     * Mirroring and sound only: the timings mirroring always had (the notification at 2 s, the end at 8 s); the toast
     * from 6 s, as a slow TV or the delay after Home may still bring the screen before.
     */
    static final Rules SESSION = new Rules(8000, false, false, 2000, 6000);

    /** The first look, then one each second while opening (Android delays a start after Home by up to 5 s). */
    static final long FIRST_CHECK_MS = 1500, RETRY_MS = 1000;
    /** While waiting for the person: started again now and then, in case the system lets it through. */
    static final long WAIT_RETRY_MS = 5000;
    /** A long toast shows about 3.5 s: the next one follows it. */
    static final long TOAST_MS = 3600;
    /** How long a show not shown waits for the person to open Luch. */
    static final long WAIT_MS = 60_000;

    private enum Phase { OPENING, WAITING, SHOWN, ENDED }

    final Rules rules;
    private final long start;
    private long lastLaunch, nextToast, waitUntil;
    private boolean offerAsked, offered, launchedAgain, claimed;
    private Phase phase = Phase.OPENING;

    ScreenPlan(Rules rules, long now) {
        this.rules = rules;
        this.start = now;
        this.lastLaunch = now;
        this.nextToast = now + rules.toastFromMs;
    }

    /** The first act: the screen is always started, also when its activity exists (it may be in the background). */
    List<Act> start() {
        return Collections.singletonList(Act.LAUNCH);
    }

    /** Whether the notification to tap went up (after {@link Act#OFFER}). */
    synchronized void offered(boolean up) {
        offered = up;
    }

    /** The show ended otherwise (stopped, replaced): nothing more. */
    synchronized void cancel() {
        phase = Phase.ENDED;
    }

    /** Neither up yet nor given up: the show is not on anyone's screen. */
    synchronized boolean unseen() {
        return phase == Phase.OPENING || phase == Phase.WAITING;
    }

    /**
     * A screen started for this plan came up and takes it (open_app: starts the app): true once, while the plan still
     * waits for its screen. The plan starts the screen again each second and Android may let several through at once;
     * only the first opens the app.
     */
    synchronized boolean claim() {
        if (claimed || !unseen()) return false;
        claimed = true;
        return true;
    }

    /** Told the sender and waiting for the person to open Luch. */
    synchronized boolean waiting() {
        return phase == Phase.WAITING;
    }

    /**
     * Whether the black plate ("Luch: opening …") belongs on the screen now: only while the screen is being opened.
     * Not shown, waiting for the person or for the notification's tap, the home screen is theirs again.
     */
    synchronized boolean plateWanted() {
        return phase == Phase.OPENING;
    }

    /** What to do at {@code now}, with the screen up or not. */
    synchronized List<Act> step(long now, boolean shown) {
        if (phase == Phase.SHOWN || phase == Phase.ENDED) return Collections.emptyList();
        List<Act> acts = new ArrayList<>(2);
        if (shown) {
            phase = Phase.SHOWN;
            if (rules.readyWhenShown) acts.add(Act.READY);
            return acts;
        }
        long t = now - start;
        if (phase == Phase.OPENING) {
            if (rules.offerAtMs >= 0 && !offerAsked && t >= rules.offerAtMs) {
                offerAsked = true;
                acts.add(Act.OFFER);
            }
            if (t >= rules.giveUpMs) {
                if (rules.errorAtGiveUp) {
                    acts.add(Act.NOT_SHOWN);
                    waitUntil = now + WAIT_MS;
                } else if (offered) {
                    waitUntil = start + WAIT_MS;
                } else {
                    phase = Phase.ENDED;
                    acts.add(Act.END);
                    return acts;
                }
                phase = Phase.WAITING;
                lastLaunch = now;
            } else if (now - lastLaunch >= (launchedAgain ? RETRY_MS : FIRST_CHECK_MS)) {
                launchedAgain = true;
                lastLaunch = now;
                acts.add(Act.LAUNCH);
            }
        } else {
            if (now >= waitUntil) {
                phase = Phase.ENDED;
                acts.add(Act.END);
                return acts;
            }
            if (now - lastLaunch >= WAIT_RETRY_MS) {
                lastLaunch = now;
                acts.add(Act.LAUNCH);
            }
        }
        if (now >= nextToast) {
            acts.add(Act.TOAST);
            while (nextToast <= now) nextToast += TOAST_MS;
        }
        return acts;
    }

    // ---- what the sender is told ----

    /** The screen did not come up (yet): PROTOCOL.md, "screen_not_shown". */
    static JSONObject notShown(String what) {
        try {
            return new JSONObject().put("t", "error").put("code", "screen_not_shown").put("for", what);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** Nobody opened it: the show ends. */
    static JSONObject gaveUp() {
        try {
            return new JSONObject().put("t", "stop").put("by", "receiver").put("reason", "screen_not_shown");
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** A cast's ready once its screen is up; null for a doc, whose screen says it once the file is in. */
    static JSONObject ready(String what, String app) {
        try {
            switch (what) {
                case "media":
                    return new JSONObject().put("t", "media_ready");
                case "photo":
                    return new JSONObject().put("t", "photo_ready");
                case "open_app":
                    return new JSONObject().put("t", "app_opened").put("app", app);
                default:
                    return null;
            }
        } catch (JSONException e) {
            return null;
        }
    }
}
