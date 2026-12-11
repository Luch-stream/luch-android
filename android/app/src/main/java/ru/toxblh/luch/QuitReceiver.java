// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * "Quit Luch", at the end of the settings (a TV asks first) and on the receiver's notification, as a computer's tray
 * menu has it: what this device shows and what is shown on it end, the receiver stops (its notification,
 * announcement, ports, Bluetooth card and Wi-Fi Direct group go with it) and Luch's screens close. The receiver's
 * switch stays as it is: opening Luch, the tile or the next boot start it again where it is on, an app update does
 * not ({@link Luch#quit}).
 * The accessibility services the person turned on are bound by the system, not by the app, and do nothing by
 * themselves.
 */
public class QuitReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        quit(context);
    }

    static void quit(Context context) {
        Log.i(LuchService.TAG, "quit");
        Context app = context.getApplicationContext();
        Luch.setQuit(app, true);
        // This device's screen on a TV: the notification's Stop does the same. The session stops its service itself:
        // stopped from here, a service not yet in the foreground would end the app.
        Sender.stop();
        // What was shared to a TV: its session tells the TV and stops its service.
        CastService.cancel();
        // The receiver: closing its connections ends the shows on this screen.
        app.stopService(new Intent(app, LuchService.class));
        ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            for (ActivityManager.AppTask task : am.getAppTasks()) {
                try {
                    task.finishAndRemoveTask();
                } catch (RuntimeException gone) {
                    // the task ended meanwhile
                }
            }
        }
        Luch.notifyListeners();
    }
}
