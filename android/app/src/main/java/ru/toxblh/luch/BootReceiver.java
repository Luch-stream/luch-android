// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the receiver at boot and after an update, like an AirPlay or Cast receiver would be. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            if (Luch.enabled(context)) LuchService.start(context);
        }
        // After an update the person started on the status screen, bring that screen back rather than leaving them
        // on the launcher. Android 10+ lets an app open a screen from the background only with "display over other
        // apps" (the same that brings up a mirror by itself); without it, quietly the launcher it is.
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action) && Updater.takeReopen(context)) {
            Log.i(LuchService.TAG, "updated: bringing back the status screen");
            try {
                context.startActivity(new Intent(context, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException e) {
                Log.i(LuchService.TAG, "status screen after the update: " + e.getMessage());
            }
        }
    }
}
