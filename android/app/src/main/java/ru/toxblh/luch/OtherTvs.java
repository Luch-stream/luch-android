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
 * others do, faster), its other ways kept as its ways beside Luch ({@link #beside}: "Other ways…" offers them, Luch
 * stays the automatic one). As luchd's {@code tv::group}. Plain Java: the registry, the grouping and the choice of a
 * way.
 */
final class OtherTvs {
    /**
     * The phone's order for what it does on these TVs (media and photos): Cast tells what plays and turns a photo by a
     * LOAD; DLNA tells its state when polled; AirPlay 1's /play tells little or nothing on many TVs, so it comes last,
     * as luchd ranks an AirPlay way it uses only for /play after DLNA. Miracast (on the network, then over Wi-Fi
     * Direct) shows the screen alone, so it comes last, as luchd's rank puts it: a row is named by a way that plays
     * files. The screen's own order is Ways' (ScreenSinks.pick).
     */
    static final List<String> ORDER = Collections.unmodifiableList(Arrays.asList(
            OtherTv.CAST, OtherTv.DLNA, OtherTv.AIRPLAY, OtherTv.MICE, OtherTv.MIRACAST));

    private OtherTvs() {
    }

    /**
     * One TV as the lists show it: its row (name and address of its best way, the id of the way found first, which
     * stays as better ways turn up: the way picked by hand, the last TV and the levels are kept by it) and its ways,
     * best first.
     */
    static final class Row {
        final Luch.Receiver receiver;
        final List<OtherTv> ways;

        Row(List<OtherTv> ways, OtherTv first) {
            this.ways = Collections.unmodifiableList(ways);
            OtherTv best = ways.get(0);
            this.receiver = new Luch.Receiver(first.id, best.name, best.model, best.address, best.port, "", 0);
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
     * IPv4 sighting), none at an address a Luch receiver ({@code luch}) has. A TV's Miracast found alone (over Wi-Fi
     * Direct, which has no address; or on the network at an address of its own) joins the one row of the same name
     * ({@link #mergeByName}), and is left out when a Luch receiver has that name. In the order first found.
     */
    static List<Row> rows(List<OtherTv> found, List<Luch.Receiver> luch) {
        // addresses compared as addresses: spelling and a link-local zone left out
        List<String> luchAt = new ArrayList<>(), luchNames = new ArrayList<>();
        for (Luch.Receiver r : luch) {
            luchAt.add(key(r.address));
            luchNames.add(norm(r.name));
        }
        List<List<OtherTv>> groups = new ArrayList<>();
        for (Map.Entry<String, List<OtherTv>> e : byAddress(found).entrySet()) {
            if (!luchAt.contains(e.getKey())) groups.add(e.getValue());
        }
        List<Row> out = new ArrayList<>();
        for (List<OtherTv> ways : mergeByName(groups, luchNames)) {
            OtherTv first = ways.get(0);
            sort(ways);
            out.add(new Row(ways, first));
        }
        return out;
    }

    /** Whether a group holds Miracast alone: it may be another group's TV, found by another search. */
    private static boolean miracastOnly(List<OtherTv> ways) {
        for (OtherTv t : ways) if (!OtherTv.MICE.equals(t.way) && !OtherTv.MIRACAST.equals(t.way)) return false;
        return true;
    }

    /**
     * Each Miracast-only group joins the one other group whose first way has its name (as Wfd.unlisted matches a
     * Samsung's or an LG's Wi-Fi Direct name with its DLNA and AirPlay): two such groups, or none, leave it on its own;
     * a Luch receiver of that name hides it (Luch shows the screen there). A way the group has already is not added
     * twice.
     */
    static List<List<OtherTv>> mergeByName(List<List<OtherTv>> groups, List<String> luchNames) {
        List<List<OtherTv>> copies = new ArrayList<>(), others = new ArrayList<>();
        for (List<OtherTv> g : groups) {
            List<OtherTv> c = new ArrayList<>(g);
            copies.add(c);
            if (!miracastOnly(c)) others.add(c);
        }
        List<List<OtherTv>> out = new ArrayList<>();
        for (List<OtherTv> g : copies) {
            if (!miracastOnly(g)) {
                out.add(g);
                continue;
            }
            String name = norm(g.get(0).name);
            if (luchNames.contains(name)) continue;
            List<OtherTv> into = null;
            int matches = 0;
            for (List<OtherTv> o : others) {
                if (!norm(o.get(0).name).equals(name)) continue;
                matches++;
                into = o;
            }
            if (matches != 1) {
                out.add(g);
                continue;
            }
            for (OtherTv t : g) {
                boolean has = false;
                for (OtherTv w : into) has |= w.way.equals(t.way);
                if (!has) into.add(t);
            }
        }
        return out;
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * The ways {@code found} at the address of Luch receiver {@code r}: its TV's AirPlay, Cast and DLNA, best first,
     * each once; empty when it has none. Luch's row lists them after Luch's own way (Ways.forReceiver), as the Mac's
     * and luchd's groups do (luch-parity spec/ways.json).
     */
    static List<OtherTv> beside(Luch.Receiver r, List<OtherTv> found) {
        String k = key(r.address);
        List<OtherTv> ways = k == null ? null : byAddress(found).get(k);
        if (ways == null) return Collections.emptyList();
        sort(ways);
        return Collections.unmodifiableList(ways);
    }

    /** As above, from what the phone found now. */
    static List<OtherTv> beside(Luch.Receiver r) {
        return beside(r, found());
    }

    /**
     * {@code found} by address (as {@link #key}), each way once, a device seen on IPv6 and IPv4 kept by its IPv4. A
     * device announced again under another name (restarted on another port) is kept by its latest announcement: the
     * one before may never say goodbye.
     */
    private static Map<String, List<OtherTv>> byAddress(List<OtherTv> found) {
        Map<String, OtherTv> byId = new LinkedHashMap<>();
        for (OtherTv t : found) {
            OtherTv seen = byId.get(t.id);
            if (seen == null || ipv4(t.address) || !ipv4(seen.address)) byId.put(t.id, t);   // keeps its place
        }
        Map<String, List<OtherTv>> byAddress = new LinkedHashMap<>();
        for (OtherTv t : byId.values()) {
            String k = key(t.address);
            if (k == null) k = "id:" + t.id;
            List<OtherTv> ways = byAddress.get(k);
            if (ways == null) byAddress.put(k, ways = new ArrayList<>());
            boolean sameWay = false;
            for (OtherTv w : ways) sameWay |= w.way.equals(t.way);
            if (!sameWay) ways.add(t);
        }
        return byAddress;
    }

    private static void sort(List<OtherTv> ways) {
        Collections.sort(ways, (a, b) -> ORDER.indexOf(a.way) - ORDER.indexOf(b.way));
    }

    private static String key(String address) {
        if (address == null || address.isEmpty()) return null;   // no address (Wi-Fi Direct): a group of its own
        Address a = Address.parse(address);
        return a == null ? String.valueOf(address) : a.bare();
    }

    private static boolean ipv4(String a) {
        return a != null && a.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    // ---- the way to them ----

    /** Puts connections to TVs on the Wi‑Fi past a VPN, as Link's are (LanRoute); plain Java has none. */
    interface Lan {
        void bind(java.net.Socket s, java.net.InetAddress to);

        java.net.URLConnection open(java.net.URL url) throws java.io.IOException;
    }

    /** A Lan that also puts datagram sockets on the Wi‑Fi (the route a share link's address is read from). */
    interface DatagramLan extends Lan {
        void bind(java.net.DatagramSocket s, java.net.InetAddress to);
    }

    /** Set by the app (OtherDiscovery.lan); null in plain Java, where sockets go as the system routes them. */
    static volatile Lan lan;

    static void bind(java.net.Socket s, String host) {
        Lan l = lan;
        if (l == null) return;
        try {
            l.bind(s, java.net.InetAddress.getByName(host));
        } catch (java.io.IOException | RuntimeException ignored) {
            // routed as the system routes it
        }
    }

    static java.net.HttpURLConnection open(String url) throws java.io.IOException {
        java.net.URL u = new java.net.URL(url);
        Lan l = lan;
        return (java.net.HttpURLConnection) (l == null ? u.openConnection() : l.open(u));
    }

    // ---- what the phone found, while it looks ----

    /** Keyed by where it was found (an mDNS service name, an SSDP USN), as a find and its loss name it. */
    private static final Map<String, OtherTv> FOUND = new LinkedHashMap<>();
    /** When each key was first found (ms, nanoTime). */
    private static final Map<String, Long> SINCE = new java.util.HashMap<>();
    /**
     * A find is listed only this long after it came: the TV's Luch receiver (which hides it) or its better ways turn up
     * meanwhile, so a share with one TV around does not go at once by a way found a moment before Luch.
     */
    static final long SETTLE_MS = 1500;
    private static java.util.concurrent.ScheduledExecutorService later;
    /** Told when the list changed (the app: Luch's listeners, which every list of TVs follows). */
    static volatile Runnable changed;

    static void found(String key, OtherTv t) {
        boolean differs, fresh;
        RECHECK.seen(key);
        synchronized (FOUND) {
            Object[] raop = OtherTv.AIRPLAY.equals(t.way) ? RAOP.get(t.id) : null;
            if (raop != null && java.util.Objects.equals(key((String) raop[0]), key(t.address))) t.raopPort = (int) raop[1];
            differs = !t.equals(FOUND.put(key, t));
            SILENT.remove(key);
            fresh = !SINCE.containsKey(key);
            if (fresh) SINCE.put(key, now());
            if (fresh) {
                if (later == null) {
                    later = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread th = new Thread(r, "luch-other-tvs");
                        th.setDaemon(true);
                        return th;
                    });
                }
                later.schedule(OtherTvs::tell, SETTLE_MS + 50, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
        if (differs && !fresh) tell();
    }

    /** The _raop._tcp ports heard, by the AirPlay id of their device: its address and the port. */
    private static final Map<String, Object[]> RAOP = new java.util.HashMap<>();

    /**
     * A {@code _raop._tcp} announcement ({@code "<device id>@<name>"}): its port is the old way's RTSP port of the
     * AirPlay TV of that device id at that address (AirPlayLegacy.rtspPort), heard before it or after.
     */
    static void raop(String instance, String address, int port) {
        String device = OtherTv.raopDevice(instance);
        if (device == null || port <= 0 || address == null) return;
        String id = "airplay:" + device;
        synchronized (FOUND) {
            RAOP.put(id, new Object[] {address, port});
            for (OtherTv t : FOUND.values()) {
                if (t.id.equals(id) && java.util.Objects.equals(key(address), key(t.address))) t.raopPort = port;
            }
        }
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    static void gone(String key) {
        boolean differs;
        synchronized (FOUND) {
            differs = FOUND.remove(key) != null;
            SINCE.remove(key);
            SILENT.remove(key);
        }
        if (differs) tell();
    }

    // ---- TVs found by mDNS that went without a goodbye ----

    /** Whether a TV still answers (on the port it announced). */
    interface Answers {
        boolean answers(OtherTv t);
    }

    /** Asks in a row without an answer after which a TV leaves the list. */
    static final int SILENT_ROUNDS = 2;
    /**
     * A TCP connection to the announced port, within 2 s (on the Wi-Fi past a VPN, as the shows go). A Miracast sink's
     * MS-MICE port is not asked: a connection there starts a session (the sink waits for our name, and a strict one
     * gives up its listening on a connection that says nothing), so it stays until its goodbye.
     */
    static final Answers TCP_ANSWERS = t -> {
        if (t.address == null || t.address.isEmpty() || t.port <= 0) return true;   // nothing to ask: kept
        if (OtherTv.MICE.equals(t.way) || OtherTv.MIRACAST.equals(t.way)) return true;
        try (java.net.Socket s = new java.net.Socket()) {
            bind(s, t.address);
            s.connect(new java.net.InetSocketAddress(t.address, t.port), 2000);
            return true;
        } catch (java.io.IOException | RuntimeException e) {
            return false;
        }
    };
    /** Rounds in a row each key did not answer. */
    private static final Map<String, Integer> SILENT = new java.util.HashMap<>();

    /**
     * One round of asks for what was found under {@code prefix}: one silent {@link #SILENT_ROUNDS} rounds in a row
     * leaves. Android tells an mDNS service lost only on a goodbye (a TV unplugged or off the Wi-Fi says none), so a
     * Google Cast or AirPlay way stayed on its row; DLNA's renderers leave once silent for two searches (OtherDiscovery),
     * and luchd drops a TV Avahi lost once it answers no more. Blocking: not on the main thread.
     */
    static void answersRound(String prefix, Answers ask) {
        Map<String, OtherTv> now = new LinkedHashMap<>();
        synchronized (FOUND) {
            for (Map.Entry<String, OtherTv> e : FOUND.entrySet()) if (e.getKey().startsWith(prefix)) now.put(e.getKey(), e.getValue());
            SILENT.keySet().retainAll(FOUND.keySet());
        }
        List<String> leave = new ArrayList<>();
        for (Map.Entry<String, OtherTv> e : now.entrySet()) {
            boolean answered = ask.answers(e.getValue());
            synchronized (FOUND) {
                if (FOUND.get(e.getKey()) != e.getValue()) continue;   // found anew meanwhile
                if (answered) {
                    SILENT.remove(e.getKey());
                    continue;
                }
                Integer n = SILENT.get(e.getKey());
                int silent = n == null ? 1 : n + 1;
                SILENT.put(e.getKey(), silent);
                if (silent >= SILENT_ROUNDS) leave.add(e.getKey());
            }
        }
        for (String k : leave) gone(k);
    }

    // ---- a refresh (the pull on the TVs page, luch-parity spec/refresh.json) ----

    /** By source: "mdns" (Cast, AirPlay) and "ssdp" (DLNA), the part of the key before its colon. */
    private static final Recheck RECHECK = new Recheck(Recheck::prefix);

    /** A refresh begins: what is listed now leaves at its end unless heard from again ({@link #seen}, a find). */
    static void recheckBegin() {
        RECHECK.begin(keys());
    }

    /** Heard from again without anything new (an SSDP answer, an mDNS service found again). */
    static void seen(String key) {
        RECHECK.seen(key);
    }

    /** The refresh is over: what its sources that finished whole ({@code finished}: "mdns", "ssdp") did not hear leaves. */
    static void recheckEnd(java.util.Collection<String> finished) {
        boolean differs = false;
        synchronized (FOUND) {   // a find coming meanwhile is not dropped after it was heard
            for (String k : RECHECK.end(finished)) {
                differs |= FOUND.remove(k) != null;
                SINCE.remove(k);
            }
        }
        if (differs) tell();
    }

    /** The keys found, in order. */
    static List<String> keys() {
        synchronized (FOUND) {
            return new ArrayList<>(FOUND.keySet());
        }
    }

    /** Everything found under keys starting with {@code prefix} leaves the list (a look that stopped forgets its own). */
    static void goneAll(String prefix) {
        boolean differs = false;
        synchronized (FOUND) {
            if ("mdns:".startsWith(prefix)) RAOP.clear();
            for (java.util.Iterator<String> i = FOUND.keySet().iterator(); i.hasNext(); ) {
                String k = i.next();
                if (k.startsWith(prefix)) {
                    i.remove();
                    SINCE.remove(k);
                    differs = true;
                }
            }
        }
        if (differs) tell();
    }

    /** What was found, settled ({@link #SETTLE_MS}). */
    static List<OtherTv> found() {
        long now = now();
        List<OtherTv> out = new ArrayList<>();
        synchronized (FOUND) {
            for (Map.Entry<String, OtherTv> e : FOUND.entrySet()) {
                Long since = SINCE.get(e.getKey());
                if (since == null || now - since >= SETTLE_MS) out.add(e.getValue());
            }
        }
        return out;
    }

    /** The rows now, beside the Luch receivers the phone knows. */
    static List<Row> rows(List<Luch.Receiver> luch) {
        return rows(found(), luch);
    }

    /**
     * The Miracast screens the last Wi-Fi Direct search found ({@code peers}), kept under "wfd:" keys: what it found
     * comes (or stays), what it no longer lists leaves. Nothing searched: an empty list.
     */
    static void direct(List<Wfd.Peer> peers) {
        Map<String, OtherTv> now = new LinkedHashMap<>();
        for (Wfd.Peer p : peers) {
            OtherTv t = OtherTv.direct(p);
            if (t != null) now.put("wfd:" + t.id, t);
        }
        for (String k : keys()) if (k.startsWith("wfd:") && !now.containsKey(k)) gone(k);
        for (Map.Entry<String, OtherTv> e : now.entrySet()) found(e.getKey(), e.getValue());
    }

    /** The TVs to send files to (the gallery, the share sheet): as {@link #listed}, without those that only mirror. */
    static List<Luch.Receiver> listedForFiles(List<Luch.Receiver> luch) {
        List<Luch.Receiver> out = new ArrayList<>(luch);
        for (Row r : rows(luch)) {
            boolean files = false;
            // a Miracast TV takes files where the phone makes them into its screen stream (ScreenPlay)
            for (OtherTv t : r.ways) {
                files |= !OtherTv.MICE.equals(t.way) && !OtherTv.MIRACAST.equals(t.way) || t.can().contains("photo")
                        || t.can().contains("media");
            }
            if (files) out.add(r.receiver);
        }
        return out;
    }

    /**
     * The TVs this phone's screen can go to: the Luch receivers, then the TVs without Luch with a way a ScreenSink
     * takes (an office file opened here while the screen is shown, the share sheet's "Show screen").
     */
    static List<Luch.Receiver> listedForScreen(List<Luch.Receiver> luch) {
        List<Luch.Receiver> out = new ArrayList<>(luch);
        for (Row r : rows(luch)) {
            boolean screen = false;
            for (OtherTv t : r.ways) screen |= ScreenSinks.takes(t);
            if (screen) out.add(r.receiver);
        }
        return out;
    }

    /** The TVs the lists show: the Luch receivers, then the TVs without Luch. */
    static List<Luch.Receiver> listed(List<Luch.Receiver> luch) {
        List<Luch.Receiver> out = new ArrayList<>(luch);
        for (Row r : rows(luch)) out.add(r.receiver);
        return out;
    }

    /**
     * The ways to TV {@code to} other than Luch's own, now: its row's for a TV without Luch (empty when it is gone), the
     * ones at its address for a Luch receiver ({@link #beside}).
     */
    static List<OtherTv> waysTo(Luch.Receiver to, List<Luch.Receiver> luch) {
        if (!isOther(to.id)) return beside(to);
        Row r = row(to.id, luch);
        return r == null ? Collections.<OtherTv>emptyList() : r.ways;
    }

    /**
     * The way a show of {@code need} (Ways.forShow) takes to {@code to}, whose ways other than Luch's are {@code ways}
     * ({@link #waysTo}), {@code picked} by hand in "Other ways…" (or null): null for Luch's own (a Luch receiver whose
     * pick does not do it, or none picked), or a TV without Luch that has no way left.
     */
    static OtherTv forShow(Luch.Receiver to, List<OtherTv> ways, String picked, String need) {
        List<Ways.Way> all = new ArrayList<>();
        if (isOther(to.id)) for (OtherTv t : ways) all.add(t.asWay());
        else all = Ways.ofLuch(to, ways);
        Ways.Way w = all.isEmpty() ? null : Ways.forShow(all, picked, need);
        if (w != null) for (OtherTv t : ways) if (t.id.equals(w.id)) return t;
        return null;
    }

    /** The row whose id (any of its ways' ids) is {@code id} now, or null. */
    static Row row(String id, List<Luch.Receiver> luch) {
        for (Row r : rows(luch)) for (OtherTv t : r.ways) if (t.id.equals(id)) return r;
        return null;
    }

    /** Whether {@code id} names a TV without Luch (by its way's prefix). */
    static boolean isOther(String id) {
        return id != null && (id.startsWith("cast:") || id.startsWith("dlna:") || id.startsWith("airplay:")
                || id.startsWith("mice:") || id.startsWith("miracast:"));
    }

    private static void tell() {
        Runnable r = changed;
        if (r != null) r.run();
    }
}
