// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The refresh's Wi-Fi Direct search (source "wfd"): Miracast sinks such as Samsung and LG TVs answer it even off the
 * phone's network. The phone cannot show anything on them (Android keeps Miracast to the system), so what it finds is
 * only named on the TVs page ({@link Wfd#unlisted}). Needs "Nearby Wi-Fi devices" on Android 13+, the location
 * permission (and location on) on 10 to 12, the coarse one on 6 to 9; Wi-Fi on.
 */
final class WfdScout {
    /** One search: a full scan of every channel takes wpa_supplicant some 8 s (luchd's first burst is 12). */
    static final long SEARCH_MS = 8000;

    /** The peers the last search found (the system's list as it last told it), for the TVs page. */
    private static volatile List<Wfd.Peer> peers = Collections.emptyList();

    private WfdScout() {
    }

    static List<Wfd.Peer> peers() {
        return peers;
    }

    /** The permission a search needs here, or null when none is asked for (granted at install). */
    static String permission() {
        if (Build.VERSION.SDK_INT >= 33) return "android.permission.NEARBY_WIFI_DEVICES";
        if (Build.VERSION.SDK_INT >= 29) return "android.permission.ACCESS_FINE_LOCATION";
        if (Build.VERSION.SDK_INT >= 23) return "android.permission.ACCESS_COARSE_LOCATION";
        return null;
    }

    private static boolean granted(Context c) {
        String p = permission();
        if (p == null || Build.VERSION.SDK_INT < 23) return true;
        if (c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) return true;
        // the fine one does for the coarse
        return "android.permission.ACCESS_COARSE_LOCATION".equals(p)
                && c.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") == PackageManager.PERMISSION_GRANTED;
    }

    /** Android 10 to 12 search only with location on (13+ with Nearby Wi-Fi devices does not need it). */
    private static boolean locationOff(Context c) {
        if (Build.VERSION.SDK_INT < 29 || Build.VERSION.SDK_INT >= 33) return false;
        android.location.LocationManager lm = (android.location.LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        return lm != null && !lm.isLocationEnabled();
    }

    static Refresh.Scan scan(Context context) {
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        return new Refresh.Scan() {
            private WifiP2pManager p2p;
            private WifiP2pManager.Channel channel;
            private BroadcastReceiver receiver;
            private Refresh.Done done;
            private boolean over;
            private final Runnable timeUp = () -> finish(true);

            @Override
            public String source() {
                return Refresh.WFD;
            }

            @Override
            public Refresh.Start start(Refresh.Done done) {
                Refresh.Start how = begin(done);
                if (how != Refresh.Start.OK) forget();
                return how;
            }

            /** Nothing searched: the last search's screens are not named as if they were still around. */
            private void forget() {
                if (peers.isEmpty()) return;
                peers = Collections.emptyList();
                Luch.notifyListeners();
            }

            @SuppressLint("MissingPermission")   // checked just before (granted)
            private Refresh.Start begin(Refresh.Done done) {
                if (!app.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
                    return Refresh.Start.UNSUPPORTED;
                }
                p2p = (WifiP2pManager) app.getSystemService(Context.WIFI_P2P_SERVICE);
                if (p2p == null) return Refresh.Start.UNSUPPORTED;
                WifiManager wifi = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
                if (wifi != null && !wifi.isWifiEnabled()) return Refresh.Start.WIFI_OFF;
                if (!granted(app)) return Refresh.Start.NO_PERMISSION;
                if (locationOff(app)) return Refresh.Start.LOCATION_OFF;
                channel = p2p.initialize(app, Looper.getMainLooper(), null);
                if (channel == null) return Refresh.Start.UNSUPPORTED;
                this.done = done;
                receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent i) {
                        if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(i.getAction())) {
                            WifiP2pDeviceList l = i.getParcelableExtra(WifiP2pManager.EXTRA_P2P_DEVICE_LIST);
                            if (l != null) take(l);
                            else ask();
                        } else if (WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION.equals(i.getAction())
                                && i.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, 0)
                                == WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED) {
                            finish(true);   // the system ended the search itself (it does after some 2 minutes, or busy)
                        }
                    }
                };
                IntentFilter f = new IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
                f.addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION);
                // the system's own broadcasts: they come to a receiver not exported to other apps too
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
                else app.registerReceiver(receiver, f);
                p2p.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                    @Override
                    public void onSuccess() {
                        Log.i(LuchService.TAG, "refresh: Wi-Fi Direct search started");
                    }

                    @Override
                    public void onFailure(int reason) {
                        // BUSY: the phone's own group or another app's search; ERROR: often location off or Wi-Fi off
                        Log.w(LuchService.TAG, "refresh: Wi-Fi Direct search failed " + reason);
                        finish(false);
                    }
                });
                main.postDelayed(timeUp, SEARCH_MS);
                return Refresh.Start.OK;
            }

            @SuppressLint("MissingPermission")
            private void ask() {
                if (over || channel == null) return;
                try {
                    p2p.requestPeers(channel, l -> {
                        if (l != null) take(l);
                    });
                } catch (SecurityException e) {
                    Log.w(LuchService.TAG, "refresh: peers refused (" + e + ")");
                }
            }

            private void take(WifiP2pDeviceList l) {
                List<Wfd.Peer> out = new ArrayList<>();
                for (WifiP2pDevice d : l.getDeviceList()) {
                    int role = Wfd.NO_IE;
                    if (Build.VERSION.SDK_INT >= 30 && d.getWfdInfo() != null && d.getWfdInfo().isEnabled()) {
                        role = d.getWfdInfo().getDeviceType();
                    }
                    out.add(new Wfd.Peer(d.deviceAddress, d.deviceName, role, Wfd.category(d.primaryDeviceType), ""));
                }
                List<Wfd.Peer> was = peers;
                peers = Collections.unmodifiableList(out);
                if (!Wfd.unlisted(was, Collections.emptyList()).equals(Wfd.unlisted(out, Collections.emptyList()))) {
                    Luch.notifyListeners();
                }
            }

            private void finish(boolean whole) {
                main.post(() -> {
                    if (over) return;
                    if (!whole) forget();
                    end();
                    done.done(whole);
                });
            }

            @Override
            public void cancel() {
                main.post(this::end);
            }

            @SuppressLint("MissingPermission")
            private void end() {
                if (over) return;
                over = true;
                main.removeCallbacks(timeUp);
                if (receiver != null) {
                    try {
                        app.unregisterReceiver(receiver);
                    } catch (IllegalArgumentException ignored) {
                        // not registered
                    }
                }
                if (channel != null) {
                    try {
                        p2p.stopPeerDiscovery(channel, null);
                    } catch (RuntimeException ignored) {
                        // gone
                    }
                    if (Build.VERSION.SDK_INT >= 27) channel.close();
                }
            }
        };
    }
}
