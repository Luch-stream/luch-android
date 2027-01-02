// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.HapticFeedbackConstants;
import android.view.View;

/**
 * The ticks under a thumb on a trackpad: as light and short as this phone's motor makes them. They are touch feedback:
 * silent where the person turned that off.
 */
final class PadTicks {
    /** Closer together than this they are a buzz, and a motor falls behind. */
    private static final long APART_MS = 18;
    private final View view;
    private final Vibrator vibrator;
    private final boolean fine;
    private long last;

    PadTicks(View view) {
        this.view = view;
        vibrator = Compat.service(view.getContext(), Vibrator.class);
        fine = Build.VERSION.SDK_INT >= 30 && vibrator != null
                && vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK);
    }

    void tick(float speed) {
        play(0.25f + 0.3f * speed);
    }

    void detent() {
        play(0.75f);
    }

    @SuppressLint("MissingPermission")   // VIBRATE is in the manifest
    private void play(float strength) {
        long now = SystemClock.uptimeMillis();
        if (now - last < APART_MS) return;
        last = now;
        if (!fine || Build.VERSION.SDK_INT < 30) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            return;
        }
        VibrationEffect e = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, strength).compose();
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH));
        } else {
            vibrator.vibrate(e, new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build());
        }
    }
}
