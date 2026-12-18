// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * EXPERIMENTAL, and not finished: whether Luch can take a call's voice (PROTOCOL.md 4r, call_voice). Android hands a
 * call's sound only to the shell uid (CALL_AUDIO_INTERCEPTION, Android 13+), which an app reaches through Shizuku.
 *
 * <p>This build cannot: {@link #unavailable} always says why, so {@code welcome.calls.voice} never lists
 * {@code luch} and a {@code call_voice} is answered {@code voice_unavailable}. What is missing:
 * <ol>
 * <li>Shizuku's client: its binder comes through the library's provider ({@code dev.rikka.shizuku:api}, Apache-2.0),
 * a dependency this app does not have yet (the owner's call; F-Droid's build would take it);</li>
 * <li>a user service started through it as the shell uid that opens
 * {@code AudioManager.getCallDownlinkExtractionAudioRecord(AudioFormat)} and
 * {@code getCallUplinkInjectionAudioTrack(AudioFormat)} (hidden system API: by reflection, exempted from the
 * hidden-API list there) and passes their PCM over pipes: a {@link CallVoice.Port};</li>
 * <li>a check on a real phone that its audio HAL supports the two (they throw
 * {@code UnsupportedOperationException} where the modem's voice cannot be tapped);</li>
 * <li>Opus and resampling in {@link CallVoice} (listed there).</li>
 * </ol>
 */
final class ShellAccess {
    static final String SHIZUKU = "moe.shizuku.privileged.api";

    enum State {
        /** Before Android 13: no CALL_AUDIO_INTERCEPTION at all. */
        OLD_ANDROID,
        /** Shizuku is not installed. */
        NO_SHIZUKU,
        /** Shizuku is there, but this build of Luch has no shell service to use it with. */
        NOT_BUILT
    }

    private ShellAccess() {
    }

    static State state(Context c) {
        if (Build.VERSION.SDK_INT < 33) return State.OLD_ANDROID;
        try {
            c.getPackageManager().getPackageInfo(SHIZUKU, 0);
            return State.NOT_BUILT;
        } catch (PackageManager.NameNotFoundException e) {
            return State.NO_SHIZUKU;
        }
    }

    /** Why a call's voice cannot go through Luch here, for the computer's person; never null in this build. */
    static String unavailable(Context c) {
        switch (state(c)) {
            case OLD_ANDROID:
                return "A call's voice through Luch needs Android 13 or newer on the phone.";
            case NO_SHIZUKU:
                return "A call's voice through Luch needs shell access on the phone (Shizuku), which is not set up.";
            default:
                return "This version of Luch cannot take a call's voice yet.";
        }
    }

    /** The same for the phone's settings. */
    static int reason(Context c) {
        switch (state(c)) {
            case OLD_ANDROID:
                return R.string.calls_voice_old;
            case NO_SHIZUKU:
                return R.string.calls_voice_no_shell;
            default:
                return R.string.calls_voice_not_yet;
        }
    }
}
