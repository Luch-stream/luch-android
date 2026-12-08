// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The TVs without Luch the phone found (OtherDiscovery), and how they are listed: the ways at one address are one TV
 * with several ways, best first; a TV that also runs Luch is listed once, as Luch (its receiver does everything the
 * others do, faster). As luchd's {@code tv::group}. Plain Java: the registry, the grouping and the choice of a way.
 */
final class OtherTvs {
    /**
     * The phone's order for what it does on these TVs (media and photos): Cast tells what plays and turns a photo by a
     * LOAD; DLNA tells its state when polled; AirPlay 1's /play tells little or nothing on many TVs, so it comes last,
     * as luchd ranks an AirPlay way it uses only for /play after DLNA.
     */
    static final List<String> ORDER = Collections.unmodifiableList(Arrays.asList(
            OtherTv.CAST, OtherTv.DLNA, OtherTv.AIRPLAY));

    private OtherTvs() {
    }

    /** One TV as the lists show it: its row (id, name and address of its best way) and its ways, best first. */
    static final class Row {
        final Luch.Receiver receiver;
        final List<OtherTv> ways;

        Row(List<OtherTv> ways) {
            this.ways = Collections.unmodifiableList(ways);
            this.receiver = ways.get(0).receiver();
        }

        /** The way picked by hand ("Other ways…") if the TV still has it, else the best. */
        OtherTv way(String picked) {
            if (picked != null) for (OtherTv t : ways) if (t.way.equals(picked)) return t;
            return ways.get(0);
        }

        /** The way that tells the TV's volume: Cast's status, else DLNA's RenderingControl; null when none does. */
        OtherTv levels() {
            for (OtherTv t : ways) if (OtherTv.CAST.equals(t.way)) return t;
            for (OtherTv t : ways) if (OtherTv.DLNA.equals(t.way) && t.rendering != null) return t;
            return null;
        }

        List<Ways.Way> asWays() {
            List<Ways.Way> out = new ArrayList<>();
            for (OtherTv t : ways) out.add(t.asWay());
            return out;
        }
    }

    /**
     * The rows for {@code found}: grouped by address, each way once (a device seen twice, on IPv6 and IPv4, keeps its
     * IPv4 sighting), none at an address a Luch receiver ({@code luch}) has. In the order first found.
     */
    static List<Row> rows(List<OtherTv> found, List<Luch.Receiver> luch) {
        Map<String, OtherTv> byId = new LinkedHashMap<>();
        for (OtherTv t : found) {
            OtherTv seen = byId.get(t.id);
            if (seen == null || (!ipv4(seen.address) && ipv4(t.address))) byId.put(t.id, t);
        }
        List<String> luchAt = new ArrayList<>();
        for (Luch.Receiver r : luch) luchAt.add(r.address);
        Map<String, List<OtherTv>> byAddress = new LinkedHashMap<>();
        for (OtherTv t : byId.values()) {
            if (luchAt.contains(t.address)) continue;
            List<OtherTv> ways = byAddress.get(t.address);
            if (ways == null) byAddress.put(t.address, ways = new ArrayList<>());
            boolean sameWay = false;
            for (OtherTv w : ways) sameWay |= w.way.equals(t.way);
            if (!sameWay) ways.add(t);
        }
        List<Row> out = new ArrayList<>();
        for (List<OtherTv> ways : byAddress.values()) {
            Collections.sort(ways, (a, b) -> ORDER.indexOf(a.way) - ORDER.indexOf(b.way));
            out.add(new Row(ways));
        }
        return out;
    }

    private static boolean ipv4(String a) {
        return a != null && a.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    // ---- what the phone found, while it looks ----

    /** Keyed by where it was found (an mDNS service name, an SSDP USN), as a find and its loss name it. */
    private static final Map<String, OtherTv> FOUND = new LinkedHashMap<>();
    /** Told when the list changed (the app: Luch's listeners, which every list of TVs follows). */
    static volatile Runnable changed;

    static void found(String key, OtherTv t) {
        boolean differs;
        synchronized (FOUND) {
            differs = !t.equals(FOUND.put(key, t));
        }
        if (differs) tell();
    }

    static void gone(String key) {
        boolean differs;
        synchronized (FOUND) {
            differs = FOUND.remove(key) != null;
        }
        if (differs) tell();
    }

    /** Everything found under keys starting with {@code prefix} leaves the list (a look that stopped forgets its own). */
    static void goneAll(String prefix) {
        boolean differs = false;
        synchronized (FOUND) {
            for (java.util.Iterator<String> i = FOUND.keySet().iterator(); i.hasNext(); ) {
                if (i.next().startsWith(prefix)) {
                    i.remove();
                    differs = true;
                }
            }
        }
        if (differs) tell();
    }

    static List<OtherTv> found() {
        synchronized (FOUND) {
            return new ArrayList<>(FOUND.values());
        }
    }

    /** The rows now, beside the Luch receivers the phone knows. */
    static List<Row> rows(List<Luch.Receiver> luch) {
        return rows(found(), luch);
    }

    /** The TVs the lists show: the Luch receivers, then the TVs without Luch. */
    static List<Luch.Receiver> listed(List<Luch.Receiver> luch) {
        List<Luch.Receiver> out = new ArrayList<>(luch);
        for (Row r : rows(luch)) out.add(r.receiver);
        return out;
    }

    /** The way a show to row {@code id} takes now ({@code picked}: chosen by hand in "Other ways…"), or null. */
    static OtherTv chosen(String id, String picked, List<Luch.Receiver> luch) {
        Row r = row(id, luch);
        return r == null ? null : r.way(picked);
    }

    /** The row whose id (any of its ways' ids) is {@code id} now, or null. */
    static Row row(String id, List<Luch.Receiver> luch) {
        for (Row r : rows(luch)) for (OtherTv t : r.ways) if (t.id.equals(id)) return r;
        return null;
    }

    /** Whether {@code id} names a TV without Luch (by its way's prefix). */
    static boolean isOther(String id) {
        return id != null && (id.startsWith("cast:") || id.startsWith("dlna:") || id.startsWith("airplay:"));
    }

    private static void tell() {
        Runnable r = changed;
        if (r != null) r.run();
    }
}
