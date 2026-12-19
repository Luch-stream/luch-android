// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * The developer's entry to the new screen ways before ScreenCapture drives them (debug builds only): it looks for
 * MS-MICE sinks ({@code _display._tcp}) for a few seconds, adds the DLNA renderers and Miracast peers already found,
 * and shows the chosen one {@link TestPicture} for 30 s. The outcome is a line of codes.
 */
final class OtherScreenDev {
    static final String MICE_TYPE = "_display._tcp";
    private static final long LOOK_MS = 4000;
    private static final int SECONDS = 30;

    private static final class Target {
        final String label;
        final Make make;

        Target(String label, Make make) {
            this.label = label;
            this.make = make;
        }
    }

    private interface Make {
        ScreenSink sink();
    }

    private OtherScreenDev() {
    }

    static void start(Activity a, Done done) {
        Context app = a.getApplicationContext();
        List<Target> targets = new ArrayList<>();
        for (OtherTv t : OtherTvs.found()) {
            if (!OtherTv.DLNA.equals(t.way)) continue;
            targets.add(new Target("DLNA: " + t.name, () -> {
                try {
                    return new DlnaScreen(InetAddress.getByName(t.address), DlnaScreen.control(t), Build.MODEL, AacEncoder::make);
                } catch (java.net.UnknownHostException e) {
                    return null;
                }
            }));
        }
        for (Wfd.Peer p : WfdScout.peers()) {
            if (p.listing() == Wfd.Listing.NO) continue;
            targets.add(new Target("Miracast: " + p.name,
                    () -> new MiracastDirect(new P2pRadio(app, p.address), p.name, new WfdSession.Wish())));
        }
        NsdManager nsd = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
        Handler main = new Handler(Looper.getMainLooper());
        List<Target> mice = new ArrayList<>();
        NsdManager.DiscoveryListener l = new NsdManager.DiscoveryListener() {
            @Override
            public void onServiceFound(NsdServiceInfo s) {
                nsd.resolveService(s, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo s, int code) {
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo s) {
                        InetSocketAddress at = new InetSocketAddress(s.getHost(), s.getPort());
                        String name = s.getServiceName();
                        synchronized (mice) {
                            mice.add(new Target("Miracast over the network: " + name,
                                    () -> new MiracastMice(at, name, Build.MODEL, new WfdSession.Wish())));
                        }
                    }
                });
            }

            @Override public void onServiceLost(NsdServiceInfo s) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onStartDiscoveryFailed(String t, int code) { }
            @Override public void onStopDiscoveryFailed(String t, int code) { }
        };
        boolean looking = nsd != null;
        if (looking) {
            try {
                nsd.discoverServices(MICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l);
            } catch (RuntimeException e) {
                looking = false;
            }
        }
        boolean stop = looking;
        main.postDelayed(() -> {
            if (stop) {
                try {
                    nsd.stopServiceDiscovery(l);
                } catch (RuntimeException ignored) {
                    // stopped
                }
            }
            synchronized (mice) {
                targets.addAll(mice);
            }
            if (a.isFinishing()) return;
            if (targets.isEmpty()) {
                done.done("no DLNA, Miracast or Miracast-over-the-network TV found");
                return;
            }
            String[] items = new String[targets.size()];
            for (int i = 0; i < items.length; i++) items[i] = targets.get(i).label;
            new AlertDialog.Builder(a, Compat.alertTheme())
                    .setItems(items, (d, which) -> new Thread(() -> {
                        ScreenSink s = targets.get(which).make.sink();
                        if (s == null) {
                            done.done("no address");
                            return;
                        }
                        String out = TestPicture.run(s, SECONDS);
                        if (s instanceof MiracastDirect) out += " [" + ((MiracastDirect) s).report() + "]";
                        // the line on screen may name the TV; the log keeps to codes
                        Log.i(LuchService.TAG, "test picture: " + (out.startsWith("ok") ? "ok" : "not ok")
                                + (s instanceof MiracastDirect ? " " + ((MiracastDirect) s).report() : ""));
                        String shown = out;
                        main.post(() -> done.done(shown));
                    }, "luch-test-picture").start())
                    .show();
        }, LOOK_MS);
    }

    interface Done {
        void done(String outcome);
    }
}
