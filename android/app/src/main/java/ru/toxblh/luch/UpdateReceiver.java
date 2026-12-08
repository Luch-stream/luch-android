// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

/** The system installer's answer to {@link Updater#install}: brings up its question when it has one. */
public class UpdateReceiver extends BroadcastReceiver {
    static final String BY_USER = "by_user";

    @Override
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                if (!intent.getBooleanExtra(BY_USER, false)) {
                    // Started in the background: no dialog over whatever is on the TV. The status screen still
                    // offers the update.
                    int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
                    if (id >= 0) context.getPackageManager().getPackageInstaller().abandonSession(id);
                    Log.i(LuchService.TAG, "update needs a question: left for the status screen");
                    Updater.installing = false;
                    Luch.notifyListeners();
                    break;
                }
                Intent ask = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                try {
                    if (ask == null) throw new android.content.ActivityNotFoundException("no question in the answer");
                    context.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    Log.i(LuchService.TAG, "update: the installer asks the person");
                } catch (RuntimeException e) {
                    // Not stuck on "installing" for good: the session goes, the button comes back.
                    Log.w(LuchService.TAG, "update: the installer's question could not be shown: " + e);
                    abandon(context, intent);
                    Updater.installing = false;
                    Luch.notifyListeners();
                }
                break;
            }
            case PackageInstaller.STATUS_SUCCESS:
                Log.i(LuchService.TAG, "update installed");   // the app restarts; BootReceiver starts the service
                break;
            default: {
                String why = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                Log.w(LuchService.TAG, "update not installed: " + status + " " + why);
                if (status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                    Reports.error(context, "update not installed: " + status + " " + why, null, null);
                    // Refused after the permission was given (Auto Blocker turned on since, a policy): said on the
                    // status screen with the download link, not only in the log (LUCH-3D).
                    Updater.note = context.getString(Updater.autoBlockerLikely(Build.MANUFACTURER, Build.VERSION.SDK_INT)
                            ? R.string.update_refused_samsung : R.string.update_refused);
                }
                Updater.installing = false;
                Luch.notifyListeners();
            }
        }
    }

    private static void abandon(Context context, Intent intent) {
        int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        try {
            if (id >= 0) context.getPackageManager().getPackageInstaller().abandonSession(id);
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "update: session " + id + " not abandoned: " + e);
        }
    }
}
