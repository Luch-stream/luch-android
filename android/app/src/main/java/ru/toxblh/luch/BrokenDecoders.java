// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Mirroring codecs this TV's decoder said it plays but showed nothing of (LUCH-99, 9F, 1N: Amlogic's HEVC decoder took
 * 158 frames and rendered none, session after session). One that kept failing without a single picture, or that
 * could not be made at all, is left out of the welcome's decoders, so the next sender picks another; H.264 stays,
 * as every sender has it. Kept per system build: an update may fix the decoder.
 */
final class BrokenDecoders {
    private static final String PREFS = "luch";
    private static final String KEY = "mirror_broken_decoders";
    private static final String BUILD_KEY = "mirror_broken_build";
    static final String AVC = "video/avc";

    private BrokenDecoders() {
    }

    /** {@code decoders} without the {@code broken} ones; H.264 is never left out. */
    static List<String> offered(List<String> decoders, Set<String> broken) {
        List<String> out = new ArrayList<>();
        for (String d : decoders) if (AVC.equals(d) || !broken.contains(d)) out.add(d);
        return Collections.unmodifiableList(out);
    }

    /** Whether a session's end says its decoder is broken: it failed, and not one picture of {@code mime} was shown. */
    static boolean breaks(String mime, int rendered) {
        return mime != null && !AVC.equals(mime) && rendered == 0;
    }

    /** The codecs found broken on this system build. */
    static synchronized Set<String> get(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!Build.FINGERPRINT.equals(p.getString(BUILD_KEY, Build.FINGERPRINT))) {
            p.edit().remove(KEY).remove(BUILD_KEY).apply();
            return new HashSet<>();
        }
        return new HashSet<>(p.getStringSet(KEY, Collections.emptySet()));
    }

    /** {@code mime} found broken: welcomes from now on leave it out. */
    static synchronized void mark(Context context, String mime) {
        Set<String> s = get(context);
        if (!s.add(mime)) return;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putStringSet(KEY, s).putString(BUILD_KEY, Build.FINGERPRINT).apply();
        Log.i(LuchService.TAG, "mirroring: " + mime + " decoder shows nothing here, offered no more: " + s);
    }
}
