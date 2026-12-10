// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Bundle;

/**
 * What "Luch: control from a TV" does with the accessibility API, said before the person is taken to turn it on
 * (Google Play's prominent disclosure, docs/play-accessibility.md): the settings open only after "Agree and turn on".
 * Reached from the "cannot control this phone" notification (SenderInput).
 */
public class ControlDisclosure extends Activity {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.theme(this, false);
        AlertDialog d = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.control_disclosure_title)
                .setMessage(R.string.control_disclosure_text)
                .setPositiveButton(R.string.control_disclosure_agree, (x, w) -> {
                    try {
                        startActivity(ControlService.settings(this));
                    } catch (RuntimeException none) {
                        Log.w(LuchService.TAG, "no accessibility settings: " + none);
                    }
                    finish();
                })
                .setNegativeButton(R.string.control_disclosure_decline, (x, w) -> finish())
                .setOnCancelListener(x -> finish())
                .create();
        d.setCanceledOnTouchOutside(false);
        d.show();
    }
}
