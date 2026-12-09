// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.os.PowerManager;

/**
 * A show wakes the TV, as a press of its remote would: from sleep, and from its screensaver too. Every show's start
 * asks (mirroring and sound in MirrorSession, media, photo, doc and open_app in ScreenOpener), and so does a question
 * to a sender already let in (PairPrompt.ask: takeover, direct; not a stranger's pairing card); a turn within a show, or the sender's own later start in the same session, does not, so a
 * TV the person put to sleep stays asleep until something new comes.
 *
 * <p>The new screen coming up does neither by itself: before Android 8.1 FLAG_TURN_SCREEN_ON only works for a window
 * already showing, setTurnScreenOn turns a dark screen on but leaves a dream over the new one (issue #1), and an
 * open_app has no screen of Luch's to carry the flag. Nor does it count as the person's activity: a TV whose
 * screensaver started 10 minutes ago went to sleep 14 s into a song (Horizon, Android 14). The wake-up ends the dream
 * and starts the idle count again; from there the screen's FLAG_KEEP_SCREEN_ON keeps it awake. Asked always: a
 * dreaming TV still says it is interactive. From Android 14 the wake-up needs TURN_SCREEN_ON (the manifest).
 *
 * <p>On a box on a TV's HDMI input the system's own wake-up from sleep is what turns the TV on and switches it to the
 * box (CEC's One Touch Play, {@link HdmiCec}): an app may not send CEC itself. A box that is awake (or only dreaming)
 * sends nothing, so a TV turned off by its own remote, or on another input, stays as it is.
 */
final class Wake {
    private Wake() {
    }

    /** How many wake-ups were asked for, for the on-device test. */
    static final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger();

    @SuppressWarnings("deprecation")   // SCREEN_BRIGHT_WAKE_LOCK and ACQUIRE_CAUSES_WAKEUP: no other way for an app
    static void screen(Context context) {
        PowerManager pm = Compat.service(context, PowerManager.class);
        if (pm == null) return;
        boolean asleep = !pm.isInteractive();
        count.incrementAndGet();
        pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "luch:start")
                .acquire(3_000);   // released by itself
        if (asleep) Log.i(LuchService.TAG, "woke the screen");
    }
}
