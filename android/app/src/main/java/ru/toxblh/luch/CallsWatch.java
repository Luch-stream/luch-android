// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract;
import android.telephony.PhoneStateListener;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;

import java.util.ArrayList;
import java.util.List;

/**
 * The phone's telephony for {@link CallsHub}, with public API only (PROTOCOL.md 4r): the call state
 * ({@code TelephonyCallback} from Android 12, {@code PhoneStateListener} before; READ_PHONE_STATE), on a phone with
 * several SIMs each one's, which names the line; the other side's number from the PHONE_STATE broadcast only where
 * READ_CALL_LOG is held (never in Google Play's build, which does not declare it: there {@link CallNotes} reads the
 * dialer's notification instead), its name from the contacts only with READ_CONTACTS; the microphone's mute.
 * Watches only while calls are on for some computer. Everything runs on the main thread.
 */
final class CallsWatch implements CallsHub.Watch {
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    volatile CallsHub hub;
    private boolean on;
    /** What is registered now: one per SIM watched, and the broadcasts. */
    private final List<Sim> sims = new ArrayList<>();
    private BroadcastReceiver receiver;
    /** The permissions held when the watching began: a change starts it again ({@link #again}). */
    private String with = "";
    /** Nothing was heard yet since the watching began: the first state is what was already so. */
    private boolean fresh;

    CallsWatch(Context context) {
        this.context = context;
    }

    @Override
    public void watching(boolean wanted) {
        main.post(() -> {
            on = wanted;
            stop();
            if (wanted) start();
        });
    }

    /** A permission may have been given or taken since: watch with what is held now. */
    void again() {
        main.post(() -> {
            if (on && !with.equals(held())) {
                stop();
                start();
            }
        });
    }

    private String held() {
        return (Calls.granted(context, Calls.PHONE_STATE) ? "s" : "") + (Calls.granted(context, Calls.CALL_LOG) ? "l" : "")
                + (Calls.granted(context, Calls.CONTACTS) ? "c" : "");
    }

    /** One SIM's (or the whole phone's) call state. */
    private final class Sim {
        final TelephonyManager tm;
        final String label;
        int state = TelephonyManager.CALL_STATE_IDLE;
        Object callback;
        PhoneStateListener listener;

        Sim(TelephonyManager tm, String label) {
            this.tm = tm;
            this.label = label;
        }

        void heard(int now) {
            state = now;
            told();
        }
    }

    /** TelephonyCallback exists from Android 12: in a class of its own, never loaded before. */
    @android.annotation.TargetApi(31)
    private static final class Since31 {
        static Object listen(Context c, Sim sim) {
            class State extends TelephonyCallback implements TelephonyCallback.CallStateListener {
                @Override
                public void onCallStateChanged(int state) {
                    sim.heard(state);
                }
            }
            State s = new State();
            sim.tm.registerTelephonyCallback(c.getMainExecutor(), s);
            return s;
        }

        static void forget(Sim sim) {
            sim.tm.unregisterTelephonyCallback((TelephonyCallback) sim.callback);
        }
    }

