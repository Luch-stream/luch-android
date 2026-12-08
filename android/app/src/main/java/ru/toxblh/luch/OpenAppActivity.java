// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * open_app (PROTOCOL.md 4f) through Luch's own screen: Android lets an app in the background start neither its own
 * screens nor another app's, so this is started as a show's screen is ({@link ScreenOpener}: the checks,
 * screen_not_shown), and once it is up, Luch is in front and may start the TV's app. Nothing to see: it ends at once.
 *
 * <p>A task of its own (singleInstance, no affinity, not in recents, no history): starting it does not bring Luch's
 * status screen forward, so Back from the app goes where the person was, not into Luch. The plan starts it again each
 * second until it is up and Android may let several of those through: only the start still wanted
 * ({@link ScreenOpener#claimApp}) starts the app, and the sender hears {@code app_opened} only once that start went
 * through, {@code no_app} when it did not.
 */
public class OpenAppActivity extends Activity {
    static final String TARGET = "target", ID = "luch_open_id";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        open(getIntent());
        finish();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        open(intent);
        finish();
    }

    @SuppressWarnings("deprecation")   // getParcelableExtra(String): the typed one is Android 13+
    private void open(Intent from) {
        ScreenOpener.Cast c = ScreenOpener.claimApp(from.getLongExtra(ID, -1));
        if (c == null) return;   // a repeat, or no longer wanted
        Intent target = from.getParcelableExtra(TARGET);
        try {
            if (target == null) throw new IllegalStateException("no app to open");
            startActivity(target);
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "open_app: " + e);
            c.failed();
            return;
        }
        ScreenOpener.resumed(this);   // up, and the app started: app_opened
    }

    @Override
    protected void onDestroy() {
        ScreenOpener.stopped(this);
        super.onDestroy();
    }
}
