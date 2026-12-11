// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;

import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Runs the ReportQueue of this device (a phone's or a TV's problem reports that did not go): at the app's start, when
 * one is added, at its next try's time and when a network comes up; tells the person once one goes ("Report LUCH-…
 * delivered"). The queue's rules are plain Java (ReportQueue, JVM test); this is only its clock and its triggers.
 */
final class ReportDelivery {
    static final String CHANNEL = "reports";
    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "luch-report-queue");
        t.setDaemon(true);
        return t;
    });
    private static ReportQueue queue;
    private static Context app;
    private static ScheduledFuture<?> next;
    private static boolean watching;

    private ReportDelivery() {
    }

    /** The queue, or null in a build without a report DSN (nothing to send to). */
    static synchronized ReportQueue queue(Context context) {
        if (queue != null) return queue;
        ReportUpload.Dsn dsn = ReportUpload.Dsn.parse(BuildConfig.REPORT_DSN);
        if (dsn == null) return null;
        app = context.getApplicationContext();
        String base = ReportFiles.base(dsn);
        queue = new ReportQueue(new File(app.getFilesDir(), "report-queue"), new ReportQueue.Transport() {
            @Override
            public void post(JSONObject event) throws ReportUpload.Failure {
                new ReportUpload(dsn).sendEvent(event, BuildConfig.VERSION_NAME);
            }

            @Override
            public List<String> upload(String eventId, List<ReportUpload.Attachment> files) {
                List<ReportFiles.Placed> placed = new java.util.ArrayList<>();
                for (ReportUpload.Attachment a : files) placed.add(new ReportFiles.Placed(a, a.name, ReportFiles.Where.UPLOAD));
                return ReportFiles.upload(base, eventId, placed, "luch-android/" + BuildConfig.VERSION_NAME,
                        Thread::sleep, n -> { }, () -> false).failed;
            }
        }, base);
        return queue;
    }

    /** Tries what is due now, on the queue's thread, and sets the next try; watches the network while any waits. */
    static void kick(Context context) {
        ReportQueue q = queue(context);
        if (q == null) return;
        try {
            WORKER.execute(ReportDelivery::run);
        } catch (RuntimeException ignored) {
            // the process is going: the next start tries
        }
    }

    private static void run() {
        ReportQueue q = queue;
        try {
            List<String> before = q.pending();
            q.run(System.currentTimeMillis());
            for (String id : before) {
                ReportQueue.State s = q.state(id);
                if (s == ReportQueue.State.DELIVERED) {
                    int left = q.filesNotSent(id).size();
                    Log.i(LuchService.TAG, "report " + ReportUpload.number(id) + " delivered from the queue"
                            + (left > 0 ? ", " + left + " file(s) not sent" : ""));
                    tell(id, left == 0 ? app.getString(R.string.report_delivered_later, ReportUpload.number(id))
                            : app.getString(R.string.report_delivered_partly, ReportUpload.number(id), left));
                } else if (s != ReportQueue.State.WAITING) {
                    Log.w(LuchService.TAG, "report " + ReportUpload.number(id) + " given up: " + s);
                    tell(id, app.getString(R.string.report_given_up, ReportUpload.number(id)));
                }
            }
        } catch (RuntimeException e) {
            // never the app: the queue runs at every start
            Log.w(LuchService.TAG, "report queue: " + e.getClass().getSimpleName());
        }
        long at = q.nextOfAll();
        synchronized (ReportDelivery.class) {
            if (next != null) next.cancel(false);
            next = at < 0 ? null : WORKER.schedule(ReportDelivery::run,
                    Math.max(1000, at - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
        }
        if (at >= 0) watchNetwork();
    }

    /** A network that comes up sends what waits at once (but a 429's wait stands). */
    private static synchronized void watchNetwork() {
        if (watching || app == null) return;
        ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    // on the queue's thread: no disk here; the first call comes at registration, when a try just failed
                    try {
                        WORKER.execute(() -> {
                            ReportQueue q = queue;
                            if (q == null || q.pending().isEmpty()) return;
                            q.networkBack(System.currentTimeMillis());
                            run();
                        });
                    } catch (RuntimeException ignored) {
                        // the process is going
                    }
                }
            });
            watching = true;
        } catch (RuntimeException e) {
            // no callbacks left (a limit of 100 per app): the timer still tries
        }
    }

    /** "Report LUCH-… delivered": what the person was told would happen, said when it did. */
    private static void tell(String id, String text) {
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(CHANNEL, app.getString(R.string.report_channel),
                        NotificationManager.IMPORTANCE_LOW));
                b = new Notification.Builder(app, CHANNEL);
            } else {
                b = new Notification.Builder(app);
            }
            b.setSmallIcon(R.drawable.ic_luch)
                    .setContentTitle(app.getString(R.string.report_problem))
                    .setContentText(text)
                    .setAutoCancel(true);
            nm.notify(("report-" + id).hashCode(), b.build());
        } catch (RuntimeException e) {
            // no notifications allowed: the log says it
        }
    }
}
