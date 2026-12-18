// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.telecom.TelecomManager;

import java.util.HashSet;
import java.util.Set;

/**
 * A computer's call_cmd carried out with Android's public API (PROTOCOL.md 4r): answering needs Android 8.0 and
 * ANSWER_PHONE_CALLS, declining and hanging up Android 9 ({@code TelecomManager.endCall}), dialling CALL_PHONE. No
 * tones: only the dialer may send DTMF into a call; a computer that is the phone's Bluetooth hands-free sends them
 * there. Below the Android version a {@code do} needs, it is simply not in {@link #can}.
 */
final class TelecomActions implements CallActions {
    static final String ANSWER = "android.permission.ANSWER_PHONE_CALLS", CALL = "android.permission.CALL_PHONE";
    private final Context context;

    TelecomActions(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public Set<String> can() {
        Set<String> can = new HashSet<>();
        boolean answer = Build.VERSION.SDK_INT >= 26 && Calls.granted(context, ANSWER);
        if (answer) can.add("answer");
        if (answer && Build.VERSION.SDK_INT >= 28) {
            can.add("decline");
            can.add("hangup");
        }
        if (Calls.granted(context, CALL)) can.add("dial");
        can.add("mute");
        return can;
    }

    @Override
    @SuppressWarnings("deprecation")   // acceptRingingCall: the only way for an app that is not the dialer
    public String answer() {
        if (Build.VERSION.SDK_INT < 26) return "cannot";
        if (!Calls.granted(context, ANSWER)) return "no_permission";
        try {
            Compat.service(context, TelecomManager.class).acceptRingingCall();
            return null;
        } catch (SecurityException e) {
            return "no_permission";
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "calls: answer failed: " + CallRedact.failure(e));
            return "failed";
        }
    }

    @Override
    public String decline() {
        return end();
    }

    @Override
    public String hangup() {
        return end();
    }

    @SuppressWarnings("deprecation")   // endCall: as acceptRingingCall
    private String end() {
        if (Build.VERSION.SDK_INT < 28) return "cannot";
        if (!Calls.granted(context, ANSWER)) return "no_permission";
        try {
            return Compat.service(context, TelecomManager.class).endCall() ? null : "failed";
        } catch (SecurityException e) {
            return "no_permission";
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "calls: ending the call failed: " + CallRedact.failure(e));
            return "failed";
        }
    }

    @Override
    public String dial(String number) {
        if (!Calls.granted(context, CALL)) return "no_permission";
        Uri tel = Uri.fromParts("tel", number, null);
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                // Through Telecom itself: the receiver's service is in the background, where Android 10+ lets it
                // start no activity (ACTION_CALL's).
                Compat.service(context, TelecomManager.class).placeCall(tel, new Bundle());
            } else {
                context.startActivity(new Intent(Intent.ACTION_CALL, tel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            return null;
        } catch (SecurityException e) {
            return "no_permission";
        } catch (RuntimeException e) {
            // Never the message: it may quote the number.
            Log.w(LuchService.TAG, "calls: dialling failed: " + CallRedact.failure(e));
            return "failed";
        }
    }

    @Override
    public String mute(boolean on) {
        try {
            AudioManager am = Compat.service(context, AudioManager.class);
            am.setMicrophoneMute(on);
            return am.isMicrophoneMute() == on ? null : "failed";
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "calls: mute failed: " + CallRedact.failure(e));
            return "failed";
        }
    }
}
