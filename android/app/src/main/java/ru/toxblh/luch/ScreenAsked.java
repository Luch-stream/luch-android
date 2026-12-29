// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.security.GeneralSecurityException;

/**
 * "Show this phone's screen on ...?" (PROTOCOL.md 4n, 8): Allow or Deny, then Android's own question, and the yes goes
 * out once that was granted. A notification opens it, and it opens at once where Android lets an app in the background.
 * Its own task, as CameraAsk's: answering goes back to the app that was open.
 */
public class ScreenAsked extends Activity {
    private static final String CHANNEL = "screen_ask", PREF = "screen_asked";
    private static final int NOTIFICATION = 16, AUDIO = 1, CAPTURE = 2, WAIT_MS = 60_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static ScreenAnswer.Question waiting;
    private static ScreenAsked shown;

    /** Whether paired devices may ask for this phone's screen (on until switched off); a TV is not asked. */
    static boolean enabled(Context c) {
        return !Ui.isTv(c) && c.getSharedPreferences("luch", MODE_PRIVATE).getBoolean(PREF, true);
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("luch", MODE_PRIVATE).edit().putBoolean(PREF, on).apply();
    }

    /** The ask port, listening; the port is {@code [0]}. Off the main thread: the key may be made here. */
    static ScreenAnswer listen(Context context, int[] port) throws IOException, GeneralSecurityException {
        Context app = context.getApplicationContext();
        ScreenAnswer a = new ScreenAnswer(new ScreenAnswer.Host() {
            @Override
            public String pin(String receiverId) {
                return Link.pins(app).get(receiverId);
            }

            @Override
            public boolean showing(String receiverId) {
                Sender.Session s = Sender.current;
                return Sender.active() && s != null && s.to.id.equals(receiverId);
            }

            @Override
            public boolean busy() {
                MirrorSession m = MirrorSession.current;
                return Sender.active() || ScreenCapture.active() || (m != null && !m.ended());
            }

            @Override
            public boolean ask(ScreenAnswer.Question q) {
                if (!canAsk(app)) return false;
                MAIN.post(() -> put(app, q));
                return true;
            }

            @Override
            public void withdraw(ScreenAnswer.Question q) {
                MAIN.post(() -> {
                    if (waiting == q) close(app);
                });
            }

            @Override
            public void log(String line) {
                Log.i(LuchService.TAG, line);
            }
        }, WAIT_MS);
        port[0] = a.start(Identity.load(app, Link.ALIAS), ScreenAnswer.PORT);
        return a;
    }

    /** Without notifications only an app in front can put the question. */
    private static boolean canAsk(Context c) {
        if (Build.VERSION.SDK_INT < 24 || nm(c).areNotificationsEnabled()) return true;
        ActivityManager.RunningAppProcessInfo me = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(me);
        return me.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    }

    private static NotificationManager nm(Context c) {
        return (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private static void put(Context c, ScreenAnswer.Question q) {
        close(c);
        waiting = q;
        Intent open = new Intent(c, ScreenAsked.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm(c).createNotificationChannel(new NotificationChannel(CHANNEL, c.getString(R.string.screen_ask_channel),
                    NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(c, CHANNEL);
        } else {
            b = new Notification.Builder(c).setPriority(Notification.PRIORITY_HIGH);
        }
        nm(c).notify(NOTIFICATION, b.setSmallIcon(R.drawable.ic_luch)
                .setContentTitle(c.getString(R.string.screen_ask_title, q.name))
                .setContentText(c.getString(R.string.screen_ask_message))
                .setContentIntent(PendingIntent.getActivity(c, NOTIFICATION, open,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setAutoCancel(true).build());
        try {
            c.startActivity(open);
        } catch (RuntimeException blocked) {
            // the notification is the way then
        }
    }

    private static void close(Context c) {
        waiting = null;
        nm(c).cancel(NOTIFICATION);
        ScreenAsked a = shown;
        shown = null;
        if (a == null) return;
        a.finishActivity(CAPTURE);   // Android's question goes with ours
        if (a.dialog != null) a.dialog.dismiss();
        // a moment more on the screen: the capture's service starts while the person sees Luch
        MAIN.postDelayed(a::finish, 400);
    }

    private AlertDialog dialog;
    private ScreenAnswer.Question question;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        question = waiting;
        if (question == null || shown != null) {
            finish();   // over meanwhile, or up already (the notification tapped as well)
            return;
        }
        Ui.theme(this, false);
        shown = this;
        dialog = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(getString(R.string.screen_ask_title, question.name))
                .setMessage(R.string.screen_ask_message)
                .setPositiveButton(R.string.camera_ask_allow, (d, w) -> allowed())
                .setNegativeButton(R.string.camera_ask_deny, (d, w) -> over(true))
                .setOnCancelListener(d -> over(false))
                .create();
        dialog.setCanceledOnTouchOutside(false);   // a stray tap beside it is no answer
        dialog.show();
    }

    private void over(boolean deny) {
        if (question != waiting) return;
        if (deny) question.deny();
        else question.dismissed();
        close(getApplicationContext());
    }

    /** The sound goes under the microphone's permission (Android 10+); without it the picture goes alone. */
    private void allowed() {
        if (Build.VERSION.SDK_INT >= 29 && getSharedPreferences("luch", MODE_PRIVATE).getBoolean("send_audio", true)
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, AUDIO);
        } else {
            capture();
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == AUDIO && question == waiting) capture();
    }

    private void capture() {
        try {
            startActivityForResult(((MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE))
                    .createScreenCaptureIntent(), CAPTURE);
        } catch (ActivityNotFoundException | SecurityException none) {
            android.widget.Toast.makeText(this, R.string.send_no_capture, android.widget.Toast.LENGTH_LONG).show();
            over(false);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != CAPTURE || question == null || question != waiting) return;
        if (result != RESULT_OK || data == null) {
            over(false);
            return;
        }
        Context app = getApplicationContext();
        Luch.Receiver to = receiver(question);
        String codec = getSharedPreferences("luch", MODE_PRIVATE).getString("sender_codec", "auto");
        // To its Luch, whatever way was picked for shows from here: that is who asked.
        question.yes(() -> MAIN.post(() -> {
            try {
                SenderService.start(app, result, data, to, codec, null);
            } catch (RuntimeException notNow) {
                Log.w(LuchService.TAG, "asked for the screen, not started: " + notNow.getMessage());
            }
        }));
        close(app);
    }

    /** Who asked, as the lists have it; else at the address it asked from, on Luch's port. */
    private static Luch.Receiver receiver(ScreenAnswer.Question q) {
        for (Luch.Receiver r : Luch.receivers()) if (r.id.equals(q.id)) return r;
        return new Luch.Receiver(q.id, q.name, "", Address.text(q.from), Luch.PORT, "");
    }

    @Override
    protected void onDestroy() {
        // Gone without an answer (swiped away): the question is closed. A dismissed() after an answer does nothing.
        if (shown == this) {
            if (question == waiting && question != null) question.dismissed();
            close(getApplicationContext());
        }
        super.onDestroy();
    }
}
