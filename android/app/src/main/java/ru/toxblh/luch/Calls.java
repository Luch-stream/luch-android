// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Phone calls on a computer (PROTOCOL.md 4r, docs/calls.md): the one {@link CallsHub} of this phone over Android's
 * telephony ({@link CallsWatch}, {@link TelecomActions}), the pairings ({@link Gate}) and the switches kept in the
 * app's preferences. Only on a device that makes phone calls ({@link #supported}); elsewhere there is no hub, no
 * settings row and nothing about calls in any welcome.
 */
final class Calls {
    static final String PHONE_STATE = "android.permission.READ_PHONE_STATE",
            CALL_LOG = "android.permission.READ_CALL_LOG", CONTACTS = "android.permission.READ_CONTACTS";
    private static volatile CallsHub hub;
    private static CallsWatch watch;

    private Calls() {
    }

    /** A phone with a modem; not a TV, a tablet without one or a box. */
    static boolean supported(Context c) {
        return c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY) && !DeviceClass.tv(c);
    }

    /** Whether this build may ask for the call log at all: Google Play's build does not declare it (docs/calls.md). */
    static boolean callLogInBuild(Context c) {
        try {
            String[] asked = c.getPackageManager().getPackageInfo(c.getPackageName(),
                    PackageManager.GET_PERMISSIONS).requestedPermissions;
            return asked != null && java.util.Arrays.asList(asked).contains(CALL_LOG);
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static boolean granted(Context c, String permission) {
        return Build.VERSION.SDK_INT < 23 || c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** The hub, or null on a device without phone calls. */
    static CallsHub hub(Context context) {
        CallsHub h = hub;
        if (h != null) return h;
        synchronized (Calls.class) {
            if (hub != null) return hub;
            Context c = context.getApplicationContext();
            if (!supported(c)) return null;
            SharedPreferences prefs = c.getSharedPreferences("luch_calls", Context.MODE_PRIVATE);
            CallsConsent consent = new CallsConsent(new Gate.Store() {
                @Override
                public String load() {
                    return prefs.getString("consent", "");
                }

                @Override
                public void save(String json) {
                    prefs.edit().putString("consent", json).apply();
                }
            });
            watch = new CallsWatch(c);
            CallsHub made = new CallsHub(consent, () -> fingerprints(c), new TelecomActions(c), watch,
                    new CallsHub.Voices() {
                        @Override
                        public String unavailable() {
                            return ShellAccess.unavailable(c);
                        }

                        @Override
                        public CallVoice.Port open(int rate, int frameMs) throws java.io.IOException {
                            throw new java.io.IOException("no shell access");
                        }
                    }, line -> Log.i(LuchService.TAG, line));
            watch.hub = made;
            hub = made;
            return made;
        }
    }

    private static Collection<String> fingerprints(Context c) {
        List<String> out = new ArrayList<>();
        for (Gate.Sender s : ControlServer.gate(c).paired()) out.add(s.fp);
        return out;
    }

    /**
     * The receiver started, a switch was turned or a permission was answered: the telephony is watched when calls
     * are on for a computer, with whatever may be read now, and let be when for none.
     */
    static void refresh(Context context) {
        CallsHub h = hub(context);
        if (h == null) return;
        h.btName(btName(context));
        h.refresh();
        watch.again();
    }

    /** The receiver stopped: nobody can hear of calls. */
    static void stop() {
        if (watch != null) watch.watching(false);
        hub = null;
        watch = null;
    }

    /** This phone's Bluetooth name, when the app may read it (Nearby devices on Android 12+), else null. */
    @android.annotation.SuppressLint("MissingPermission")   // checked just below, and a refusal is caught
    private static String btName(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 31 && !granted(c, "android.permission.BLUETOOTH_CONNECT")) return null;
            android.bluetooth.BluetoothManager m = Compat.service(c, android.bluetooth.BluetoothManager.class);
            android.bluetooth.BluetoothAdapter a = m == null ? null : m.getAdapter();
            String name = a == null ? null : a.getName();
            return name == null || name.trim().isEmpty() ? null : name.trim();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
