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
    /** The question on the screen now, to be taken away when it no longer stands. */
    private static InputAsk shown;
    /** The running question's two-minute timer: taken away with its question, so it never answers a later one. */
    private static Runnable timer;

    /** Asks on the main thread; {@code reply} is called once, on the main thread. */
    static void ask(Context context, String tvName, Reply reply) {
        MAIN.post(() -> {
            // one question at a time: an older one (another TV's, maybe) is closed first and answered no, so its
            // dialog cannot answer this one
            Reply older = waiting;
            waiting = null;
            close(context);
            if (older != null) older.answer("no");
            waiting = reply;
            tv = InputWords.name(tvName);
            Intent open = new Intent(context, InputAsk.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            notify(context, open);
            try {
                context.startActivity(open);
            } catch (RuntimeException blocked) {
                // the notification is the way then
            }
            Runnable t = new Runnable() {
                @Override
                public void run() {
                    if (timer == this) answer(context, "no");   // no answer is a no, as luchd's and the Mac's
                }
            };
            timer = t;
            MAIN.postDelayed(t, WAIT_MS);
        });
    }

    /** The session ended: its question goes from the screen and the notifications, unanswered. */
    static void withdraw(Context context, Reply reply) {
        MAIN.post(() -> {
            if (waiting != reply) return;
            waiting = null;
            close(context);
        });
    }

    private static void answer(Context context, String grant) {
        Reply r = waiting;
        waiting = null;
        close(context);
        if (r != null) r.answer(grant);
    }

    private static void close(Context context) {
        if (timer != null) MAIN.removeCallbacks(timer);
        timer = null;
        ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(NOTIFICATION);
        InputAsk a = shown;
        shown = null;
        if (a != null) {
            a.answered = true;
            if (a.dialog != null) a.dialog.dismiss();
            a.finish();
        }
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
    private AlertDialog dialog;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (waiting == null) {
            finish();
            return;
        }
        Ui.theme(this, false);
        shown = this;
        AlertDialog d = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(getString(R.string.input_ask_title, tv))
                .setMessage(R.string.input_ask_message)
                .setPositiveButton(R.string.input_ask_once, (x, w) -> done("once"))
                .setNeutralButton(R.string.input_ask_always, (x, w) -> done("always"))
                .setNegativeButton(R.string.input_ask_no, (x, w) -> done("no"))
                .setOnCancelListener(x -> done("no"))   // Back: a no to this request
                .create();
        d.setCanceledOnTouchOutside(false);   // a stray tap beside it is no answer
        dialog = d;
        d.show();
    }

    @Override
    protected void onDestroy() {
        if (shown == this) shown = null;
        super.onDestroy();
    }

    private void done(String grant) {
        if (answered) return;
        answered = true;
        answer(getApplicationContext(), grant);
        finish();
    }
}
