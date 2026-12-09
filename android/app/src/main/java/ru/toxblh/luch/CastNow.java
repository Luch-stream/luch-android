// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.media.AudioManager;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The phone's show on a TV (CastService: a Luch receiver, or a Cast, DLNA or AirPlay TV through OtherLink) as its
 * media notification and lock screen show it: the same {@link ShowNow} as the TV's own session, so a command means
 * the same message on both ends; and the volume keys as the TV's volume (PROTOCOL.md 4e). Plain Java, JVM-tested.
 */
final class CastNow {
    private CastNow() {
    }

    /**
     * What is up: {@code kind} the plan's; a video's last {@code media_state} fields ({@code paused} as the phone
     * last asked or the TV last said, which wins over a state not yet answered); {@code name} the file's, {@code position}
     * "Photo 2 of 5" or "Page 3", {@code where} the TV's line ("Showing on “Living room TV”").
     */
    static ShowNow show(SharePlan.Kind kind, int index, int count, String mediaState, boolean paused, double pos,
            double dur, double rate, String name, String position, String where) {
        ShowNow n;
        if (kind == SharePlan.Kind.MEDIA) {
            String st = mediaState == null || mediaState.isEmpty() ? "loading" : mediaState;
            // the phone's last ask shows at once, before the TV's answer
            if ("playing".equals(st) || "paused".equals(st)) st = paused ? "paused" : "playing";
            try {
                JSONObject s = new JSONObject().put("state", st).put("pos", pos).put("rate", rate)
                        .put("dur", dur > 0 ? (Object) dur : JSONObject.NULL);
                n = ShowNow.media(s, name, null, "");
            } catch (JSONException e) {
                n = ShowNow.media(null, name, null, "");
            }
        } else if (kind == SharePlan.Kind.DOC) {
            n = ShowNow.doc(index, count > 0 ? count : -1, name, position);
        } else {
            n = ShowNow.photo(index, Math.max(1, count), count > 1 ? name : "", count > 1 ? position : name);
        }
        return n.on(where);
    }

    /** The volume bar dragged to {@code level} (0..100). */
    static JSONObject volumeTo(int level) {
        try {
            return new JSONObject().put("t", "volume").put("level", Math.max(0, Math.min(100, level)));
        } catch (JSONException e) {
            return null;
        }
    }

    /** A volume key ({@code AudioManager.ADJUST_*}); {@code muted} the TV's mute as last heard. Null: nothing to send. */
    static JSONObject volumeKey(int direction, boolean muted) {
        try {
            JSONObject v = new JSONObject().put("t", "volume");
            switch (direction) {
                case AudioManager.ADJUST_RAISE: return v.put("step", 1);
                case AudioManager.ADJUST_LOWER: return v.put("step", -1);
                case AudioManager.ADJUST_MUTE: return v.put("muted", true);
                case AudioManager.ADJUST_UNMUTE: return v.put("muted", false);
                case AudioManager.ADJUST_TOGGLE_MUTE: return v.put("muted", !muted);
                default: return null;
            }
        } catch (JSONException e) {
            return null;
        }
    }
}
