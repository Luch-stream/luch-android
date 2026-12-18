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

import java.util.ArrayList;
import java.util.List;

/**
 * "May <computer> use this phone's camera?" (PROTOCOL.md 4q, 6): Allow, Always allow, or Deny. A notification that
 * opens this screen, and the screen at once where Android lets an app in the background open one. The screen is also
 * where the system's own permissions for the camera and the microphone are asked, the first time, and where a computer
 * set to start at once is started when Android wants its person's tap. No answer in 60 s is a timeout.
 */
public class CameraAsk extends Activity {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    static final String CHANNEL = "camera_ask";
    private static final int NOTIFICATION = 15, PERMISSIONS = 1;
    private static final long WAIT_MS = 60_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static CameraSession.Answer waiting;
    private static String computer;
    private static boolean video, audio, tapOnly;
    private static CameraAsk shown;
    private static Runnable timer;

    static void ask(Context context, String name, boolean wantsVideo, boolean wantsAudio, boolean tap,
            CameraSession.Answer answer) {
        MAIN.post(() -> {
            close(context);
            waiting = answer;
            String n = name == null ? "" : name.trim();
            computer = n.isEmpty() ? context.getString(R.string.camera_ask_someone) : n.length() > 200 ? n.substring(0, 200) : n;
            video = wantsVideo;
            audio = wantsAudio;
            tapOnly = tap;
            Intent open = new Intent(context, CameraAsk.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            notify(context, open);
            try {
                context.startActivity(open);
            } catch (RuntimeException blocked) {
                // the notification is the way then
            }
            Runnable t = new Runnable() {
                @Override
                public void run() {
                    if (timer != this) return;
                    CameraSession.Answer a = take(context);
                    if (a != null) a.timeout();
                }
            };
            timer = t;
            MAIN.postDelayed(t, WAIT_MS);
        });
    }

    /** The question no longer stands (the computer left or stopped): it goes, unanswered. */
    static void withdraw(Context context) {
        MAIN.post(() -> take(context));
    }

    private static CameraSession.Answer take(Context context) {
        CameraSession.Answer a = waiting;
        waiting = null;
        close(context);
        return a;
    }

    private static void close(Context context) {
        if (timer != null) MAIN.removeCallbacks(timer);
        timer = null;
        ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(NOTIFICATION);
        CameraAsk a = shown;
        shown = null;
        if (a != null) {
            a.answered = true;
            if (a.dialog != null) a.dialog.dismiss();
            // a moment more on the screen: the camera's service starts while the person sees Luch
            MAIN.postDelayed(a::finish, 400);
        }
    }

    private static int title() {
        return video && audio ? R.string.camera_ask_both : video ? R.string.camera_ask_camera : R.string.camera_ask_mic;
    }

    private static void notify(Context context, Intent open) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(
                    new NotificationChannel(CHANNEL, context.getString(R.string.camera_ask_channel),
                            NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(context, CHANNEL);
        } else {
            b = new Notification.Builder(context).setPriority(Notification.PRIORITY_HIGH);
        }
        PendingIntent tap = PendingIntent.getActivity(context, NOTIFICATION, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).notify(NOTIFICATION,
                b.setSmallIcon(R.drawable.ic_luch).setContentTitle(context.getString(title(), computer))
                        .setContentText(context.getString(tapOnly ? R.string.camera_ask_tap : R.string.camera_ask_message))
                        .setContentIntent(tap).setAutoCancel(true).build());
    }

    private boolean answered, always;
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
        if (tapOnly) {
            // the yes is the setting's; being on the screen is all the system wanted: once this screen is up
            MAIN.postDelayed(() -> {
                if (shown == this && !answered) allowed(false);
            }, 300);
            return;
        }
        AlertDialog d = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(getString(title(), computer))
                .setMessage(R.string.camera_ask_message)
                .setPositiveButton(R.string.camera_ask_allow, (x, w) -> allowed(false))
                .setNeutralButton(R.string.camera_ask_always, (x, w) -> allowed(true))
                .setNegativeButton(R.string.camera_ask_deny, (x, w) -> done(a -> a.deny()))
                .setOnCancelListener(x -> done(a -> a.dismissed()))
                .create();
        d.setCanceledOnTouchOutside(false);   // a stray tap beside it is no answer
        dialog = d;
        d.show();
    }

    /** Yes: the system's permissions first, where they are still to be given. */
    private void allowed(boolean alwaysToo) {
        always = alwaysToo;
        if (Build.VERSION.SDK_INT >= 23 && !CameraHost.permitted(this, video, audio)) {
            List<String> need = new ArrayList<>();
            if (video) need.add(android.Manifest.permission.CAMERA);
            if (audio) need.add(android.Manifest.permission.RECORD_AUDIO);
            requestPermissions(need.toArray(new String[0]), PERMISSIONS);
            return;
        }
        done(a -> a.allow(always));
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != PERMISSIONS) return;
        if (CameraHost.permitted(this, video, audio)) done(a -> a.allow(always));
        else done(a -> a.noPermission());
    }

    @Override
    protected void onDestroy() {
        if (shown == this) shown = null;
        super.onDestroy();
    }

    private interface Said {
        void to(CameraSession.Answer a);
    }

    private void done(Said said) {
        if (answered) return;
        answered = true;
        CameraSession.Answer a = take(getApplicationContext());
        if (a != null) said.to(a);
        // take() closes this screen a moment later (close), while the camera's service starts
    }
}
