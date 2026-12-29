package ru.toxblh.luch;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Experiments, off unless named: {@code adb shell setprop debug.luch.try fec,input} ({@code all}: every one), then Luch
 * opened anew. The names are the same in every Luch; one not known here is another's.
 */
final class Trying {
    /** Parity shards with every picture this phone sends ({@link Fec}). */
    static final String FEC = "fec";
    /** Mouse, stick and touch motion handed over as it comes, not once per picture of this screen. */
    static final String INPUT = "input";

    private static volatile List<String> list;

    private Trying() {
    }

    static boolean on(String name) {
        List<String> l = list;
        if (l == null) list = l = parse(Sender.getprop("debug.luch.try"));
        return l.contains(name) || l.contains("all");
    }

    static List<String> parse(String s) {
        return Arrays.asList(s.toLowerCase(Locale.ROOT).trim().split("[, ]+"));
    }
}
