// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

/**
 * What the phone says of a VPN in the show's way, on its screen and not only in the log: a show that could not reach
 * the TV through it (LanRoute.InTheWay), or one that went through its tunnel (VpnPath.afterShow). Luch's home shows it
 * in a dialog, at once when it is in front, else when it comes back within ten minutes; away from it, a toast says it
 * meanwhile.
 */
final class VpnNotes {
    private VpnNotes() {
    }

    private static final long KEEP_MS = 10 * 60_000;
    private static String pending;
    private static long pendingAt;
    /** The VPN (VpnPath.State.key) the note after a show was last said for: said once for one VPN. */
    static volatile String saidAfterShowFor;

    /** Says {@code text} to the person (any thread). */
    static void say(Context context, String text) {
        if (text == null || text.isEmpty()) return;
        Context app = context.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(() -> {
            synchronized (VpnNotes.class) {
                pending = text;
                pendingAt = SystemClock.elapsedRealtime();
            }
            if (!StatusActivity.inFront) Toast.makeText(app, text, Toast.LENGTH_LONG).show();
            Luch.notifyListeners();
        });
    }

    /** The dialog showing the note now, and its screen; the note stays until the person closes it. */
    private static AlertDialog shown;
    private static java.lang.ref.WeakReference<Activity> shownIn;

    /** The note waiting, if any and not too old. */
    private static synchronized String waiting() {
        if (pending != null && SystemClock.elapsedRealtime() - pendingAt > KEEP_MS) pending = null;
        return pending;
    }

    private static synchronized void seen(String t) {
        if (t.equals(pending)) pending = null;
    }

    /**
     * Shows the waiting note in {@code a} (main thread), when it is in front and not going: a dialog lost with its
     * screen (a turn of the phone) is shown again by the next one, as the note goes only when the person closes it.
     */
    static void showIn(Activity a) {
        if (!StatusActivity.inFront || a.isFinishing() || (Build.VERSION.SDK_INT >= 17 && a.isDestroyed())) return;
        String t = waiting();
        if (t == null) return;
        if (shown != null && shown.isShowing() && shownIn != null && shownIn.get() == a) return;
        try {
            shown = new AlertDialog.Builder(a, Compat.alertTheme())
                    .setTitle("VPN")
                    .setMessage(t)
                    .setPositiveButton(android.R.string.ok, (d, w) -> seen(t))
                    .setOnCancelListener(d -> seen(t))
                    .show();
            shownIn = new java.lang.ref.WeakReference<>(a);
        } catch (RuntimeException gone) {
            // the screen went meanwhile (BadTokenException): the note waits for the next one
            shown = null;
        }
    }

    /** The words after a show through the tunnel, with its round trip and the LAN's where they were measured. */
    static String afterShowText(Context c, VpnPath.Note n) {
        if (n.rttMs >= 0 && n.lanMs >= 0) return c.getString(R.string.vpn_after_rtt_lan, (int) n.rttMs, (int) n.lanMs);
        if (n.rttMs >= 0) return c.getString(R.string.vpn_after_rtt, (int) n.rttMs);
        return c.getString(R.string.vpn_after);
    }
}
