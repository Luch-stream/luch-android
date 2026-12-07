// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * open_app (PROTOCOL.md 4f) through Luch's own screen: Android lets an app in the background start neither its own
 * screens nor another app's, so this is started as a show's screen is ({@link ScreenOpener}: the plate, the checks,
 * screen_not_shown), and once it is up, Luch is in front and may start the TV's app. Nothing to see: it ends at once.
 */
public class OpenAppActivity extends Activity {
    static final String TARGET = "target";

    @Override
    @SuppressWarnings("deprecation")   // getParcelableExtra(String): the typed one is Android 13+
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        ScreenOpener.resumed(this);   // it never gets to onResume: up is here
        Intent target = getIntent().getParcelableExtra(TARGET);
        if (target != null) {
            try {
                startActivity(target);
            } catch (RuntimeException e) {
                Log.w(LuchService.TAG, "open_app: " + e);
            }
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        ScreenOpener.stopped(this);
        super.onDestroy();
    }
}
