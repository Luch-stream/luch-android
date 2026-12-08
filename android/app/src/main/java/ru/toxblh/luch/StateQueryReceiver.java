// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Answers a launcher's "is a picture being received?" with the broadcast a session sends on every change: any show
 * (mirroring, sound only, a video, photos, a document), "away" when its screen is not in front (left with Home, or
 * never came up), "kind" saying which.
 */
public class StateQueryReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String kind = ScreenOpener.kindNow();
        MirrorSession s = MirrorSession.current;
        boolean away;
        if (kind == null) away = false;
        // Sound only plays on when its screen never came (the asking ended): away whenever "now playing" is not in front.
        else if (s != null && !s.ended() && s.audioOnly) away = !ScreenOpener.inFront(NowPlayingActivity.class);
        else if (s != null && !s.ended()) away = s.isAway() || s.screenUnseen();
        else away = !ScreenOpener.inFront(ScreenOpener.screenOf(kind));
        context.sendBroadcast(new Intent(MirrorSession.ACTION_STATE).putExtra("active", kind != null)
                .putExtra("away", away).putExtra("kind", kind));
    }
}
