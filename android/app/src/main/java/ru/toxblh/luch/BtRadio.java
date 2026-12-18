// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;

/**
 * The phone's Bluetooth for {@link CallsBt} (PROTOCOL.md 4r, calls_bt), with the public API only: the bond is made
 * with {@code createBond}, the passkey is read from the system's pairing request, the hands-free link is seen
 * through the headset profile's proxy. The system's own pairing dialog still asks the phone's person: an app cannot
 * answer it ({@code setPairingConfirmation} needs BLUETOOTH_PRIVILEGED, docs/calls.md).
 */
@SuppressLint("MissingPermission")   // problem() says no_permission first, and every call catches a refusal
final class BtRadio implements CallsBt.Radio {
    static final String CONNECT = "android.permission.BLUETOOTH_CONNECT";
    private final Context context;
    private BroadcastReceiver receiver;
    private volatile BluetoothHeadset headset;
    private boolean asked;

    BtRadio(Context context) {
        this.context = context.getApplicationContext();
    }

    private BluetoothAdapter adapter() {
        BluetoothManager m = Compat.service(context, BluetoothManager.class);
        return m == null ? null : m.getAdapter();
    }

    /** Whether the app may use Bluetooth: asked for as Nearby devices on Android 12+, granted at install below. */
    static boolean permitted(Context c) {
        return Build.VERSION.SDK_INT < 31 || Calls.granted(c, CONNECT);
    }

    @Override
    public String problem() {
        if (!permitted(context)) return "no_permission";
        try {
            BluetoothAdapter a = adapter();
            if (a == null || !a.isEnabled()) return "no_bluetooth";
        } catch (RuntimeException e) {
            return "no_permission";
        }
        proxy();
        return null;
    }

    /** The headset profile's proxy takes a moment to come: asked for early, once. */
    private synchronized void proxy() {
        if (asked) return;
        try {
            BluetoothAdapter a = adapter();
            asked = a != null && a.getProfileProxy(context, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile p) {
                    headset = (BluetoothHeadset) p;
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    headset = null;
                    synchronized (BtRadio.this) {
                        asked = false;
                    }
                }
            }, BluetoothProfile.HEADSET);
        } catch (RuntimeException e) {
            asked = false;
        }
    }

    private BluetoothDevice device(String addr) {
        BluetoothAdapter a = adapter();
        return a == null ? null : a.getRemoteDevice(addr);
    }

    @Override
    public boolean bonded(String addr) {
        try {
            BluetoothDevice d = device(addr);
            return d != null && d.getBondState() == BluetoothDevice.BOND_BONDED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public synchronized boolean bond(String addr, CallsBt.Events events) {
        done();
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null || !addr.equalsIgnoreCase(d.getAddress())) return;
                if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(i.getAction())) {
                    int variant = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
                    int key = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, -1);
                    // Only a pairing that shows the same six digits on both ends has something to compare.
                    if (variant == BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION && key >= 0) {
                        events.passkey(key);
                    }
                } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(i.getAction())) {
                    int state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                    int was = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1);
                    if (state == BluetoothDevice.BOND_BONDED) events.bonded();
                    else if (state == BluetoothDevice.BOND_NONE && was == BluetoothDevice.BOND_BONDING) events.unbonded();
                }
            }
        };
        try {
            IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            f.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
            // The system's broadcasts: no other app's may come in.
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
            else context.registerReceiver(r, f);
            receiver = r;
            BluetoothDevice d = device(addr);
            if (d != null && d.createBond()) return true;
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "calls: the Bluetooth pairing did not start: " + CallRedact.failure(e));
        }
        done();
        return false;
    }

    @Override
    public boolean hfp(String addr) {
        try {
            BluetoothHeadset h = headset;
            BluetoothDevice d = device(addr);
            return h != null && d != null && h.getConnectionState(d) == BluetoothProfile.STATE_CONNECTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public synchronized void done() {
        BroadcastReceiver r = receiver;
        receiver = null;
        if (r == null) return;
        try {
            context.unregisterReceiver(r);
        } catch (RuntimeException gone) {
            // never registered after all
        }
    }
}
