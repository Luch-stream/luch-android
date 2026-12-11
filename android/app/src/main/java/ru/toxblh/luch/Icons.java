package ru.toxblh.luch;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Which symbolic icon to draw, the same as on every platform (luch-parity spec/icons.json; the drawings are
 * luch-linux's assets/transports, copied by its sync.py into res/drawable: ic_tray_*, ic_kind_*, ic_state_*).
 */
final class Icons {
    private Icons() {}

    private static final List<String> CONSOLE = List.of("steam deck", "steamdeck", "deck");
    private static final List<String> PROJECTOR = List.of("projector", "проектор", "проєктор", "xgimi", "mogo");
    private static final List<String> COMPUTER = List.of("laptop", "macbook", "imac", "mac mini", "macmini",
            "mac studio", "macstudio", "chromebook", "pixelbook", "galaxy book", "desktop", "linux", "windows",
            "thinkpad", "ноутбук", "компьютер", "комп’ютер",
            "комп'ютер", "pc", "mac");
    private static final List<String> PHONE = List.of("phone", "smartphone", "телефон", "pixel", "iphone", "ipad",
            "galaxy", "tablet", "планшет");
    /** Short words matched only as whole words: "UPC" is no PC, "Machine" no Mac, "Decker" no Deck, "Headphones" no phone. */
    private static final List<String> WHOLE = List.of("pc", "mac", "deck", "phone");
    /** Which kind wins when several match: a Galaxy Book is a computer, not a phone. */
    private static final List<String> ORDER = List.of("console", "projector", "computer", "phone");
    /** A word's token: a run of these; anything else separates ("home-pc" holds pc, "PC2" and "my_pc" do not). */
    private static final java.util.regex.Pattern TOKEN = java.util.regex.Pattern.compile("[0-9a-z_а-яёіїєґ]+");

    /** The tray's (notification's, tile's) mark: the first of attention, busy, paused, showing, receiving. */
    static String tray(boolean attention, boolean busy, boolean paused, boolean showing, boolean receiving) {
        if (attention) return "tray-attention";
        if (busy) return "tray-busy";
        if (paused) return "tray-paused";
        if (showing) return "tray-showing";
        if (receiving) return "tray-receiving";
        return "tray-idle";
    }

    /**
     * A device's kind from its row: no screen a speaker, a group a group, then by its name or model a Steam Deck, a
     * projector, a phone or tablet, a computer; else a TV for a receiver, a computer for a sender.
     */
    static String kind(String name, String model, Boolean screen, boolean group, boolean sender) {
        if (Boolean.FALSE.equals(screen)) return "kind-speaker";
        if (group) return "kind-group";
        String text = ((name == null ? "" : name) + " " + (model == null ? "" : model)).toLowerCase(Locale.ROOT);
        Set<String> tokens = new HashSet<>();
        java.util.regex.Matcher m = TOKEN.matcher(text);
        while (m.find()) tokens.add(m.group());
        for (String k : ORDER) {
            if (has(text, tokens, words(k))) return "kind-" + k;
        }
        return sender ? "kind-computer" : "kind-tv";
    }

    /** The icon at the start of a row of the device list. */
    static String row(String way, boolean showing, boolean paused, boolean asleep, boolean group) {
        return row(way, showing, paused, asleep, group, null, null, null);
    }

    /** The same, for a row that may have no way: it starts with its kind (as a receiver) then. */
    static String row(String way, boolean showing, boolean paused, boolean asleep, boolean group,
                      String name, String model, Boolean screen) {
        if (showing && paused) return "state-paused";
        if (showing) return "state-showing";
        if (asleep) return "state-asleep";
        if (group) return "kind-group";
        if (way == null) return kind(name, model, screen, false, false);
        return "way-" + way;
    }

    /**
     * A TV's row while the phone may be showing something: state-showing or state-paused only for the TV the show is on
     * and once its picture is up (CastService.Now.showing); connecting, pairing or asking it is its kind.
     */
    static String castRow(boolean thisTv, boolean showing, boolean paused, String name, String model) {
        boolean up = thisTv && showing;
        return row(null, up, up && paused, false, false, name, model, null);
    }

    /** The receiver's mark (its notification, its tile): a sender's offer or a pairing question first, then receiving. */
    static String receiverTray(boolean asking, boolean pairing, boolean receiving) {
        return tray(asking || pairing, false, false, false, receiving);
    }

    /**
     * The phone's "Show screen on TV" tile: its screen shown on a TV, or a file going to one (CastService: starting
     * until its picture is up, then showing or paused), or a picture coming in here.
     */
    static String senderTray(boolean screen, boolean cast, boolean castUp, boolean castPaused, boolean receiving) {
        boolean file = !screen && cast;
        return tray(false, file && !castUp, file && castUp && castPaused, screen || file && castUp, receiving);
    }

    private static boolean has(String text, Set<String> tokens, List<String> words) {
        for (String w : words) {
            if (WHOLE.contains(w) ? tokens.contains(w) : text.contains(w)) return true;
        }
        return false;
    }

    /** The spec's word lists, for the test that keeps them equal. */
    static List<String> words(String k) {
        switch (k) {
            case "console": return CONSOLE;
            case "projector": return PROJECTOR;
            case "phone": return PHONE;
            case "computer": return COMPUTER;
            case "whole_words": return WHOLE;
            case "order": return ORDER;
            default: return List.of();
        }
    }

    /** The drawable of an id; 0 for none. */
    static int drawable(String id) {
        if (id == null) return 0;
        switch (id) {
            case "tray-idle": return R.drawable.ic_tray_idle;
            case "tray-showing": return R.drawable.ic_tray_showing;
            case "tray-receiving": return R.drawable.ic_tray_receiving;
            case "tray-busy": return R.drawable.ic_tray_busy;
            case "tray-attention": return R.drawable.ic_tray_attention;
            case "tray-paused": return R.drawable.ic_tray_paused;
            case "kind-tv": return R.drawable.ic_kind_tv;
            case "kind-projector": return R.drawable.ic_kind_projector;
            case "kind-speaker": return R.drawable.ic_kind_speaker;
            case "kind-group": return R.drawable.ic_kind_group;
            case "kind-computer": return R.drawable.ic_kind_computer;
            case "kind-phone": return R.drawable.ic_kind_phone;
            case "kind-console": return R.drawable.ic_kind_console;
            case "state-showing": return R.drawable.ic_state_showing;
            case "state-paused": return R.drawable.ic_state_paused;
            case "state-asleep": return R.drawable.ic_state_asleep;
            default:
                if (!id.startsWith("way-")) return 0;
                String way = id.substring(4);
                return List.of("luch", "cast", "miracast", "mice", "airplay", "browser", "dlna").contains(way) ? Ways.icon(way) : 0;
        }
    }
}
