// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.TargetApi;
import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** A tile in the quick settings shade: switches the receiver on and off, and says whether a picture is being received. */
@TargetApi(24)
public class QuickTile extends TileService {
    private final Luch.Listener listener = () -> new android.os.Handler(android.os.Looper.getMainLooper()).post(this::refresh);

    @Override
    public void onStartListening() {
        Luch.addListener(listener);
        refresh();
    }

    @Override
    public void onStopListening() {
        Luch.removeListener(listener);
    }

    @Override
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")   // the Intent form only before Android 14
    public void onClick() {
        Luch.setQuit(this, false);   // a tap on the tile brings Luch back
        MirrorSession s = MirrorSession.current;
        ReceiverTile.Click click = ReceiverTile.click(s != null && !s.ended(), Luch.enabled(this), LuchService.running);
        if (click == ReceiverTile.Click.OPEN_SHOW) {
            // While a picture is coming, the tile leads to it.
            Intent show = new Intent(this, MirrorActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_IMMUTABLE));
            } else {
                startActivityAndCollapse(show);
            }
            return;
        }
        if (click == ReceiverTile.Click.START) {
            LuchService.start(this);
        } else {
            Luch.setEnabled(this, !Luch.enabled(this));
        }
        refresh();
    }

    private void refresh() {
        Tile tile = getQsTile();
        if (tile == null) return;
        MirrorSession s = MirrorSession.current;
        boolean live = s != null && !s.ended();
        boolean on = ReceiverTile.on(Luch.enabled(this), LuchService.running);
        tile.setIcon(Icon.createWithResource(this, Icons.drawable(LuchService.mark())));   // as the receiver's notification
        tile.setLabel(getString(R.string.app_name));
        tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setSubtitle(getString(live ? R.string.state_live : on ? R.string.state_ready : R.string.state_off));
        }
        tile.updateTile();
    }
}
