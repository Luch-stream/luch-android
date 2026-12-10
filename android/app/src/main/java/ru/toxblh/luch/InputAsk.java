// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

/**
 * "May <TV> control this phone?" (PROTOCOL.md 4i): allow once, always, or no. Opened at once where Android lets an
 * app in the background open a screen, and always as a notification that opens it. No answer in two minutes is a no.
 */
public class InputAsk extends Activity {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    /** The person's answer: "once", "always" or "no". */
    interface Reply {
        void answer(String grant);
    }

    static final String CHANNEL = "input";
    private static final int NOTIFICATION = 11;
    private static final long WAIT_MS = 120_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Reply waiting;
    private static String tv;

    /** Asks on the main thread; {@code reply} is called once, on the main thread. */
    static void ask(Context context, String tvName, Reply reply) {
        MAIN.post(() -> {
            if (waiting != null) waiting.answer("no");   // one question at a time: an older one is let go
            waiting = reply;
            tv = InputWords.name(tvName);
            Intent open = new Intent(context, InputAsk.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            notify(context, open);
            try {
                context.startActivity(open);
            } catch (RuntimeException blocked) {
                // the notification is the way then
            }
            MAIN.postDelayed(() -> {
                if (waiting == reply) answer(context, "no");
            }, WAIT_MS);
        });
    }

    private static void answer(Context context, String grant) {
        Reply r = waiting;
        waiting = null;
        ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(NOTIFICATION);
        if (r != null) r.answer(grant);
    }

    /** The channel of the question and of "cannot control" (SenderInput), made once. */
    static Notification.Builder builder(Context context) {
        if (Build.VERSION.SDK_INT >= 26) {
            ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(
                    new NotificationChannel(CHANNEL, context.getString(R.string.input_channel),
                            NotificationManager.IMPORTANCE_HIGH));
            return new Notification.Builder(context, CHANNEL);
        }
        return new Notification.Builder(context).setPriority(Notification.PRIORITY_HIGH);
    }

    private static void notify(Context context, Intent open) {
        PendingIntent tap = PendingIntent.getActivity(context, NOTIFICATION, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).notify(NOTIFICATION,
                builder(context).setSmallIcon(R.drawable.ic_luch)
                        .setContentTitle(context.getString(R.string.input_ask_title, tv))
                        .setContentText(context.getString(R.string.input_ask_message))
                        .setContentIntent(tap).setAutoCancel(true).build());
    }

    private boolean answered;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (waiting == null) {
            finish();
            return;
        }
        Ui.theme(this, false);
        new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(getString(R.string.input_ask_title, tv))
                .setMessage(R.string.input_ask_message)
                .setPositiveButton(R.string.input_ask_once, (d, w) -> done("once"))
                .setNeutralButton(R.string.input_ask_always, (d, w) -> done("always"))
                .setNegativeButton(R.string.input_ask_no, (d, w) -> done("no"))
                .setOnCancelListener(d -> done("no"))
                .show();
    }

    private void done(String grant) {
        if (answered) return;
        answered = true;
        answer(getApplicationContext(), grant);
        finish();
    }
}
