// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * How a TV is reached ("the way") and what that way can do, as every Luch app shows it (luch-linux
 * assets/transports: the icons, the words in res/values/ways.xml). A row shows the way it will use and small badges;
 * "Other ways…" lists each way to that TV with one line on what it is. The phone shows its screen on Luch receivers
 * (and a browser with Luch's web receiver), and plays videos and photos on Cast, DLNA and AirPlay TVs (OtherTvs),
 * those of a TV that runs Luch too (picked by hand there: Luch is the automatic way); the rest is here so the list
 * reads the same as on the computers. Plain Java.
 */
final class Ways {
    /** The ways, best first (luch-linux docs/other-tvs.md). */
    static final List<String> ALL = Collections.unmodifiableList(Arrays.asList(
            "luch", "cast", "miracast", "mice", "airplay", "browser", "dlna"));
    /** The badges, in the order a row shows them. */
    static final List<String> BADGES = Collections.unmodifiableList(Arrays.asList(
            "fast", "mirror", "media", "audio", "speaker"));

    private Ways() {
    }

    /** One way to a TV: which, its id and what it can do. */
    static final class Way {
        final String key;
        final String id;
        final List<String> can;

        Way(String key, String id, List<String> can) {
            this.key = key;
            this.id = id;
            this.can = can;
        }
    }

    /** The ways to a TV other than Luch's own a show may take, and the one picked by hand (null: automatic). */
    static final class Choice {
        final List<OtherTv> ways;
        final String picked;

        Choice(List<OtherTv> ways, String picked) {
            this.ways = ways;
            this.picked = picked;
        }
    }

    /**
     * The way a kind and id name: an id starting "web-" is a browser with Luch's web receiver, kind "miracast" with
     * {@code via} "mice" or an id starting "mice:" is Miracast over the network; null for a kind not known here.
     */
    static String of(String kind, String id, String via) {
        if (id != null && id.startsWith("web-")) return "browser";
        if ("miracast".equals(kind) && ("mice".equals(via) || (id != null && id.startsWith("mice:")))) return "mice";
        return ALL.contains(kind) ? kind : null;
    }

    /**
     * Whether the phone shows its screen on the other TVs' ways (Miracast on the network and over Wi-Fi Direct, DLNA
     * as a live stream: MiracastMice, MiracastDirect, DlnaScreen). ScreenCapture drives them; the DLNA row and the Miracast note say "screen".
     */
    static final boolean OTHER_SCREEN = true;

    /** What a way can do when the list does not say (as luchd's {@code Kind::can}). */
    static List<String> can(String way) {
        switch (way) {
            case "luch": return Arrays.asList("mirror", "media", "photo", "doc", "apps", "volume", "subs", "rate", "audio");
            case "cast": return Arrays.asList("mirror", "media", "photo", "doc", "volume", "subs", "rate", "audio");
            case "miracast":
            case "mice": return Collections.singletonList("mirror");
            // An Apple TV's; a speaker's row says audio and volume itself, with "screen": false.
            case "airplay": return Arrays.asList("mirror", "media", "photo", "doc", "audio", "volume", "rate");
            // luchd's web receiver shows the screen and plays its sound, no files.
            case "browser": return Arrays.asList("mirror", "audio");
            case "dlna": return Arrays.asList("media", "photo", "doc", "volume", "subs");
            default: return Collections.emptyList();
        }
    }

    /** The screen's delay at worst (ms), ways.json "screen_ms": what "fast" is told by (Luch only). */
    static int screenMs(String way) {
        switch (way) {
            case "luch": return 40;
            case "cast":
            case "miracast":
            case "mice": return 250;
            case "airplay": return 300;
            case "browser": return 400;
            default: return 4000;
        }
    }

    /**
     * The ways to a receiver the phone found: Luch's own, then the TV's other ways found at its address (OtherTvs
     * .beside), or the browser for a web receiver; for a TV without Luch (OtherTvs) the ways the phone found to it, as
     * the phone uses them.
     */
    static List<Way> forReceiver(Luch.Receiver r) {
        if (OtherTvs.isOther(r.id)) {
            OtherTvs.Row row = OtherTvs.row(r.id, Luch.receivers());
            if (row != null) return row.asWays();
            // gone from the list a moment ago: its way, able to do nothing now (not Luch's, which would offer the screen)
            String way = r.id.substring(0, r.id.indexOf(':'));
            return Collections.singletonList(new Way(way, r.id, Collections.<String>emptyList()));
        }
        if ("browser".equals(of("luch", r.id, null))) return Collections.singletonList(new Way("browser", r.id, can("browser")));
        return ofLuch(r, OtherTvs.beside(r));
    }

    /** A Luch receiver's ways: Luch's own first, then {@code beside} (its TV's other ways, best first) as the phone uses them. */
    static List<Way> ofLuch(Luch.Receiver r, List<OtherTv> beside) {
        List<Way> out = new ArrayList<>();
        out.add(new Way("luch", r.id, can("luch")));
        for (OtherTv t : beside) out.add(t.asWay());
        return out;
    }

    /**
     * A row's badges: "fast" when the screen shows within 50 ms (Luch, not a browser), "mirror", "media" (or photos), "audio" when sound is
     * all it takes, "speaker" when the device has no screen.
     */
    static List<String> badges(Way w, boolean screen) {
        List<String> out = new ArrayList<>();
        if (screenMs(w.key) <= 50) out.add("fast");
        boolean mirror = w.can.contains("mirror"), media = w.can.contains("media") || w.can.contains("photo");
        if (mirror) out.add("mirror");
        if (media) out.add("media");
        if (w.can.contains("audio") && !mirror && !media) out.add("audio");
        if (!screen) out.add("speaker");
        return out;
    }

    /** The way used without asking: the one picked by hand if the TV still has it, else the best. */
    static Way chosen(List<Way> ways, String picked) {
        if (picked != null) for (Way w : ways) if (w.key.equals(picked)) return w;
        Way best = null;
        for (Way w : ways) if (best == null || rank(w) < rank(best)) best = w;
        return best;
    }

    /**
     * The way a show of {@code need} (a plan's mode: "media", "photo", "doc", "mirror"; "apps" for a YouTube link)
     * takes: the one picked by hand when it does that, else the best way that does (as the Mac's WayPicks and luchd's
     * pick: AirPlay picked on a Luch TV plays its videos, the photos it shows none of go by Luch); when no way does it,
     * the one it would take, whose failure says why.
     */
    static Way forShow(List<Way> ways, String picked, String need) {
        if (picked != null) for (Way w : ways) if (w.key.equals(picked) && takes(w, need)) return w;
        Way best = null;
        for (Way w : ways) if (takes(w, need) && (best == null || rank(w, need) < rank(best, need))) best = w;
        return best != null ? best : chosen(ways, picked);
    }

    /** Whether way {@code w} does {@code need} (null: anything; "photo+media": each of them, as a gallery needs). */
    static boolean takes(Way w, String need) {
        if (need == null) return true;
        for (String n : need.split("\\+")) if (!w.can.contains(n)) return false;
        return true;
    }

    /** What any of a TV's ways does: what its row offers (its screen by Luch when AirPlay was picked for its videos). */
    static List<String> canAny(List<Way> ways) {
        List<String> out = new ArrayList<>();
        for (Way w : ways) for (String c : w.can) if (!out.contains(c)) out.add(c);
        return out;
    }

    /**
     * A way's place in {@link #ALL}; an AirPlay way that cannot show the screen (the phone's: AirPlay 1's /play alone)
     * comes after DLNA, as luchd ranks an AirPlay way without its media after DLNA: /play tells little of what plays.
     */
    private static int rank(Way w) {
        return rank(w, null);
    }

    /**
     * As {@link #rank(Way)} for a show of {@code need}: AirPlay's place among the ways (above DLNA) only for the screen
     * (ScreenSinks: AirPlayScreen); for files it stays after DLNA, as before the phone mirrored to it.
     */
    private static int rank(Way w, String need) {
        boolean screen = "mirror".equals(need);
        // files over Miracast are made into the screen stream on the phone (ScreenPlay): only when no other way does
        // them, or picked by hand
        if (!screen && ("mice".equals(w.key) || "miracast".equals(w.key))) return ALL.size() + 1 + place(w.key);
        if ("airplay".equals(w.key) && !(screen && w.can.contains("mirror"))) return ALL.size();
        return place(w.key);
    }

    /**
     * A way's place in {@link #ALL}, Miracast's two ways the other way round: on the network (MS-MICE) before Wi-Fi
     * Direct, which takes the phone's Wi-Fi while it shows, as luchd tries a sink's MICE first. ALL's order is the
     * lists' (luch-parity ways.json) and stays.
     */
    private static int place(String key) {
        if ("mice".equals(key)) return ALL.indexOf("miracast");
        // Wi-Fi Direct from a phone is unproven on real TVs and takes its Wi-Fi: last, picked by hand until it is
        if ("miracast".equals(key)) return ALL.size();
        return ALL.indexOf(key);
    }

    /** Where way {@code key} stands for the screen (lower is better): Luch, Cast, Miracast on the network (MICE), AirPlay, browser, DLNA, then Miracast over Wi-Fi Direct. */
    static int screenRank(String key) {
        return rank(new Way(key, "", Collections.singletonList("mirror")), "mirror");
    }

    /** Whose line to show: a way that cannot show the screen here says what it does instead, where it has words. */
    static boolean saysNoMirror(Way w) {
        return !w.can.contains("mirror") && ("cast".equals(w.key) || "airplay".equals(w.key));
    }

    static int icon(String way) {
        switch (way) {
            case "luch": return R.drawable.ic_way_luch;
            case "cast": return R.drawable.ic_way_cast;
            case "miracast": return R.drawable.ic_way_miracast;
            case "mice": return R.drawable.ic_way_mice;
            case "airplay": return R.drawable.ic_way_airplay;
            case "browser": return R.drawable.ic_way_browser;
            default: return R.drawable.ic_way_dlna;
        }
    }

    static int badgeIcon(String badge) {
        switch (badge) {
            case "fast": return R.drawable.ic_badge_fast;
            case "mirror": return R.drawable.ic_badge_mirror;
            case "media": return R.drawable.ic_badge_media;
            case "audio": return R.drawable.ic_badge_audio;
            default: return R.drawable.ic_badge_speaker;
        }
    }

    static int name(String way) {
        switch (way) {
            case "luch": return R.string.way_luch_name;
            case "cast": return R.string.way_cast_name;
            case "miracast": return R.string.way_miracast_name;
            case "mice": return R.string.way_mice_name;
            case "airplay": return R.string.way_airplay_name;
            case "browser": return R.string.way_browser_name;
            default: return R.string.way_dlna_name;
        }
    }

    /**
     * The way's one line. One that cannot show the phone's screen says what it does here: Cast its videos and photos;
     * AirPlay its videos and video links, photos too where the TV shows them (a paired TV, PUT /photo; an AirPlay 1
     * TV such as XGIMI's takes /play alone), the computers' "this computer's sound" only for a speaker; DLNA its
     * videos and photos (the phone sends no screen to it).
     */
    static int line(Way w) {
        if ("dlna".equals(w.key)) return w.can.contains("mirror") ? R.string.way_dlna_line : R.string.way_dlna_line_no_mirror;
        if (saysNoMirror(w)) {
            if ("cast".equals(w.key)) return R.string.way_cast_line_no_mirror;
            if (w.can.contains("photo")) return R.string.way_airplay_line_no_mirror_photo;
            if (w.can.contains("media")) return R.string.way_airplay_line_no_mirror_media;
            return R.string.way_airplay_line_no_mirror;
        }
        switch (w.key) {
            case "luch": return R.string.way_luch_line;
            case "cast": return R.string.way_cast_line;
            case "miracast": return R.string.way_miracast_line;
            case "mice": return R.string.way_mice_line;
            case "airplay": return R.string.way_airplay_line;
            case "browser": return R.string.way_browser_line;
            default: return R.string.way_dlna_line;
        }
    }

    static int badgeName(String badge) {
        switch (badge) {
            case "fast": return R.string.badge_fast_name;
            case "mirror": return R.string.badge_mirror_name;
            case "media": return R.string.badge_media_name;
            case "audio": return R.string.badge_audio_name;
            default: return R.string.badge_speaker_name;
        }
    }

    /** The way's colour (ways.json "color"), for its icon. */
    static int color(String way) {
        switch (way) {
            case "luch": return 0xFFE8772E;
            case "cast": return 0xFF2F6FDB;
            case "miracast": return 0xFF1F9468;
            case "mice": return 0xFF178A94;
            case "airplay": return 0xFF5E6472;
            case "browser": return 0xFF7A55CF;
            default: return 0xFFA0662B;
        }
    }
}
