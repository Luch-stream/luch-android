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
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

/** Keeps the screen capture alive while this device shows its screen on a receiver (Android requires a foreground service). */
public class SenderService extends Service {
    private static final String CHANNEL = "sender";
    private static final String ACTION_STOP = "ru.toxblh.luch.STOP_SENDING";

    /** The TVs without Luch a screen is starting on, by id: an OtherTv is no Parcelable (mDNS may lose it meanwhile). */
    private static final java.util.Map<String, OtherTv> OTHER = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The way the screen goes to {@code to} when it is not Luch's own: a TV without Luch by the best way a ScreenSink
     * takes (or the one picked in "Other ways…"); a Luch receiver only when another way was picked there by hand (a
     * Luch receiver is the screen's way otherwise). Null: Luch.
     */
    static OtherTv otherWay(Context context, Luch.Receiver to) {
        String picked = CastService.picked(context, to.id);
        if (OtherTvs.isOther(to.id)) return ScreenSinks.pick(OtherTvs.waysTo(to, Luch.receivers()), picked);
        if (picked == null || "luch".equals(picked)) return null;
        OtherTv t = ScreenSinks.pick(OtherTvs.beside(to), picked);
        return t != null && t.way.equals(picked) ? t : null;
    }

    static void start(Context context, int resultCode, Intent projectionData, Luch.Receiver to, String codec) {
        start(context, resultCode, projectionData, to, codec, otherWay(context, to));
    }

    /** As above, {@code other} the way chosen before the capture question ({@link #otherWay}), null for Luch's. */
    static void start(Context context, int resultCode, Intent projectionData, Luch.Receiver to, String codec,
                      OtherTv other) {
        if (other == null && OtherTvs.isOther(to.id)) {
            Log.w(LuchService.TAG, "show screen: no way to that TV now");
            return;
        }
        if (other != null) {
            OTHER.put(other.id, other);
            Intent i = new Intent(context, SenderService.class).putExtra("code", resultCode)
                    .putExtra("data", projectionData).putExtra("other", other.id).putExtra("rx_name", other.name)
                    .putExtra("audio", context.getSharedPreferences("luch", Context.MODE_PRIVATE)
                            .getBoolean("send_audio", true));
            Compat.startForegroundService(context, i);
            return;
        }
        // The receiver itself goes along, not only its id: mDNS may lose it while the capture question is up.
        Intent i = new Intent(context, SenderService.class).putExtra("code", resultCode).putExtra("data", projectionData)
                .putExtra("rx", to.id).putExtra("rx_name", to.name).putExtra("rx_model", to.model)
                .putExtra("rx_address", to.address)
                .putStringArrayListExtra("rx_addresses", new java.util.ArrayList<>(to.addresses))
                .putExtra("rx_port", to.port).putExtra("rx_codecs", to.codecs)
                .putExtra("rx_tls", to.tlsPort).putExtra("codec", codec)
                .putExtra("audio", context.getSharedPreferences("luch", Context.MODE_PRIVATE).getBoolean("send_audio", true));
        Compat.startForegroundService(context, i);
    }

    private static final String ACTION_MOVED = "ru.toxblh.luch.SENDING_MOVED";

    /** The screen moved to {@code to} (PROTOCOL.md 4p): the notification names it. */
    static void moved(Context context, Luch.Receiver to) {
        try {
            context.startService(new Intent(context, SenderService.class).setAction(ACTION_MOVED).putExtra("rx_name", to.name)
                    .putExtra("rx", to.id));
        } catch (RuntimeException notNow) {
            // the service is in the foreground while it sends; a refusal leaves the old name only
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_MOVED.equals(intent.getAction())) {
            // only while the session it names sends: one that ended meanwhile leaves nothing to name
            Sender.Session s = Sender.current;
            String id = intent.getStringExtra("rx");
            try {
                if (Sender.active() && s != null && s.to.id.equals(id)) goForeground(intent.getStringExtra("rx_name"), id);
                else stopSelf();
            } catch (RuntimeException notNow) {
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            Sender.stop();
            ScreenCapture.stopCurrent();
            stopSelf();
            return START_NOT_STICKY;
        }
        String otherId = intent.getStringExtra("other");
        if (otherId != null) {
            OtherTv tv = OTHER.remove(otherId);
            // over Wi-Fi Direct the phone's Wi-Fi may pause while it shows: the notification says so until the group is
            // up and the phone is seen still on its Wi-Fi network (many phones run both at once)
            goForeground(tv != null ? tv.name : getString(R.string.app_name), null,
                    tv != null && OtherTv.MIRACAST.equals(tv.way) ? getString(R.string.miracast_direct_notification) : null);
            if (tv == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            projectOther(intent, tv);
            return START_NOT_STICKY;
        }
        Luch.Receiver to = receiver(intent);
        // First of all: started with startForegroundService, it must be in the foreground within seconds even when it
        // stops at once, or Android ends the app (ForegroundServiceDidNotStartInTimeException).
        goForeground(to != null ? to.name : getString(R.string.app_name), to != null ? to.id : null);
        if (to == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        project(intent, to, true);
        return START_NOT_STICKY;
    }

    /**
     * The capture from the person's answer, then the session. Android 14+ may refuse it with a SecurityException
     * ("Media projections require a foreground service of type MEDIA_PROJECTION") just after startForeground (seen on
     * an OPPO, ColorOS): asked again a moment later, in the foreground once more; a second refusal ends it in words and
     * a report, not a crash of the app.
     */
    private void project(Intent intent, Luch.Receiver to, boolean first) {
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        MediaProjection p;
        try {
            p = m.getMediaProjection(intent.getIntExtra("code", 0), intent.getParcelableExtra("data"));
        } catch (SecurityException refused) {
            if (first) {
                android.util.Log.w(LuchService.TAG, "screen capture refused, asking again: " + refused.getMessage());
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                    try {
                        goForeground(to.name, to.id);
                    } catch (RuntimeException ignored) {
                        // already in the foreground, or refused: the capture below says which
                    }
                    project(intent, to, false);
                }, 300);
                return;
            }
            JSONObject details = new JSONObject();
            try {
                details.put("rom", Build.DISPLAY).put("sdk", Build.VERSION.SDK_INT);
            } catch (org.json.JSONException ignored) {
            }
            Reports.error(this, "screen capture refused by Android", refused, details);
            android.widget.Toast.makeText(this, getString(R.string.sender_capture_refused),
                    android.widget.Toast.LENGTH_LONG).show();
            stopSelf();
            return;
        }
        if (p == null) {
            stopSelf();
            return;
        }
        Sender.begin(this, to, intent.getStringExtra("codec"), p, intent.getBooleanExtra("audio", false));
        Luch.notifyListeners();
    }

    /**
     * The capture for a TV without Luch: its way's ScreenSink driven by ScreenCapture; an end that was a failure is
     * said, and the service stops with the show.
     */
    private void projectOther(Intent intent, OtherTv tv) {
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        MediaProjection p;
        try {
            p = m.getMediaProjection(intent.getIntExtra("code", 0), intent.getParcelableExtra("data"));
        } catch (SecurityException refused) {
            android.widget.Toast.makeText(this, getString(R.string.sender_capture_refused),
                    android.widget.Toast.LENGTH_LONG).show();
            stopSelf();
            return;
        }
        ScreenSink sink = p == null ? null : ScreenSinks.make(tv, new ScreenUi(this, tv.name));
        if (sink == null) {
            if (p != null) p.stop();
            stopSelf();
            return;
        }
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        if (sink instanceof MiracastDirect) {
            ((MiracastDirect) sink).onGroupUp(() -> main.post(() -> {
                if (ScreenCapture.active() && onWifiNetwork()) goForeground(tv.name, null, null);
            }));
        }
        ScreenCapture.begin(this, sink, tv.name, p, intent.getBooleanExtra("audio", false), (why, failed) -> main.post(() -> {
            if (why != null) {
                String said = failed ? miracastWords(sink, why) : why;
                android.widget.Toast.makeText(this, getString(failed ? R.string.screen_other_failed
                        : R.string.screen_other_ended, tv.name, said), android.widget.Toast.LENGTH_LONG).show();
            }
            if (!Sender.active() && !ScreenCapture.active()) stopSelf();
        }));
    }

    /**
     * A Miracast show's failure in plain words, the Wi-Fi Direct step codes on a line of their own (what the owner of
     * the TV reports); another way's as it was said.
     */
    private String miracastWords(ScreenSink sink, String why) {
        boolean direct = sink instanceof MiracastDirect;
        if (!direct && !(sink instanceof MiceScreen)) return why;
        String said;
        switch (MiracastWords.kind(why)) {
            case MiracastWords.BUSY: said = getString(R.string.miracast_direct_busy); break;
            case MiracastWords.CANNOT: said = getString(R.string.miracast_direct_cannot) + " ("
                    + MiracastWords.detail(why) + ")"; break;
            case MiracastWords.NO_GROUP: said = getString(R.string.miracast_direct_no_group); break;
            case MiracastWords.NO_PIN: said = getString(R.string.mice_no_pin); break;
            case MiracastWords.WRONG_PIN: said = getString(R.string.mice_wrong_pins); break;
            case MiracastWords.REFUSED: said = getString(R.string.mice_refused); break;
            case MiracastWords.UNREACHABLE: said = getString(R.string.mice_unreachable); break;
            default: said = getString(direct ? R.string.miracast_direct_no_session : R.string.mice_no_session) + " (" + why
                    + ")";
        }
        if (!direct) return said;
        String report = ((MiracastDirect) sink).report();
        Log.i(LuchService.TAG, "miracast: wi-fi direct failed, kind " + MiracastWords.kind(why) + ": " + report);
        String codes = MiracastWords.codes(report);
        return codes.isEmpty() ? said : said + "\n" + codes;
    }

    /** What a TV without Luch asks of the person while its screen starts: an AirPlay TV's code or password. */
    static final class ScreenUi implements Link.Ui {
        private final Context context;
        private final String tvName;

        ScreenUi(Context context, String tvName) {
            this.context = context.getApplicationContext();
            this.tvName = tvName;
        }

        @Override
        public void allowOnTv() {
            // nothing to say: the TV asks its person itself
        }

        @Override
        public String code() {
            return null;   // Luch's six digits: not asked by a TV without Luch
        }

        @Override
        public String airPlayCode(String name, boolean password, Integer hint, String why, long waitMs)
                throws InterruptedException {
            return PairCode.askAirPlay(context, tvName, password, hint, why, waitMs);
        }

        @Override
        public String airPlayCode(String name, boolean password, Integer hint, String why) throws InterruptedException {
            return airPlayCode(name, password, hint, why, 0);
        }

        @Override
        public void airPlayCodeWaits(String name) {
            PairCode.again(context, tvName);
        }

        @Override
        public String micePin(String name, boolean wrong) throws InterruptedException {
            return PairCode.askMicePin(context, tvName, wrong);
        }
    }

    /** The receiver from the intent: the list's entry when it is still there, else the one the intent carries. */
    private static Luch.Receiver receiver(Intent intent) {
        String id = intent.getStringExtra("rx");
        if (id == null) return null;
        for (Luch.Receiver r : Luch.receivers()) if (r.id.equals(id)) return r;
        String address = intent.getStringExtra("rx_address");
        if (address == null) return null;
        java.util.List<String> all = intent.getStringArrayListExtra("rx_addresses");
        if (all == null || all.isEmpty()) all = java.util.Collections.singletonList(address);
        return new Luch.Receiver(id, intent.getStringExtra("rx_name"), intent.getStringExtra("rx_model"), all,
                intent.getIntExtra("rx_port", Luch.PORT), intent.getStringExtra("rx_codecs"), intent.getIntExtra("rx_tls", 0));
    }

    /** In the foreground, sending to {@code to}; {@code id}: its receiver, whose show "Move to ▸" moves (4p). */
    @SuppressWarnings("deprecation")   // addAction(icon, …): the one that works from Android 5
    private void goForeground(String to, String id) {
        goForeground(to, id, null);
    }

    /** As above; {@code text}: the notification's line instead of "Stop sending" (tapping still stops). */
    @SuppressWarnings("deprecation")
    private void goForeground(String to, String id, String text) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, getString(R.string.sender_channel), NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, SenderService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        b.setSmallIcon(R.drawable.ic_tray_showing).setContentTitle(getString(R.string.sender_notification, to))
                .setContentText(text != null ? text : getString(R.string.action_stop_send)).setContentIntent(stop).setOngoing(true);
        if (id != null) {
            b.addAction(android.R.drawable.ic_menu_share, getString(R.string.move_to), PendingIntent.getActivity(this, 2,
                    new Intent(this, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(StatusActivity.EXTRA_MOVE, id),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        }
        Notification n = b.build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(3, n);
        }
    }

    /** Whether the phone is on a Wi-Fi network (a Wi-Fi Direct group is none): its Wi-Fi did not go to the TV. */
    @SuppressWarnings("deprecation")   // getAllNetworks: its callback replacement waits; this is one look
    private boolean onWifiNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c != null && c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                        && !c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            // not allowed to look: the warning stays
        }
        return false;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
