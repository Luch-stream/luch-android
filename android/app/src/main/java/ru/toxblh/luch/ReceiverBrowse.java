// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The receivers nearby while "Show on TV" is up on a phone whose own receiver is switched off: the always-on service,
 * which keeps that list otherwise, is not running then, and switching it on would announce the phone as a TV.
 */
final class ReceiverBrowse {
    private final Context context;
    private final NsdManager nsd;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private final List<String> found = new ArrayList<>();
    private final String ownId;
    private boolean resolving, stopped;
    private volatile boolean failed;
    private final NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
        @Override
        public void onDiscoveryStarted(String type) {
        }

        @Override
        public void onServiceFound(NsdServiceInfo s) {
            Luch.seenReceiver(s.getServiceName());
            main.post(() -> {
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
            failed = true;
            Log.w(LuchService.TAG, "share: browse failed " + error);
        }

        @Override
        public void onStopDiscoveryFailed(String type, int error) {
        }
    };

    private ReceiverBrowse(Context context) {
        this.context = context.getApplicationContext();
        nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        ownId = Luch.id(context);
    }

    private static ReceiverBrowse shared;
    private static int holders;

    /**
     * One look shared by the screens that need the list at once (the phone's home, the share screen over it): the
     * first starts it, the last to let go stops it, so one screen's {@code forget} does not empty another's list.
     */
    static synchronized void hold(Context context) {
        if (holders++ == 0) shared = start(context.getApplicationContext());
    }

    /** Lets go of {@link #hold}; the last one stops the look ({@code forget}: see {@link #stop}). */
    static synchronized void release(boolean forget) {
        if (holders == 0 || --holders > 0) return;
        shared.stop(forget);
        shared = null;
    }

    static ReceiverBrowse start(Context context) {
        ReceiverBrowse b = new ReceiverBrowse(context);
        b.nsd.discoverServices(Luch.TYPE_RECEIVER, NsdManager.PROTOCOL_DNS_SD, b.listener);
        return b;
    }

    /**
     * Stops looking. {@code forget}: what it found leaves the list, as nothing would say when it goes; kept while
     * the screen is about to be shown on one of them (SenderService finds its receiver there).
     */
    void stop(boolean forget) {
        stopped = true;
        try {
            nsd.stopServiceDiscovery(listener);
        } catch (RuntimeException ignored) {
            // not started
        }
        if (forget) for (String name : found) Luch.receiverGone(name);
    }

    /** How long a refresh's own look lasts: mDNS answers a new browse from its cache at once, the rest within it. */
    static final long LOOK_MS = 4000;

    /**
     * A refresh's look for Luch's receivers (source "luch"): a browse of its own for {@link #LOOK_MS}, whoever else is
     * browsing (the service, the home's), so every announcement is heard again. What it lists stays after it, kept
     * by the look the screen holds (forgotten with it).
     */
    static Refresh.Scan scan(Context context) {
        Context app = context.getApplicationContext();
        return new Refresh.Scan() {
            private ReceiverBrowse b;
            private Runnable later;

            @Override
            public String source() {
                return "luch";
            }

            @Override
            public Refresh.Start start(Refresh.Done done) {
                try {
                    b = ReceiverBrowse.start(app);
                } catch (RuntimeException e) {
                    Log.w(LuchService.TAG, "refresh: cannot browse (" + e + ")");
                    return Refresh.Start.UNSUPPORTED;
                }
                later = () -> {
                    end();
                    done.done(!b.failed);
                };
                b.main.postDelayed(later, LOOK_MS);
                return Refresh.Start.OK;
            }

            @Override
            public void cancel() {
                if (b == null) return;
                b.main.removeCallbacks(later);
                if (Looper.myLooper() == Looper.getMainLooper()) end();   // before the page lets its look go
                else b.main.post(this::end);
            }

            private void end() {
                b.stop(false);
                synchronized (ReceiverBrowse.class) {
                    if (shared != null) for (String n : b.found) if (!shared.found.contains(n)) shared.found.add(n);
                }
            }
        };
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
                    Map<String, byte[]> txt = s.getAttributes();
                    String id = text(txt, "id", s.getServiceName());
                    java.util.List<String> hosts = Compat.nsdHosts(context, s);   // none when only a VPN's: left out (PROTOCOL.md 2)
                    if (!stopped && !id.equals(ownId) && !hosts.isEmpty()) {
                        int tls;
                        try {
                            tls = Integer.parseInt(text(txt, "tls", "0").trim());
                        } catch (NumberFormatException e) {
                            tls = 0;
                        }
                        found.add(s.getServiceName());
                        Luch.receiver(s.getServiceName(), new Luch.Receiver(id, text(txt, "name", s.getServiceName()),
                                text(txt, "model", ""), hosts, s.getPort(), text(txt, "dec", ""), tls));
                    }
                    resolveNext();
                });
            }
        });
    }

    private static String text(Map<String, byte[]> txt, String key, String fallback) {
        byte[] b = txt == null ? null : txt.get(key);
        return b == null ? fallback : new String(b, StandardCharsets.UTF_8);
    }
}
