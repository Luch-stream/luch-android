// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.TargetApi;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * "Show screen on TV" in the quick settings shade of a phone, like Screen Mirroring in an iPhone's Control Center: a
 * tap opens the compact TV picker ("Luch: show this screen", {@link ShareActivity}), and Android's own question about
 * the capture starts the show ({@link SenderService}, a foreground service of type mediaProjection). While this screen
 * is shown the tile is on and names the TV; a tap stops it. {@link QuickTile} is the other tile, the receiver's.
 */
@TargetApi(24)
public class ShowTile extends TileService {
    private final Luch.Listener listener = () -> new Handler(Looper.getMainLooper()).post(this::refresh);
    /** A file's show on a TV (CastService) changes the tile's mark too; its watchers are called on the main thread. */
    private final CastService.Watcher shows = this::refresh;

    /** Between onStartListening and onStopListening: a refresh queued before the stop is dropped after it. */
    private boolean listening;

    @Override
    public void onStartListening() {
        listening = true;
        Luch.addListener(listener);
        CastService.watch(shows);
        refresh();
    }

    @Override
    public void onStopListening() {
        listening = false;
        Luch.removeListener(listener);
        CastService.unwatch(shows);
    }

    /** The TV this screen is shown on now, null when none: what the look says and what a tap stops. */
    private static String showingOn() {
        Sender.Session s = Sender.current;
        return s != null && !s.ended && s.to != null ? s.to.name : null;
    }

    @Override
    public void onClick() {
        switch (ShowTileLook.click(showingOn() != null, receiving(), isLocked())) {
            case STOP:
                Sender.stop();
                break;
            case UNLOCK_THEN_PICK:
                // Android 14+ asks for the unlock itself before it starts a tile's PendingIntent; an unlockAndRun of
                // ours as well races with it and the picker never comes (seen on Android 16).
                if (Build.VERSION.SDK_INT >= 34) {
                    pick();
                } else {
                    unlockAndRun(this::pick);
                }
                break;
            case PICK:
                pick();
                break;
            default:
                break;
        }
        refresh();
    }

    @SuppressWarnings("deprecation")   // the Intent form of startActivityAndCollapse: only before Android 14
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private void pick() {
        // The share sheet's "Luch: show this screen", with nothing shared: the TVs, then the capture question.
        Intent i = new Intent().setComponent(new ComponentName(this, "ru.toxblh.luch.ShareMirrorActivity"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14 takes only a PendingIntent here (an Intent throws for apps that target it).
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        } else {
            startActivityAndCollapse(i);
        }
    }

    private static boolean receiving() {
        MirrorSession s = MirrorSession.current;
        return s != null && !s.ended();
    }

    private void refresh() {
        Tile tile = getQsTile();
        if (tile == null || !listening) return;
        ShowTileLook look = ShowTileLook.of(showingOn(), receiving());
        CastService.Now n = CastService.now();
        tile.setIcon(Icon.createWithResource(this, Icons.drawable(Icons.senderTray(showingOn() != null, n != null,
                n != null && n.showing, n != null && n.paused, receiving()))));
        tile.setState(look.state == ShowTileLook.ACTIVE ? Tile.STATE_ACTIVE
                : look.state == ShowTileLook.UNAVAILABLE ? Tile.STATE_UNAVAILABLE : Tile.STATE_INACTIVE);
        String sub = look.tv != null ? look.tv : getString(look.subtitle);
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setLabel(getString(R.string.show_tile_label));
            tile.setSubtitle(sub);
        } else {
            // No subtitle before Android 10: the TV's name is the label while it shows.
            tile.setLabel(look.tv != null ? getString(R.string.show_tile_showing, look.tv) : getString(R.string.show_tile_label));
        }
        tile.updateTile();
    }
}