    @SuppressWarnings("deprecation")   // PhoneStateListener and the number extra: what Android before 12 has
    private void start() {
        with = held();
        fresh = true;
        CallsHub h = hub;
        if (h == null) return;
        if (!Calls.granted(context, Calls.PHONE_STATE)) {
            Log.i(LuchService.TAG, "calls: no permission to see the phone's call state; nothing is watched");
            return;
        }
        TelephonyManager tm = Compat.service(context, TelephonyManager.class);
        if (tm == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                SubscriptionManager sm = Compat.service(context, SubscriptionManager.class);
                List<SubscriptionInfo> subs = sm == null ? null : sm.getActiveSubscriptionInfoList();
                // Several SIMs: each one's state, so that a call says which line it is on.
                for (int i = 0; subs != null && subs.size() > 1 && i < subs.size(); i++) {
                    SubscriptionInfo s = subs.get(i);
                    CharSequence name = s.getDisplayName();
                    sims.add(new Sim(tm.createForSubscriptionId(s.getSubscriptionId()),
                            name == null || name.length() == 0 ? "SIM " + (s.getSimSlotIndex() + 1) : name.toString()));
                }
            }
            if (sims.isEmpty()) sims.add(new Sim(tm, null));
            for (Sim sim : sims) {
                if (Build.VERSION.SDK_INT >= 31) {
                    sim.callback = Since31.listen(context, sim);
                } else {
                    sim.listener = new PhoneStateListener() {
                        @Override
                        public void onCallStateChanged(int state, String number) {
                            sim.heard(state);
                            who(number);
                        }
                    };
                    sim.tm.listen(sim.listener, PhoneStateListener.LISTEN_CALL_STATE);
                }
            }
        } catch (SecurityException e) {
            Log.w(LuchService.TAG, "calls: the phone's call state may not be watched: " + CallRedact.failure(e));
            stop();
            return;
        }
        IntentFilter f = new IntentFilter();
        // The number comes with this broadcast only to an app that holds READ_CALL_LOG (Android 9+).
        if (Calls.granted(context, Calls.CALL_LOG)) f.addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 28) f.addAction(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED);
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(i.getAction())) {
                    // The broadcast that says the call is over names its number too: not the next call's.
                    if (TelephonyManager.EXTRA_STATE_IDLE.equals(i.getStringExtra(TelephonyManager.EXTRA_STATE))) return;
                    who(i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER));
                } else {
                    mute();
                }
            }
        };
        if (f.countActions() > 0) {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
            else context.registerReceiver(receiver, f);
        } else {
            receiver = null;
        }
        Log.i(LuchService.TAG, "calls: watching " + sims.size() + " line(s)"
                + (Calls.granted(context, Calls.CALL_LOG) ? ", numbers too" : "")
                + (Calls.granted(context, Calls.CONTACTS) ? ", names from the contacts" : ""));
    }

    @SuppressWarnings("deprecation")
    private void stop() {
        for (Sim sim : sims) {
            try {
                if (sim.callback != null) Since31.forget(sim);
                if (sim.listener != null) sim.tm.listen(sim.listener, PhoneStateListener.LISTEN_NONE);
            } catch (RuntimeException ignored) {
                // going anyway
            }
        }
        sims.clear();
        if (receiver != null) {
            try {
                context.unregisterReceiver(receiver);
            } catch (RuntimeException ignored) {
            }
            receiver = null;
        }
    }

    /** All the lines together: ringing before off the hook before idle; the line that is not idle names the call. */
    private void told() {
        CallsHub h = hub;
        if (h == null) return;
        int all = TelephonyManager.CALL_STATE_IDLE;
        String label = null;
        for (Sim s : sims) {
            if (s.state == TelephonyManager.CALL_STATE_IDLE) continue;
            if (s.state == TelephonyManager.CALL_STATE_RINGING || all == TelephonyManager.CALL_STATE_IDLE) {
                all = s.state;
                label = s.label;
            }
        }
        if (label != null) h.line(label);
        CallTracker.Phone state = all == TelephonyManager.CALL_STATE_RINGING ? CallTracker.Phone.RINGING
                : all == TelephonyManager.CALL_STATE_OFFHOOK ? CallTracker.Phone.OFFHOOK : CallTracker.Phone.IDLE;
        if (fresh) h.found(state);
        else h.phone(state);
        fresh = false;
        if (all != TelephonyManager.CALL_STATE_IDLE) mute();
    }

    private void mute() {
        CallsHub h = hub;
        AudioManager am = Compat.service(context, AudioManager.class);
        if (h != null && am != null) h.muted(am.isMicrophoneMute());
    }

    /** The other side's number, as the telephony gave it: to the hub, and its name looked up when that is allowed. */
    private void who(String number) {
        CallsHub h = hub;
        if (h == null || number == null || number.isEmpty() || !h.consent().who()) return;
        h.identity(number, null);
        if (!Calls.granted(context, Calls.CONTACTS)) return;
        Thread t = new Thread(() -> {
            String name = contact(number);
            if (name != null) h.identity(number, name);
        }, "luch-call-name");
        t.setDaemon(true);
        t.start();
    }

    private String contact(String number) {
        Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        try (Cursor c = context.getContentResolver().query(uri,
                new String[] {ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            return c != null && c.moveToFirst() ? c.getString(0) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
