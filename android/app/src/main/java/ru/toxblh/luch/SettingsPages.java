package ru.toxblh.luch;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.widget.Toast;

/**
 * Whether a page of Android's settings is really there. A TV has to answer the standard settings intents even where
 * its settings have no such page, so an empty activity does: it only says "no app can do this" and closes. An intent
 * that resolves to one is as good as unresolved (Xiaomi MIBOX4, Android 9: the accessibility settings).
 */
final class SettingsPages {
    private SettingsPages() {
    }

    /** The empty activities of AOSP: the FrameworkPackageStubs app (its TV build too) and TvSettings' own. */
    static boolean stub(String pkg, String cls) {
        return pkg.endsWith(".frameworkpackagestubs") || cls.endsWith(".EmptyStubActivity");
    }

    /** Resolves to an empty activity. False also when it resolves to nothing: starting it then throws, as ever. */
    static boolean stubbed(Context c, Intent i) {
        ComponentName to = i.resolveActivity(c.getPackageManager());
        return to != null && stub(to.getPackageName(), to.getClassName());
    }

    /** There is a page behind the intent. */
    static boolean there(Context c, Intent i) {
        return i.resolveActivity(c.getPackageManager()) != null && !stubbed(c, i);
    }

    /**
     * Opens the accessibility list; where this Android has no way to it from an app, the settings' front page, saying
     * what to look for there.
     */
    static void openAccessibility(Context c, Intent list, int serviceLabel) {
        try {
            if (there(c, list)) {
                c.startActivity(list);
                return;
            }
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "cannot open " + list.getAction() + ": " + e);
        }
        Toast.makeText(c, c.getString(R.string.accessibility_by_hand, c.getString(serviceLabel)), Toast.LENGTH_LONG).show();
        try {
            c.startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "no settings to open: " + e);
        }
    }
}
