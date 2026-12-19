// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * Keeps this phone's camera and microphone open for a computer (PROTOCOL.md 4q): Android gives them only to a
 * foreground service of the types camera and microphone, and lets one start only while the person sees the app or has
 * just answered its notification, with the exemptions 4q's "Android" lists. Its notification says who uses what, with
 * Stop. A start the system refuses is told as "background": {@link CameraSession} then asks for the person's tap.
 */
public class CameraService extends Service {
    private static final String CHANNEL = "camera";
    private static final String ACTION_STOP = "ru.toxblh.luch.STOP_CAMERA";
    private static final int NOTIFICATION = 14;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** What the next start of the service opens, handed over in the process (an Intent cannot carry it). */
    private static CameraSession.Plan pending;
    private static CameraSession.Events pendingEvents;
    private static PhoneCamera rig;
    /** The preview's texture while its screen is up: a camera opened later shows there too. */
    private static android.graphics.SurfaceTexture previewTexture;
    /** The mark over other apps: made with the application's context, up only while the service starts. */
    @android.annotation.SuppressLint("StaticFieldLeak")
    private static View mark;

    static void open(Context context, CameraSession.Plan plan, CameraSession.Events events) {
        synchronized (CameraService.class) {
            pending = plan;
            pendingEvents = events;
        }
        MAIN.post(() -> {
            // Android 15 takes "display over other apps" for an exemption only with a window of it up
            showMark(context);
            try {
                Compat.startForegroundService(context, new Intent(context, CameraService.class));
            } catch (RuntimeException refused) {
                // ForegroundServiceStartNotAllowedException (Android 12+), or a SecurityException
                Log.w(LuchService.TAG, "camera: the service may not start from here: " + refused);
                hideMark(context);
                take();
                events.failed("background", null);
            }
        });
    }

    private static synchronized Object[] take() {
        Object[] p = pending == null ? null : new Object[] {pending, pendingEvents};
        pending = null;
        pendingEvents = null;
        return p;
    }

    static void change(CameraSession.Plan plan) {
        PhoneCamera r = rig;
        if (r != null) r.change(plan);
    }

    /** The phone's preview screen hands over its texture (null: it goes). */
    static void preview(android.graphics.SurfaceTexture texture) {
        MAIN.post(() -> {
            previewTexture = texture;
            PhoneCamera r = rig;
            if (r != null) r.preview(texture);
        });
    }

    static void keyframe() {
        PhoneCamera r = rig;
        if (r != null) r.keyframe();
    }

    static void close(Context context) {
        take();
        MAIN.post(() -> {
            hideMark(context);
            PhoneCamera r = rig;
            rig = null;
            if (r != null) r.stop();
            context.stopService(new Intent(context, CameraService.class));
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            CameraHost.session(this).stopHere();
            return START_NOT_STICKY;
        }
        Object[] p = take();
        CameraSession.Plan plan = p == null ? null : (CameraSession.Plan) p[0];
        CameraSession.Events events = p == null ? null : (CameraSession.Events) p[1];
        try {
            // First of all: started with startForegroundService, it must be in the foreground within seconds.
            goForeground(plan);
        } catch (RuntimeException refused) {
            // Android 14+: a SecurityException where the camera or the microphone may not be used from here
            Log.w(LuchService.TAG, "camera: not in the foreground: " + refused);
            hideMark(this);
            stopSelf();
            if (events != null) events.failed("background", null);
            return START_NOT_STICKY;
        }
        MAIN.postDelayed(() -> hideMark(this), 3000);
        if (plan == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        PhoneCamera old = rig;
        if (old != null) old.stop();
        try {
            CameraOut out = new CameraOut(plan.local, plan.peer, plan.videoPort, plan.audioPort, plan.key);
            rig = new PhoneCamera(this, plan, out, events);
            if (previewTexture != null) rig.preview(previewTexture);
            rig.start();
        } catch (java.io.IOException e) {
            events.failed("failed", "no socket: " + e);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        PhoneCamera r = rig;
        rig = null;
        if (r != null) r.stop();
        hideMark(this);
        super.onDestroy();
    }

    private void goForeground(CameraSession.Plan plan) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, getString(R.string.camera_channel), NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        boolean video = plan == null || plan.lens != null, audio = plan == null || plan.audioCodec != null;
        String who = plan == null ? getString(R.string.app_name) : plan.computer;
        PendingIntent stop = PendingIntent.getService(this, NOTIFICATION, new Intent(this, CameraService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent open = PendingIntent.getActivity(this, NOTIFICATION,
                new Intent(this, CameraPreview.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        b.setSmallIcon(R.drawable.ic_luch).setContentTitle(getString(video && audio ? R.string.camera_using_both
                        : video ? R.string.camera_using_camera : R.string.camera_using_mic, who))
                .setContentText(getString(R.string.camera_open_preview)).setContentIntent(open).setOngoing(true)
                .addAction(new Notification.Action.Builder(0, getString(R.string.camera_stop_button), stop).build());
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION, n, (video ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA : 0)
                    | (audio ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0));
        } else {
            startForeground(NOTIFICATION, n);
        }
    }

    /**
     * A small mark in the corner while the service starts, where Luch may draw over other apps: Android 15 takes that
     * permission for a reason to let the camera's service start only while a window of it is up.
     */
    private static void showMark(Context context) {
        if (Build.VERSION.SDK_INT < 30 || mark != null || !Settings.canDrawOverlays(context)) return;
        try {
            TextView v = new TextView(context.getApplicationContext());
            v.setText(R.string.camera_mark);
            v.setTextSize(11);
            v.setTextColor(0xFFFFFFFF);
            v.setBackgroundColor(0xB0000000);
            v.setPadding(12, 4, 12, 4);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).addView(v, lp);
            mark = v;
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "camera: no mark over other apps: " + e);
        }
    }

    private static void hideMark(Context context) {
        View v = mark;
        mark = null;
        if (v == null) return;
        try {
            ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).removeView(v);
        } catch (RuntimeException ignored) {
            // already gone
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
