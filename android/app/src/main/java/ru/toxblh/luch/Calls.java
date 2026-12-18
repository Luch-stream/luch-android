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
    private static ShizukuShell shell;
    private static ShellSteps steps;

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
            ShizukuShell sh = new ShizukuShell(c);
            ShellSteps st = new ShellSteps(sh, consent.voice(), consent.shellPassed());
            sh.steps = st;
            shell = sh;
            steps = st;
            CallsHub made = new CallsHub(consent, () -> fingerprints(c), new TelecomActions(c), watch,
                    new CallsHub.Voices() {
                        @Override
                        public String unavailable() {
                            // Only after the shell's test passed on this firmware, and while the shell is there.
                            if (consent.voice() && consent.shellPassed() && sh.granted()) {
                                sh.warm();   // there by the time a call's voice is asked for
                                return null;
                            }
                            return Build.VERSION.SDK_INT < ShellSteps.MIN_SDK
                                    ? "A call's voice through Luch needs Android 13 or newer on the phone."
                                    : "A call's voice through Luch needs shell access on the phone (Shizuku), "
                                    + "which is not set up.";
                        }

                        @Override
                        public CallVoice.Port open(int rate, int frameMs) throws java.io.IOException {
                            return sh.open(rate, frameMs);
                        }
                    }, line -> Log.i(LuchService.TAG, line));
            watch.hub = made;
            made.wire((fp, name, want, answer) -> ask(c, made, fp, name, want, answer), (fp, mode) -> tell(c, fp, mode),
                    new CallsBt(new BtRadio(c), () -> android.os.SystemClock.elapsedRealtime()),
                    () -> android.os.SystemClock.elapsedRealtime());
            PhoneBook book = new PhoneBook(c);
            made.book(book);
            book.watch(() -> {
                made.bookChanged();
                MAIN.postDelayed(made::bookDue, CallsHub.BOOK_EVERY_MS + 1000);
            });
            hub = made;
            return made;
        }
    }

    static final long ASK_MS = 60_000;
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * A computer asks for more of the calls than it has: the card of 3a's prompts, with Allow and Deny, for a minute.
     * Allowed without the permissions the setting needs, the settings page opens to ask for them.
     */
    private static void ask(Context c, CallsHub h, String fp, String name, String want, CallsHub.Answer answer) {
        String who = name == null || name.trim().isEmpty() ? c.getString(R.string.calls_a_computer) : name.trim();
        String question = c.getString(CallsConsent.VOICE.equals(want) ? R.string.calls_ask_voice
                : R.string.calls_ask_notify, who);
        PairPrompt[] card = {null};
        Runnable[] timeout = {null};
        PairPrompt.Answer a = new PairPrompt.Answer() {
            private void end(Runnable then) {
                MAIN.removeCallbacks(timeout[0]);
                ControlServer.gate(c).promptEnded();
                PairPrompt p = card[0];
                if (p != null) p.dismiss();
                then.run();
            }

            @Override
            public void allow() {
                end(() -> {
                    if (!granted(c, PHONE_STATE) || (CallsConsent.VOICE.equals(want) && !BtRadio.permitted(c))) {
                        CallsActivity.open(c, fp, want);
                    }
                    answer.allow();
                });
            }

            @Override
            public void deny() {
                end(() -> answer.deny("denied"));
            }

            @Override
            public void close() {
                end(() -> answer.deny("dismissed"));
            }
        };
        timeout[0] = () -> {
            ControlServer.gate(c).promptEnded();
            PairPrompt p = card[0];
            if (p != null) p.dismiss();
            answer.deny("timeout");
        };
        card[0] = PairPrompt.ask(c, who, question, a);
        MAIN.postDelayed(timeout[0], ASK_MS);
    }

    /**
     * The setting changed on the phone and no calls connection of that computer is up: one line on its ask port
     * (PROTOCOL.md 4n's channel, as {@link ReportTell}), when it is nearby and has one. It connects then.
     */
    private static void tell(Context c, String fp, String mode) {
        List<Gate.Sender> paired = ControlServer.gate(c).paired();
        String id = null;
        for (Gate.Sender s : paired) if (s.fp.equals(fp)) id = s.id;
        if (id == null) return;
        for (Luch.Peer p : Luch.nearby()) {
            if (p.askPort <= 0 || !id.equals(p.id)) continue;
            String peer = id;
            new Thread(() -> {
                try {
                    Identity me = Identity.load(c, Identity.ALIAS);
                    java.net.Socket raw = new java.net.Socket();
                    java.net.InetSocketAddress at = Address.socketAddress(p.address, p.askPort);
                    LanRoute.bind(c, raw, at.getAddress());
                    boolean told = ReportTell.tell(raw, at, Identity.keyManager(me.key, me.cert),
                            ScreenAsk.pinsOf(paired, peer),
                            CallsWire.setupTold(Luch.id(c), ScreenAsk.name(Luch.name(c), Luch.model()), mode));
                    Log.i(LuchService.TAG, "calls: the computer was " + (told ? "told" : "not reached")
                            + " on its ask port");
                } catch (java.io.IOException | java.security.GeneralSecurityException | RuntimeException e) {
                    Log.w(LuchService.TAG, "calls: telling the computer failed: " + CallRedact.failure(e));
                }
            }, "luch-calls-tell").start();
            return;
        }
    }

    /** While a Bluetooth pairing waits for something, the hub is told the time once a second. */
    static void ticking(CallsHub h) {
        MAIN.removeCallbacksAndMessages(TICK);
        MAIN.postAtTime(new Runnable() {
            @Override
            public void run() {
                h.tick();
                if (h.btBusy()) MAIN.postAtTime(this, TICK, android.os.SystemClock.uptimeMillis() + 1000);
            }
        }, TICK, android.os.SystemClock.uptimeMillis() + 1000);
    }

    private static final Object TICK = new Object();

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

    /** The experimental voice's setup, and its shell; null on a device without phone calls. */
    static ShellSteps steps(Context c) {
        return hub(c) == null ? null : steps;
    }

    static ShizukuShell shell(Context c) {
        return hub(c) == null ? null : shell;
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
