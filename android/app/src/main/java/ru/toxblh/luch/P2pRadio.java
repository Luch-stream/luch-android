// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.ScanResult;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Looper;

import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * MiracastDirect's radio on a phone: WifiP2pManager, every call made to block (from the session's thread, never the
 * main one). What the platform refuses comes back as a DirectWays code. Not verifiable without a TV: the JVM tests
 * fake this class (MiracastDirectTest).
 */
final class P2pRadio implements MiracastDirect.Radio {
    /** The vendor-specific element id. */
    private static final int VENDOR_ELEMENT = 221;
    private static final String TAG = LuchService.TAG;
    private final Context app;
    private final String tvAddress;
    private final WifiP2pManager p2p;
    private WifiP2pManager.Channel channel;
    private volatile boolean up;
    private volatile InetAddress local, peer;
    private boolean vendorSet;
    private BroadcastReceiver receiver;

    /** {@code tvAddress}: the TV's Wi-Fi Direct device address, as the search found it (WfdScout). */
    P2pRadio(Context context, String tvAddress) {
        app = context.getApplicationContext();
        this.tvAddress = tvAddress;
        p2p = (WifiP2pManager) app.getSystemService(Context.WIFI_P2P_SERVICE);
    }

    @Override
    public String unavailable() {
        if (p2p == null) return "unsupported";
        if (DirectGroup.up()) return "busy";   // our own group for a Luch sender holds the radio
        if (!WfdScout.granted(app)) return "no_permission";
        String why = DirectGroup.unavailable(app);
        if (why != null && Build.VERSION.SDK_INT >= Direct.MIN_SDK) return why;
        channel = p2p.initialize(app, Looper.getMainLooper(), () -> up = false);
        if (channel == null) return "unsupported";
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                WifiP2pInfo info = i.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO);
                if (info != null && !info.groupFormed) up = false;
            }
        };
        IntentFilter f = new IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        else app.registerReceiver(receiver, f);
        return null;
    }

    @Override
    public int sdk() {
        return Build.VERSION.SDK_INT;
    }

    /** The outcome of one ActionListener call, waited for. */
    private static final class Wait implements WifiP2pManager.ActionListener {
        final CountDownLatch done = new CountDownLatch(1);
        volatile String out = DirectWays.TIMEOUT;

        @Override
        public void onSuccess() {
            out = DirectWays.OK;
            done.countDown();
        }

        @Override
        public void onFailure(int reason) {
            out = DirectWays.reason(reason);
            done.countDown();
        }

        String await(long ms) {
            try {
                done.await(ms, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return out;
        }
    }

    @SuppressLint("MissingPermission")   // unavailable() checked it
    @Override
    public boolean find(long ms) {
        Wait w = new Wait();
        try {
            p2p.discoverPeers(channel, w);
        } catch (RuntimeException e) {
            return false;
        }
        if (!DirectWays.OK.equals(w.await(3000))) return false;
        long until = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < until) {
            if (device() != null) return true;
            sleep(500);
        }
        return false;
    }

    @SuppressLint("MissingPermission")
    private WifiP2pDevice device() {
        final WifiP2pDevice[] found = {null};
        CountDownLatch l = new CountDownLatch(1);
        try {
            p2p.requestPeers(channel, list -> {
                for (WifiP2pDevice d : list.getDeviceList()) {
                    if (d.deviceAddress != null && d.deviceAddress.equalsIgnoreCase(tvAddress)) found[0] = d;
                }
                l.countDown();
            });
            l.await(2, TimeUnit.SECONDS);
        } catch (RuntimeException | InterruptedException e) {
            return null;
        }
        return found[0];
    }

    @Override
    public boolean tvOwnsAGroup() {
        WifiP2pDevice d = device();
        return d != null && d.isGroupOwner();
    }

    @Override
    public String announce(String way, byte[] ie) {
        try {
            if (DirectWays.VENDOR_IE.equals(way)) return vendor(ie);
            if (DirectWays.WFD_INFO.equals(way)) return wfdInfo();
            return DirectWays.UNSUPPORTED;
        } catch (Throwable t) {
            return DirectWays.outcome(t);
        }
    }

    /** setVendorElements with the IE's body (OUI on): needs OVERRIDE_WIFI_CONFIG, which an app is not given. */
    @TargetApi(33)
    @SuppressLint("MissingPermission")
    private String vendor(byte[] ie) {
        if (Build.VERSION.SDK_INT < 33) return DirectWays.UNSUPPORTED;
        List<ScanResult.InformationElement> list = Collections.singletonList(
                new ScanResult.InformationElement(VENDOR_ELEMENT, 0, Arrays.copyOfRange(ie, 2, ie.length)));
        Wait w = new Wait();
        p2p.setVendorElements(channel, list, w);
        String out = w.await(3000);
        vendorSet = DirectWays.OK.equals(out);
        return out;
    }

    /**
     * setWfdInfo by reflection, as Android's own Miracast source sets it (source, session available, 7236, 200 Mbps):
     * a system API behind CONFIGURE_WIFI_DISPLAY; hidden from apps on Android 9+.
     */
    private String wfdInfo() throws Exception {
        Class<?> c = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo");
        Object info = c.getConstructor().newInstance();
        c.getMethod("setEnabled", boolean.class).invoke(info, true);
        c.getMethod("setDeviceType", int.class).invoke(info, 0);   // WFD_SOURCE
        c.getMethod("setSessionAvailable", boolean.class).invoke(info, true);
        c.getMethod("setControlPort", int.class).invoke(info, WfdSession.RTSP_PORT);
        c.getMethod("setMaxThroughput", int.class).invoke(info, DirectWays.MAX_MBPS);
        Method set = WifiP2pManager.class.getMethod("setWfdInfo", WifiP2pManager.Channel.class, c,
                WifiP2pManager.ActionListener.class);
        Wait w = new Wait();
        set.invoke(p2p, channel, info, w);
        return w.await(3000);
    }

    @SuppressLint("MissingPermission")
    @Override
    public String group(DirectWays.Group how, long waitMs) {
        WifiP2pConfig config = new WifiP2pConfig();
        config.deviceAddress = tvAddress;
        config.wps.setup = WpsInfo.PBC;
        config.groupOwnerIntent = how.intent;
        Wait w = new Wait();
        try {
            p2p.connect(channel, config, w);
        } catch (RuntimeException e) {
            return DirectWays.outcome(e);
        }
        String asked = w.await(5000);
        if (!DirectWays.OK.equals(asked)) return asked;
        long until = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < until) {
            WifiP2pInfo info = info();
            if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
                if (info.isGroupOwner) {
                    local = info.groupOwnerAddress;
                    peer = null;
                } else {
                    peer = info.groupOwnerAddress;
                    local = ourAddress(peer);
                }
                up = true;
                return DirectWays.OK;
            }
            sleep(500);
        }
        try {
            p2p.cancelConnect(channel, new Wait());
        } catch (RuntimeException ignored) {
            // gone
        }
        return DirectWays.TIMEOUT;
    }

    private WifiP2pInfo info() {
        final WifiP2pInfo[] got = {null};
        CountDownLatch l = new CountDownLatch(1);
        try {
            p2p.requestConnectionInfo(channel, i -> {
                got[0] = i;
                l.countDown();
            });
            l.await(2, TimeUnit.SECONDS);
        } catch (RuntimeException | InterruptedException e) {
            return null;
        }
        return got[0];
    }

    /** Our IPv4 address on the group's /24 (the p2p interface), once the TV's DHCP gave it; null meanwhile. */
    private static InetAddress ourAddress(InetAddress go) {
        for (int i = 0; i < 20; i++) {
            try {
                for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    for (InetAddress a : Collections.list(n.getInetAddresses())) {
                        if (a instanceof Inet4Address && DirectWays.sameGroup(a.getAddress(), go.getAddress())) return a;
                    }
                }
            } catch (Exception ignored) {
                // asked again
            }
            sleep(500);
        }
        return null;
    }

    @Override
    public InetAddress local() {
        return local;
    }

    @Override
    public InetAddress peer() {
        return peer;
    }

    @Override
    public boolean up() {
        return up;
    }

    @SuppressLint("MissingPermission")
    @Override
    public void remove() {
        up = false;
        if (channel == null) return;
        try {
            p2p.removeGroup(channel, new Wait());
            if (vendorSet && Build.VERSION.SDK_INT >= 33) p2p.setVendorElements(channel, new ArrayList<>(), new Wait());
        } catch (RuntimeException e) {
            Log.w(TAG, "miracast: Wi-Fi Direct not all undone (" + e.getClass().getSimpleName() + ")");
        }
        if (receiver != null) {
            try {
                app.unregisterReceiver(receiver);
            } catch (RuntimeException ignored) {
                // not registered
            }
            receiver = null;
        }
        if (Build.VERSION.SDK_INT >= 27) channel.close();
        channel = null;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
