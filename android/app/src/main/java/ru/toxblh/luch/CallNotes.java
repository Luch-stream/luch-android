// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.telecom.TelecomManager;

/**
 * Who is calling, read from the dialer's own call notification: the way that needs neither the call log nor the
 * contacts (docs/calls.md), and the only one in Google Play's build. Only notifications of the phone's dialer in the
 * category "call" are looked at, only their title line (the contact's name, or the number), and only while calls are
 * on for a computer and the person chose "Show who is calling"; nothing is kept. The person turns it on in Android's
 * "Notification access" after reading what it does ({@code CallsActivity}).
 */
public class CallNotes extends NotificationListenerService {
    static boolean enabled(Context c) {
        String on = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return on != null && on.contains(new ComponentName(c, CallNotes.class).flattenToString());
    }

    /**
     * Bound, perhaps in the middle of a call (Luch started again, the access just given): the call notification that
     * is already up is read too.
     */
    @Override
    public void onListenerConnected() {
        try {
            StatusBarNotification[] up = getActiveNotifications();
            for (int i = 0; up != null && i < up.length; i++) onNotificationPosted(up[i]);
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "calls: the notifications could not be read: " + CallRedact.failure(e));
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            CallsHub hub = Calls.hub(this);
            if (hub == null || !hub.consent().any() || !hub.consent().who()) return;
            Notification n = sbn.getNotification();
            if (n == null || !Notification.CATEGORY_CALL.equals(n.category) || !dialer(sbn.getPackageName())) return;
            Bundle extras = n.extras;
            CharSequence title = extras == null ? null : extras.getCharSequence(Notification.EXTRA_TITLE);
            CallerLine who = CallerLine.of(title);
            if (who.number != null || who.name != null) hub.identity(who.number, who.name);
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "calls: a call notification could not be read: " + CallRedact.failure(e));
        }
    }

    /** The phone's dialer: the default one, the system's, or Android's own call screens. */
    private boolean dialer(String pkg) {
        if (pkg == null) return false;
        if (pkg.equals("com.android.server.telecom") || pkg.equals("com.android.incallui")) return true;
        if (Build.VERSION.SDK_INT < 23) return false;
        TelecomManager tm = Compat.service(this, TelecomManager.class);
        if (tm == null) return false;
        if (pkg.equals(tm.getDefaultDialerPackage())) return true;
        return Build.VERSION.SDK_INT >= 29 && pkg.equals(tm.getSystemDialerPackage());
    }
}
