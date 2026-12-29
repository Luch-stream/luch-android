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
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Map;

/**
 * The always-on part: announces this TV as {@code _luch._tcp}, keeps the control port open ({@link ControlServer}) and
 * lists the senders that announce themselves as {@code _luchsrc._tcp}. Started at boot; a foreground service so the
 * low-memory killer leaves it alone. Idle it is one thread blocked in accept() and the system's mDNS doing the rest.
 */
public class LuchService extends Service {
    /** The control port this receiver listens on (47800 unless taken), 0 until started; for on-device tests. */
    static volatile int listening;

    /** Whether the receiver runs now: on, it may still have been quit (QuitReceiver) or refused the foreground. */
    static volatile boolean running;

    static final String TAG = "Luch";
    private static final String CHANNEL = "luch";

    private NsdManager nsd;
    private NsdManager.RegistrationListener registration;
    private NsdManager.DiscoveryListener discovery;
    private NsdManager.DiscoveryListener discoveryReceivers;
    private ControlServer server;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** NsdManager resolves one service at a time; the rest wait here. */
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private boolean resolving;

    /**
     * Starts the receiver. From a screen of the app it is a plain start: startForegroundService would bind it to be in
     * the foreground within seconds, which a busy main thread or a stop in between can miss, and Android then ends the
     * app (ForegroundServiceDidNotStartInTimeException, seen on an OPPO). Android 8+ refuses a plain start from the
     * background; then, as after a boot, it is a foreground start.
     */
    static void start(Context context) {
        Intent intent = new Intent(context, LuchService.class);
        try {
            context.startService(intent);
            return;
        } catch (IllegalStateException background) {
            // not in the foreground: below
        }
        try {
            Compat.startForegroundService(context, intent);
        } catch (IllegalStateException notNow) {
            // Android 12+: not from the background (ForegroundServiceStartNotAllowedException is one); the next boot,
            // the app's screen or the tile start it.
            Log.i(TAG, "receiver not started now: " + notNow.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // Whoever starts the receiver (the app, the tile, a boot, another app: it is exported) ends a quit.
        Luch.setQuit(this, false);
        // The foreground first, before anything that could take time.
        goForeground();
        if (refused) return;
        running = true;
        Luch.addListener(marks);
        Luch.notifyListeners();   // the tile says the receiver is on
        // Battery, charging and thermal: cached from system callbacks, reported only on change.
        DeviceState.attach(this);
        nsd = Compat.service(this, NsdManager.class);
        server = new ControlServer(this);
        int port = server.start();
        listening = port;
        if (port <= 0) {
            Luch.setStatus(getString(R.string.status_port_busy));
            return;
        }
        announce(port);
        watchStandby();
        browseSenders();
        browseReceivers();
        self = this;
        refreshAsk();
        // Where mDNS does not get through: the card over Bluetooth LE too, when the TV has it (PROTOCOL.md 1c).
        Nearby.start(this);
        // After install or a firmware update there is no measurement yet: take it once things have settled.
        main.postDelayed(() -> Bench.autoRun(this, ControlServer::broadcastBench), 20_000);
        // Whether a show's wake-up brings the TV along (a box on HDMI with CEC on), for the log; off the main thread.
        Thread cec = new Thread(() -> Log.i(TAG, "hdmi: " + HdmiCec.describe(this)), "luch-cec");
        cec.setDaemon(true);
        cec.start();
        Updater.schedule(this, main);   // only in the GitHub build
    }

    private android.content.BroadcastReceiver standby;

    /** In guest mode pairings end with the TV session: the screen going off is the TV going to standby. */
    private void watchStandby() {
        standby = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                ControlServer.gate(c).standby();
                ShowWatch.appGone();   // the app a sender opened is no longer shown (PROTOCOL.md 4f, 4o)
            }
        };
        registerReceiver(standby, new android.content.IntentFilter(Intent.ACTION_SCREEN_OFF));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Each startForegroundService asks for the foreground again, also of a service already running.
        if (!refused) goForeground();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        // First: a session ending while the rest stops must not post the notification again after the service is gone.
        destroyed = true;
        running = false;
        // What was put off for later (a name tried again, the first benchmark, the update checks) stops with it.
        main.removeCallbacksAndMessages(null);
        Luch.removeListener(marks);
        try {
            if (registration != null) nsd.unregisterService(registration);
        } catch (RuntimeException ignored) {
        }
        try {
            if (discovery != null) nsd.stopServiceDiscovery(discovery);
            if (discoveryReceivers != null) nsd.stopServiceDiscovery(discoveryReceivers);
        } catch (RuntimeException ignored) {
        }
        if (server != null) server.stop();
        self = null;
        stopAsk();
        if (standby != null) unregisterReceiver(standby);
        Nearby.stop();
        DirectGroup.stop();
        DeviceState.detach(this);
        Luch.notifyListeners();   // the tile says the receiver is off
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void goForeground() {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.app_name),
                    NotificationManager.IMPORTANCE_MIN));
            builder = new Notification.Builder(this, CHANNEL);
        } else {
            // No channels before Android 8: the priority says the same.
            builder = new Notification.Builder(this).setPriority(Notification.PRIORITY_MIN);
        }
        posted = mark();
        Notification n = notification(builder, posted);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(1, n);
            }
        } catch (IllegalStateException notNow) {
            // Android 12+ refuses a foreground service started from the background, as when the system brings a sticky
            // service back after it ended the process: the receiver waits for the next boot, the app or the tile.
            Log.i(TAG, "receiver not in the foreground now: " + notNow.getMessage());
            refused = true;
            stopSelf();
        }
    }

    @SuppressWarnings("deprecation")   // addAction(icon, …): the one that works from Android 5
    private Notification notification(Notification.Builder builder, String mark) {
        PendingIntent quit = PendingIntent.getBroadcast(this, 0, new Intent(this, QuitReceiver.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return builder
                .setSmallIcon(Icons.drawable(mark))
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notification_text))
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.quit), quit)
                .build();
    }

    /** The receiver's mark now (luch-parity spec/icons.json, tray), as its quick-settings tile shows it. */
    static String mark() {
        MirrorSession s = MirrorSession.current;
        boolean live = s != null && !s.ended();
        return Icons.receiverTray(live && s.asking(), PairPrompt.current != null, live);
    }

    /**
     * Set first in onDestroy: a refresh already queued on the main thread posts nothing then, and what mDNS still
     * posts from its own thread neither announces nor resolves.
     */
    private volatile boolean destroyed;

    /** The mark last posted: the notification is posted again only when it changes. */
    private volatile String posted;

    private final Luch.Listener marks = () -> main.post(this::refreshMark);

    private void refreshMark() {
        String now = mark();
        if (refused || destroyed || now.equals(posted)) return;
        posted = now;
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this).setPriority(Notification.PRIORITY_MIN);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(1, notification(builder, now));
    }

    /** The foreground was refused: onCreate stops there, onDestroy has nothing to undo. */
    private boolean refused;

    /** Tries left for a free service name: the name as is, then "name (2)", "name (3)". */
    private int nameTry;

    private void announce(int port) {
        if (destroyed) return;
        NsdServiceInfo info = new NsdServiceInfo();
        // Android's mDNS wants a name unique across all of the device's services, whatever their type, and the TV's
        // own name is usually taken by its AirPlay or Cast receiver. Senders show the TXT "name", not this.
        String base = Luch.name(this) + " · Luch";
        info.setServiceName(nameTry == 0 ? base : base + " (" + (nameTry + 1) + ")");
        info.setServiceType(Luch.TYPE_RECEIVER);
        info.setPort(port);
        info.setAttribute("v", String.valueOf(Luch.VERSION));
        info.setAttribute("id", Luch.id(this));
        info.setAttribute("name", Luch.name(this));
        info.setAttribute("model", Luch.model());
        info.setAttribute("dec", String.join(",", shortCodecs()));
        // "v" is the plain port's version, which every sender speaks; "tls" is where v1 with pairing is (PROTOCOL.md 1).
        if (ControlServer.tlsPort > 0) info.setAttribute("tls", String.valueOf(ControlServer.tlsPort));
        // What it announces (PROTOCOL.md 2, Address.announce): NsdManager's responder publishes the device's own
        // addresses itself, and an app cannot name the interfaces (setNetwork, Android 13+, takes one Network, and the
        // service would then have to follow every network change by hand). That holds the rule here: the control
        // ports listen on both families (DualStack, SenderPathTest), so no address it publishes refuses, and an
        // Android TV has no container or VM bridges for it to publish on. Which interfaces (a VPN's, Wi-Fi Direct's)
        // stays the system's choice, not the rule's by index: senders leave those out and race the rest (Link.race).
        registration = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo s) {
                Log.i(TAG, "announced as " + s.getServiceName() + " port " + port);
                Luch.setStatus(getString(R.string.status_announced, s.getServiceName()));
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo s, int error) {
                Log.w(TAG, "register failed " + error + " for " + s.getServiceName());
                // A name already on the network (another TV, or our own record left by a killed process).
                if (nameTry < 3) {
                    nameTry++;
                    main.postDelayed(() -> announce(port), 1000);
                    return;
                }
                Luch.setStatus(getString(R.string.status_announce_failed, error));
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo s) {
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo s, int error) {
            }
        };
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration);
    }

    // ---- this phone asked for its screen (PROTOCOL.md 4n): the ask port, and "_luchsrc._tcp" saying so ----

    private static volatile LuchService self;
    private ScreenAnswer ask;
    private NsdManager.RegistrationListener askRegistration;
    /** Counts the starts: one overtaken by a stop closes what it opened. */
    private int askTurn;

    /** The setting changed. */
    static void askChanged() {
        LuchService s = self;
        if (s != null) s.refreshAsk();
    }

    /** Main thread. */
    private void refreshAsk() {
        stopAsk();
        if (!ScreenAsked.enabled(this)) return;
        int turn = askTurn;
        Thread t = new Thread(() -> {
            try {
                int[] port = {0};
                ScreenAnswer a = ScreenAsked.listen(this, port);
                main.post(() -> {
                    if (destroyed || turn != askTurn) {
                        a.stop();
                        return;
                    }
                    ask = a;
                    announceAsk(port[0], 0);
                });
            } catch (IOException | java.security.GeneralSecurityException | RuntimeException e) {
                Log.w(TAG, "no ask port", e);
            }
        }, "luch-ask-start");
        t.setDaemon(true);
        t.start();
    }

    private void stopAsk() {
        askTurn++;
        if (ask != null) ask.stop();
        ask = null;
        try {
            if (askRegistration != null) nsd.unregisterService(askRegistration);
        } catch (RuntimeException ignored) {
            // never registered
        }
        askRegistration = null;
    }

    private void announceAsk(int port, int tried) {
        int turn = askTurn;
        NsdServiceInfo info = new NsdServiceInfo();
        // Unique across all of the device's services, whatever their type (announce).
        String base = Luch.name(this) + " · Luch screen";
        info.setServiceName(tried == 0 ? base : base + " (" + (tried + 1) + ")");
        info.setServiceType(Luch.TYPE_SENDER);
        info.setPort(port);
        info.setAttribute("v", String.valueOf(Luch.VERSION));
        info.setAttribute("id", Luch.id(this));
        info.setAttribute("name", Luch.name(this));
        info.setAttribute("ask", String.valueOf(port));
        info.setAttribute("asks", "screen");   // no reports (6d) on this port
        askRegistration = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo s) {
                Log.i(TAG, "can be asked for its screen on port " + port);
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo s, int error) {
                Log.w(TAG, "ask register failed " + error);
                main.postDelayed(() -> {
                    if (!destroyed && turn == askTurn && tried < 3) announceAsk(port, tried + 1);
                }, 1000);
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo s) {
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo s, int error) {
            }
        };
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, askRegistration);
    }

    private static String[] shortCodecs() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String mime : Luch.decoders()) {
            switch (mime) {
                case "video/avc": out.add("avc"); break;
                case "video/hevc": out.add("hevc"); break;
                case "video/av01": out.add("av1"); break;
                case "video/x-vnd.on2.vp9": out.add("vp9"); break;
                default: break;
            }
        }
        return out.toArray(new String[0]);
    }

    private void browseSenders() {
        discovery = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String type) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo s) {
                main.post(() -> {
                    if (destroyed) return;
                    toResolve.add(s);
                    resolveNext();
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo s) {
                Log.i(TAG, "sender gone: " + s.getServiceName());
                Luch.gone(s.getServiceName());
            }

            @Override
            public void onDiscoveryStopped(String type) {
            }

            @Override
            public void onStartDiscoveryFailed(String type, int error) {
                Log.w(TAG, "browse failed " + error);
            }

            @Override
            public void onStopDiscoveryFailed(String type, int error) {
            }
        };
        nsd.discoverServices(Luch.TYPE_SENDER, NsdManager.PROTOCOL_DNS_SD, discovery);
    }

    /** The other receivers on the network: where this device can show its own screen. */
    private void browseReceivers() {
        discoveryReceivers = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String type) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo s) {
                main.post(() -> {
                    if (destroyed) return;
                    toResolve.add(s);
                    resolveNext();
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo s) {
                Luch.receiverGone(s.getServiceName());
            }

            @Override
            public void onDiscoveryStopped(String type) {
            }

            @Override
            public void onStartDiscoveryFailed(String type, int error) {
                Log.w(TAG, "browse receivers failed " + error);
            }

            @Override
            public void onStopDiscoveryFailed(String type, int error) {
            }
        };
        nsd.discoverServices(Luch.TYPE_RECEIVER, NsdManager.PROTOCOL_DNS_SD, discoveryReceivers);
    }

    @SuppressWarnings("deprecation")   // resolveService: its replacement needs API 34, this runs from 26
    private void resolveNext() {
        if (destroyed || resolving || toResolve.isEmpty()) return;
        resolving = true;
        NsdServiceInfo next = toResolve.poll();
        nsd.resolveService(next, new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo s, int error) {
                main.post(() -> {
                    if (destroyed) return;
                    resolving = false;
                    resolveNext();
                });
            }

            @Override
            public void onServiceResolved(NsdServiceInfo s) {
                Map<String, byte[]> txt = s.getAttributes();
                String id = text(txt, "id", s.getServiceName());
                String name = text(txt, "name", s.getServiceName());
                java.util.List<String> hosts = Compat.nsdHosts(LuchService.this, s);   // in the order tried (PROTOCOL.md 2)
                String host = hosts.isEmpty() ? "" : hosts.get(0);
                if (host.isEmpty()) {
                    // only through a VPN or with no address: not a peer on this LAN (PROTOCOL.md 2)
                    Log.i(TAG, "found with no LAN address, left out: " + name);
                } else if (s.getServiceType() != null && s.getServiceType().contains("luchsrc")) {
                    if (!id.equals(Luch.id(LuchService.this))) {   // this phone's own
                    Log.i(TAG, "sender nearby: " + name + " " + host + " id=" + id + " ask=" + text(txt, "ask", "-"));
                    Luch.nearby(s.getServiceName(), new Luch.Peer(id, name, host, ScreenAsk.port(text(txt, "ask", "")),
                            Luch.Peer.asksScreen(text(txt, "asks", ""))));
                    }
                } else if (!id.equals(Luch.id(LuchService.this))) {
                    Log.i(TAG, "receiver nearby: " + name + " " + hosts + " port " + s.getPort() + " id=" + id);
                    Luch.receiver(s.getServiceName(), new Luch.Receiver(id, name, text(txt, "model", ""), hosts,
                            s.getPort(), text(txt, "dec", ""), number(text(txt, "tls", ""))));
                }
                main.post(() -> {
                    if (destroyed) return;
                    resolving = false;
                    resolveNext();
                });
            }
        });
    }

    private static int number(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String text(Map<String, byte[]> txt, String key, String fallback) {
        byte[] b = txt == null ? null : txt.get(key);
        return b == null ? fallback : new String(b, StandardCharsets.UTF_8);
    }
}
