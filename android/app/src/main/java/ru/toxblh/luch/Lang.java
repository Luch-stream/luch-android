// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.res.Configuration;

import java.util.Locale;

/** The app's own language: "" follows the system, otherwise a language tag from {@link #CODES}. Applied in each activity's attachBaseContext. */
final class Lang {
    /** The languages the app has text in; the names are in their own language. */
    static final String[] CODES = {"", "en", "zh", "ru", "it", "uk"};
    static final String[] NAMES = {null, "English", "简体中文", "Русский", "Italiano", "Українська"};
    private static final String KEY = "lang";

    private Lang() {
    }

    static String get(Context c) {
        return c.getSharedPreferences("luch", Context.MODE_PRIVATE).getString(KEY, "");
    }

    static void set(Context c, String code) {
        c.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putString(KEY, code).apply();
    }

    static Context wrap(Context base) {
        String code = get(base);
        if (code.isEmpty()) return base;
        Configuration conf = new Configuration(base.getResources().getConfiguration());
        conf.setLocale("zh".equals(code) ? new Locale("zh", "CN") : new Locale(code));
        return base.createConfigurationContext(conf);
    }
}
