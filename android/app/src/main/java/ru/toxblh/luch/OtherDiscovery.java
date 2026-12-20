// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Looks for TVs without Luch while a list of TVs is on the screen (the TVs page, the gallery, the share screen):
 * Google Cast devices, AirPlay receivers and Miracast sinks on the network (MS-MICE) by mDNS (NsdManager), DLNA renderers by SSDP (an M-SEARCH, then each
 * new one's description). What it finds goes to {@link OtherTvs}; when the last screen lets go, the look stops and
 * forgets them (nothing would say when they go). {@code _raop._tcp} lists no TV (it is AirPlay's sound, which the
 * phone does not send; a TV that takes videos announces {@code _airplay._tcp}): its port is the old way's RTSP port.
 */
final class OtherDiscovery {
    static final String TYPE_CAST = "_googlecast._tcp", TYPE_AIRPLAY = "_airplay._tcp", TYPE_MICE = "_display._tcp",
            TYPE_RAOP = "_raop._tcp";
    private static final String[] TYPES = {TYPE_CAST, TYPE_AIRPLAY, TYPE_MICE, TYPE_RAOP};
    /** M-SEARCH again this often while looking: a TV switched on later answers the next one. */
    private static final long SEARCH_EVERY_MS = 30_000;

    private static OtherDiscovery shared;
    private static int holders;

    private final NsdManager nsd;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final List<NsdManager.DiscoveryListener> browsing = new ArrayList<>();
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    /**
     * Android 14+: each TV found is watched as well as resolved once, so a TV that comes back on another port or
     * address (restarted, its port picked anew) is told by Android's mDNS as it changes, not left at the port an earlier
     * resolve gave (main thread only).
     */
    private final Map<String, Object> watching = new HashMap<>();
    private boolean resolving;
    private volatile boolean stopped;
    private DatagramSocket ssdp;
    /** A refresh asked for: the SSDP loop searches again at once and describes every renderer anew. */
    private volatile boolean searchAgain;
    /** A browse could not start, or SSDP's socket failed: a refresh's look is not whole. */
    private volatile boolean browseFailed, ssdpFailed;
    /** How long a refresh's look lasts: two M-SEARCHes 1.5 s apart and the answers (MX 2), mDNS's at once. */
    static final long LOOK_MS = 5000;

    private OtherDiscovery(Context context) {
        this.context = context.getApplicationContext();
        nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
    }

    /** One look shared by the screens that show TVs: the first starts it, the last to let go stops it. */
    /** Connections to TVs without Luch put on the Wi‑Fi past a VPN, as Luch's are (LanRoute). */
    static void lan(Context context) {
        Context app = context.getApplicationContext();
        OtherTvs.lan = new OtherTvs.DatagramLan() {
            @Override
            public void bind(java.net.Socket s, InetAddress to) {
                LanRoute.bind(app, s, to);
            }

            @Override
            public void bind(DatagramSocket s, InetAddress to) {
                LanRoute.bind(app, s, to);
            }

            @Override
            public java.net.URLConnection open(java.net.URL url) throws IOException {
                android.net.Network n = LanRoute.lanFor(app, InetAddress.getByName(url.getHost()));
                return n == null ? url.openConnection() : n.openConnection(url);
            }
        };
    }

    static synchronized void hold(Context context) {
        lan(context);
        if (holders++ > 0) return;
        OtherTvs.changed = Luch::notifyListeners;
        shared = new OtherDiscovery(context.getApplicationContext());
        shared.start();
    }

    static synchronized void release() {
        if (holders == 0 || --holders > 0) return;
        shared.stop();
        shared = null;
    }

    private void start() {
        OtherTvs.direct(WfdScout.peers());   // the last Wi-Fi Direct search's screens, forgotten when the look stopped
        for (String type : TYPES) {
            NsdManager.DiscoveryListener l = listener(type);
            try {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l);
                browsing.add(l);
            } catch (RuntimeException e) {
                Log.w(LuchService.TAG, "other TVs: cannot browse " + type + ": " + e);
            }
        }
        startSearch();
        Thread asks = new Thread(this::answersLoop, "luch-other-answers");
        asks.setDaemon(true);
        asks.start();
    }

    /**
     * Every {@link #SEARCH_EVERY_MS} the TVs found by mDNS are asked on their port (OtherTvs.answersRound): Android
     * tells a service lost only on a goodbye, so a Google Cast or AirPlay TV unplugged stayed listed; one silent twice
     * in a row leaves, as a DLNA renderer silent for two searches does.
     */
    private void answersLoop() {
        while (!stopped) {
            try {
                Thread.sleep(SEARCH_EVERY_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (!stopped) OtherTvs.answersRound("mdns:", OtherTvs.TCP_ANSWERS);
        }
    }

    /** The SSDP loop: once at the start, again by a refresh if it ended (its socket failed: no network then). */
    private Thread ssdpThread;

    private synchronized void startSearch() {
        if (stopped || (ssdpThread != null && ssdpThread.isAlive())) return;
        ssdpFailed = false;
        ssdpThread = new Thread(this::searchLoop, "luch-ssdp");
        ssdpThread.setDaemon(true);
        ssdpThread.start();
    }

    /**
     * A refresh's look for TVs without Luch (source "others": OtherTvs' "mdns" and "ssdp"): browses of its own for
     * {@link #LOOK_MS} beside the screen's (each service found again counts as heard), and SSDP searched again at
     * once. Only while a screen holds the look (the TVs page does).
     */
    static Refresh.Scan scan() {
        return new Refresh.Scan() {
            private OtherDiscovery d;
            private final List<NsdManager.DiscoveryListener> extra = new ArrayList<>();
            private Runnable later;

            @Override
            public String source() {
                return "others";
            }

            @Override
            public Refresh.Start start(Refresh.Done done) {
                synchronized (OtherDiscovery.class) {
                    d = shared;
                }
                if (d == null) return Refresh.Start.UNSUPPORTED;
                d.browseFailed = false;
                for (String type : TYPES) {
                    NsdManager.DiscoveryListener l = d.listener(type);
                    try {
                        d.nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l);
                        extra.add(l);
                    } catch (RuntimeException e) {
                        d.browseFailed = true;
                    }
                }
                d.ssdpFailed = false;
                d.searchAgain = true;
                d.startSearch();
                later = () -> {
                    end();
                    done.done(!d.stopped && !d.browseFailed && !d.ssdpFailed);
                };
                d.main.postDelayed(later, LOOK_MS);
                return Refresh.Start.OK;
            }

            @Override
            public void cancel() {
                if (d == null) return;
                d.main.removeCallbacks(later);
                if (Looper.myLooper() == Looper.getMainLooper()) end();
                else d.main.post(this::end);
            }

            private void end() {
                for (NsdManager.DiscoveryListener l : extra) {
                    try {
                        d.nsd.stopServiceDiscovery(l);
                    } catch (RuntimeException ignored) {
                        // not started
                    }
                }
                extra.clear();
            }
        };
    }

    private void stop() {
        stopped = true;
        main.post(() -> {
            for (String k : new ArrayList<>(watching.keySet())) unwatch(k);
        });
        for (NsdManager.DiscoveryListener l : browsing) {
            try {
                nsd.stopServiceDiscovery(l);
            } catch (RuntimeException ignored) {
                // not started
            }
        }
        DatagramSocket s = ssdp;
        if (s != null) s.close();
        synchronized (this) {   // a description still on its way adds nothing after this
            OtherTvs.goneAll("");
        }
    }

    // ---- mDNS ----

    private NsdManager.DiscoveryListener listener(String type) {
        return new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String t) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo s) {
                OtherTvs.seen(key(type, s.getServiceName()));
                main.post(() -> {
                    toResolve.add(s);
                    resolveNext();
                    watch(key(type, s.getServiceName()), s);
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo s) {
                OtherTvs.gone(key(type, s.getServiceName()));
                main.post(() -> unwatch(key(type, s.getServiceName())));
            }

            @Override
            public void onDiscoveryStopped(String t) {
            }

            @Override
            public void onStartDiscoveryFailed(String t, int error) {
                browseFailed = true;
                Log.w(LuchService.TAG, "other TVs: browse " + t + " failed " + error);
            }

            @Override
            public void onStopDiscoveryFailed(String t, int error) {
            }
        };
    }

    /** Android 14+: Android's mDNS tells each change of the TV's port, address or TXT; found again with it. */
    @android.annotation.SuppressLint("NewApi")
    private void watch(String key, NsdServiceInfo s) {
        if (android.os.Build.VERSION.SDK_INT < 34 || stopped || watching.containsKey(key)) return;
        NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
            @Override
            public void onServiceInfoCallbackRegistrationFailed(int error) {
                main.post(() -> watching.remove(key));
            }

            @Override
            public void onServiceUpdated(NsdServiceInfo info) {
                main.post(() -> {
                    if (!stopped && watching.containsKey(key) && !info.getHostAddresses().isEmpty()) found(info);
                });
            }

            @Override
            public void onServiceLost() {
                // the browse says it is gone (onServiceLost there)
            }

            @Override
            public void onServiceInfoCallbackUnregistered() {
            }
        };
        try {
            nsd.registerServiceInfoCallback(s, Runnable::run, cb);
            watching.put(key, cb);
        } catch (RuntimeException e) {
            Log.i(LuchService.TAG, "other TVs: cannot watch " + key + ": " + e);
        }
    }

    @android.annotation.SuppressLint("NewApi")
    private void unwatch(String key) {
        Object cb = watching.remove(key);
        if (cb == null || android.os.Build.VERSION.SDK_INT < 34) return;
        try {
            nsd.unregisterServiceInfoCallback((NsdManager.ServiceInfoCallback) cb);
        } catch (RuntimeException ignored) {
            // already let go
        }
    }

    private static String key(String type, String name) {
        return "mdns:" + type + ":" + name;
    }

    @SuppressWarnings("deprecation")   // resolveService: its replacement needs API 34
    private void resolveNext() {
        if (resolving || stopped || toResolve.isEmpty()) return;
        resolving = true;
        nsd.resolveService(toResolve.poll(), new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo s, int error) {
                // Before Android 14 one resolve runs at a time for the whole app: Luch's look and the other TVs'
                // one (OtherDiscovery, ReceiverBrowse) take turns, so a busy answer is a try again, not a loss.
                if (error == NsdManager.FAILURE_ALREADY_ACTIVE) {
                    main.postDelayed(() -> {
                        resolving = false;
                        toResolve.addFirst(s);
                        resolveNext();
                    }, 250);
                    return;
                }
                main.post(() -> {
                    resolving = false;
                    resolveNext();
                });
            }

            @Override
            public void onServiceResolved(NsdServiceInfo s) {
                main.post(() -> {
                    resolving = false;
                    if (!stopped && s.getHost() != null) found(s);
                    resolveNext();
                });
            }
        });
    }

    private void found(NsdServiceInfo s) {
        Map<String, String> txt = new HashMap<>();
        Map<String, byte[]> attrs = s.getAttributes();
        if (attrs != null) {
            for (Map.Entry<String, byte[]> e : attrs.entrySet()) {
                if (e.getValue() != null) txt.put(e.getKey(), new String(e.getValue(), StandardCharsets.UTF_8));
            }
        }
        String type = s.getServiceType() == null ? "" : s.getServiceType();
        // as Luch's receivers are picked (IPv4 first, PROTOCOL.md 2), so one TV with both is one TV in the list
        String host = Compat.nsdHost(context, s);
        if (host.isEmpty()) return;
        if (type.contains("_raop")) {
            OtherTvs.raop(s.getServiceName(), host, s.getPort());
            return;
        }
        String base = type.contains("googlecast") ? TYPE_CAST : type.contains("_display") ? TYPE_MICE : TYPE_AIRPLAY;
        OtherTv t = TYPE_CAST.equals(base) ? OtherTv.cast(txt, s.getServiceName(), host, s.getPort())
                : TYPE_MICE.equals(base) ? OtherTv.mice(txt, s.getServiceName(), host, s.getPort())
                : OtherTv.airplay(txt, s.getServiceName(), host, s.getPort());
        if (t != null) OtherTvs.found(key(base, s.getServiceName()), t);
    }

    // ---- SSDP ----

    /** M-SEARCH now and every 30 s, reading the answers between; each renderer described once. */
    private void searchLoop() {
        Set<String> described = java.util.Collections.synchronizedSet(new HashSet<>());
        byte[] ask = Dlna.mSearch(2).getBytes(StandardCharsets.US_ASCII);
        try (DatagramSocket s = new DatagramSocket()) {
            ssdp = s;
            s.setSoTimeout(1000);
            InetAddress group = InetAddress.getByName(Dlna.SSDP_HOST);
            long next = 0;
            int sent = 0;
            byte[] buf = new byte[4096];
            // a renderer answers every search while it is on; one silent for two searches went (no byebye is heard:
            // the phone does not join the group, it only asks)
            Map<String, Long> heard = new HashMap<>();
            while (!stopped) {
                long now = System.currentTimeMillis();
                if (searchAgain) {
                    searchAgain = false;
                    next = now;
                    sent = 0;
                    described.clear();   // a renderer renamed since is described anew
                }
                if (now >= next && sent >= 2) {
                    for (java.util.Iterator<Map.Entry<String, Long>> i = heard.entrySet().iterator(); i.hasNext(); ) {
                        Map.Entry<String, Long> e = i.next();
                        if (now - e.getValue() > 2 * SEARCH_EVERY_MS + 5000) {
                            i.remove();
                            described.remove(e.getKey());
                            OtherTvs.gone("ssdp:" + e.getKey().split("::")[0]);
                        }
                    }
                }
                if (now >= next) {
                    try {
                        s.send(new DatagramPacket(ask, ask.length, group, Dlna.SSDP_PORT));
                    } catch (IOException unreachable) {
                        // Wi-Fi off or changing: this search is not whole, the loop goes on for the next
                        ssdpFailed = true;
                    }
                    // twice at first: one packet of UDP multicast is often lost on Wi-Fi
                    next = now + (++sent < 2 ? 1500 : SEARCH_EVERY_MS);
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (SocketTimeoutException quiet) {
                    continue;
                }
                Map<String, String> h = Dlna.parse(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8));
                String location = h == null ? null : h.get("location");
                String usn = h == null ? null : h.get("usn");
                if (location == null || usn == null) continue;
                heard.put(usn, now);
                String key = "ssdp:" + usn.split("::")[0];
                OtherTvs.seen(key);
                if (!described.add(usn)) continue;
                Thread d = new Thread(() -> describe(key, location, described, usn), "luch-ssdp-describe");
                d.setDaemon(true);
                d.start();
            }
        } catch (IOException e) {
            ssdpFailed = true;
            if (!stopped) Log.w(LuchService.TAG, "other TVs: SSDP: " + e);
        }
    }

    private void describe(String key, String location, Set<String> described, String usn) {
        try {
            OtherTv t = Dlna.describe(location, 3000);
            synchronized (this) {
                if (t != null && !stopped) OtherTvs.found(key, t);
            }
        } catch (IOException e) {
            described.remove(usn);   // asked again on the next answer
        }
    }
}
