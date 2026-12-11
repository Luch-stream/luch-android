// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.Locale;

/**
 * The code an AirPlay TV shows after {@code /pair-pin-start}, as the person types it (luch-parity's
 * spec/pair_codes.json, as luchd's airplay::clean_code, luch-win's and the Mac's AirPlayCodes). Its length is the
 * TV's: 4 digits on an Apple TV and on LG, Samsung and Roku TVs, more on others, so 4 to 8 go and the TV judges them.
 * Nothing is sent by itself once some number of digits is typed: only on the dialog's button (a TV locks new tries
 * out after wrong ones). Plain Java.
 */
final class AirPlayCodes {
    static final int MIN = 4, MAX = 8;

    private AirPlayCodes() {
    }

    /** The digits alone (spaces, dashes, tabs and line ends typed between them dropped), or null when it cannot be it. */
    static String clean(String typed) {
        if (typed == null) return null;
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < typed.length(); i++) {
            char c = typed.charAt(i);
            if (c == ' ' || c == '-' || c == '\t' || c == '\n' || c == '\r') continue;
            if (c < '0' || c > '9') return null;   // ASCII digits only: no letters, no other scripts' digits
            d.append(c);
        }
        return d.length() >= MIN && d.length() <= MAX ? d.toString() : null;
    }

    /**
     * How many digits the code is likely to have, for the field's hint alone (never a limit): 4 for an Apple TV
     * ({@code model} AppleTV…) and for the AirPlay 2 TVs of other makers (their SDK's feature bits 26 or 51, or a
     * {@code manufacturer} of LG, Samsung, Sony, Vizio, Roku); null when not known ("Code from the TV").
     */
    static Integer hint(String model, String manufacturer, boolean thirdPartyTv) {
        String maker = manufacturer == null ? "" : manufacturer.trim().toLowerCase(Locale.ROOT);
        boolean tvMaker = false;
        for (String m : new String[]{"lg", "samsung", "sony", "vizio", "roku"}) {
            if (maker.equals(m) || maker.startsWith(m + " ") || maker.startsWith(m + ",")) tvMaker = true;
        }
        return (model != null && model.startsWith("AppleTV")) || thirdPartyTv || tvMaker ? 4 : null;
    }
}
