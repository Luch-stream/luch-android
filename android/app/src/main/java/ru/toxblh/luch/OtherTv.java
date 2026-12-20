// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One way to a TV without Luch, as discovery found it: a Google Cast device (mDNS {@code _googlecast._tcp}), a DLNA
 * renderer (SSDP, then its description), an AirPlay receiver (mDNS {@code _airplay._tcp}), a Miracast sink on the
 * network (MS-MICE, mDNS {@code _display._tcp}) or a Miracast screen over Wi-Fi Direct (the refresh's search,
 * WfdScout). Its id is the way and the device's own id ("cast:…", "dlna:…", "airplay:…", "mice:…", "miracast:…"), so
 * it stays the same across addresses and restarts. Plain Java: made from what an announcement says, in the app and in tests alike.
 */
final class OtherTv {
    static final String CAST = "cast", DLNA = "dlna", AIRPLAY = "airplay", MICE = "mice", MIRACAST = "miracast";
    /** MS-MICE's port when the announcement names none. */
    static final int MICE_PORT = 7250;

    final String way, id, name, model, address;
    final int port;
    /** DLNA: the AVTransport and RenderingControl control URLs and service types (rendering null when it has none). */
    final String avTransport, avType, rendering, renderingType;
    /** DLNA: the ConnectionManager's control URL and type (GetProtocolInfo: what it plays); null when it has none. */
    String connectionManager, connectionManagerType;
    /** AirPlay: the feature bits of its TXT {@code features} (two 32-bit words). */
    final long features;
    /**
     * AirPlay: its TXT {@code flags} (status: 0x8 a code, 0x80 a password, 0x200 a one-time pairing), {@code manufacturer}
     * (the code's hint), and {@code acl} 1 (its Home lets only the people of the home use it).
     */
    long statusFlags;
    String manufacturer = "";
    boolean homeOnly;
    /** AirPlay: the port of its {@code _raop._tcp} announcement when heard (the old way's RTSP), else 0. */
    int raopPort;
    /** Miracast over Wi-Fi Direct: the TV's Wi-Fi Direct device address (it has no IP address before a group). */
    String p2pAddress;

    private OtherTv(String way, String id, String name, String model, String address, int port, String avTransport,
                    String avType, String rendering, String renderingType, long features) {
        this.way = way;
        this.id = id;
        this.name = name;
        this.model = model;
        this.address = address;
        this.port = port;
        this.avTransport = avTransport;
        this.avType = avType;
        this.rendering = rendering;
        this.renderingType = renderingType;
        this.features = features;
    }

    /** A Cast device from its TXT ({@code id}, {@code fn} its name, {@code md} its model); null without an id. */
    static OtherTv cast(Map<String, String> txt, String instance, String address, int port) {
        String id = txt.get("id");
        if (id == null || id.isEmpty()) return null;
        // "ca" bit 0: the device has a screen (speakers and speaker groups have not), as luchd reads it
        try {
            if (txt.get("ca") != null && (Long.parseLong(txt.get("ca").trim()) & 1) == 0) return null;
        } catch (NumberFormatException unreadable) {
            // taken as a screen, as when it is missing
        }
        String name = txt.get("fn");
        return new OtherTv(CAST, "cast:" + id, name == null || name.isEmpty() ? instance : name, orEmpty(txt.get("md")),
                address, port, null, null, null, null, 0);
    }

    /**
     * An AirPlay receiver from its {@code _airplay._tcp} TXT ({@code deviceid}, {@code features}, {@code model}); null
     * without a device id, or for one that plays no video by link (no feature bit 0: a speaker).
     */
    static OtherTv airplay(Map<String, String> txt, String instance, String address, int port) {
        String device = txt.get("deviceid");
        if (device == null || device.isEmpty()) return null;
        long f = features(orEmpty(txt.get("features")));
        if (!bit(f, F_VIDEO)) return null;
        OtherTv tv = new OtherTv(AIRPLAY, "airplay:" + device.toLowerCase(Locale.ROOT), instance,
                orEmpty(txt.get("model")), address, port, null, null, null, null, f);
        tv.statusFlags = word(orEmpty(txt.get("flags")));
        tv.manufacturer = orEmpty(txt.get("manufacturer"));
        tv.homeOnly = "1".equals(orEmpty(txt.get("acl")).trim());
        return tv;
    }

    /**
     * The device id in a {@code _raop._tcp} instance name ({@code "AABBCC001122@Living room TV"}, or the id with colons) as the AirPlay TXT's
     * {@code deviceid} reads, lower case ({@code "aa:bb:cc:00:11:22"}); null for a name without one.
     */
    static String raopDevice(String instance) {
        if (instance == null) return null;
        int at = instance.indexOf('@');
        if (at < 0) return null;
        // "AABBCC001122@…", or with colons or dashes as XGIMI's receiver names it ("8A:0F:5A:41:CE:5E@…")
        String hex = instance.substring(0, at);
        if (hex.matches("[0-9A-Fa-f]{2}([:-][0-9A-Fa-f]{2}){5}")) hex = hex.replaceAll("[:-]", "");
        if (!hex.matches("[0-9A-Fa-f]{12}")) return null;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) b.append(':');
            b.append(hex, i, i + 2);
        }
        return b.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * A Miracast sink on the network from its {@code _display._tcp} announcement, as luchd's wfd::mice::device: the
     * instance name is its name, {@code container_id} its stable id (MS-MICE 3.1.3; braces dropped, lower case); one
     * without a container id is known by its name and address. Null without an address.
     */
    static OtherTv mice(Map<String, String> txt, String instance, String address, int port) {
        if (address == null || address.isEmpty()) return null;
        String name = instance == null || instance.isEmpty() ? "Miracast" : instance;
        String c = orEmpty(txt.get("container_id")).trim();
        while (c.startsWith("{")) c = c.substring(1);
        while (c.endsWith("}")) c = c.substring(0, c.length() - 1);
        String key = c.isEmpty() ? name + "@" + address : c.toLowerCase(Locale.ROOT);
        return new OtherTv(MICE, "mice:" + key, name, "Miracast", address, port <= 0 ? MICE_PORT : port, null, null,
                null, null, 0);
    }

    /**
     * A Miracast screen the Wi-Fi Direct search found ({@link Wfd.Listing#SINK} or {@code POSSIBLE}); null for one that
     * is no screen or has no name or device address. Its address is empty: it has none until a group is made.
     */
    static OtherTv direct(Wfd.Peer p) {
        if (p == null || p.listing() == Wfd.Listing.NO || p.name.trim().isEmpty() || p.address == null
                || p.address.isEmpty()) {
            return null;
        }
        OtherTv tv = new OtherTv(MIRACAST, "miracast:" + p.address.toLowerCase(Locale.ROOT), p.name.trim(), "Miracast",
                "", 0, null, null, null, null, 0);
        tv.p2pAddress = p.address;
        return tv;
    }

    /**
     * A DLNA renderer from its description at {@code location}: its control URLs made absolute (against URLBase, else
     * the location); null for a device that has no AVTransport, no UDN, or no address in its location.
     */
    static OtherTv dlna(String location, String desc) {
        String base = TvXml.text(desc, "URLBase");
        if (base == null || !base.startsWith("http")) base = location;
        String av = null, avType = null, rc = null, rcType = null, cm = null, cmType = null;
        for (String s : TvXml.all(desc, "service")) {
            String ty = orEmpty(TvXml.text(s, "serviceType"));
            String url = TvXml.text(s, "controlURL");
            if (url == null) continue;
            if (ty.startsWith(Dlna.AV_TRANSPORT) && av == null) {
                av = resolve(base, url);
                avType = ty;
            } else if (ty.startsWith(Dlna.RENDERING) && rc == null) {
                rc = resolve(base, url);
                rcType = ty;
            } else if (ty.startsWith(Dlna.CONNECTION_MANAGER) && cm == null) {
                cm = resolve(base, url);
                cmType = ty;
            }
        }
        String udn = TvXml.text(desc, "UDN");
        String host = host(location);
        if (av == null || udn == null || host == null) return null;
        String name = TvXml.text(desc, "friendlyName");
        String model = (orEmpty(TvXml.text(desc, "manufacturer")) + " " + orEmpty(TvXml.text(desc, "modelName"))).trim();
        OtherTv tv = new OtherTv(DLNA, "dlna:" + (udn.startsWith("uuid:") ? udn.substring(5) : udn),
                name == null || name.isEmpty() ? "TV" : name, model, host, port(location), av, avType, rc, rcType, 0);
        tv.connectionManager = cm;
        tv.connectionManagerType = cmType;
        return tv;
    }

    /**
     * What the phone does over this way: its screen where a ScreenSink takes this TV (ScreenSinks), media by link
     * everywhere, photos where the way shows a picture by link.
     */
    List<String> can() {
        List<String> files = files();
        if (!ScreenSinks.takes(this)) return files;
        List<String> out = new java.util.ArrayList<>();
        out.add("mirror");
        out.addAll(files);
        return out;
    }

    private List<String> files() {
        switch (way) {
            // a presentation ("doc") as its pages made into pictures on the phone, shown as photos (luchd's album)
            case CAST: return Arrays.asList("media", "photo", "doc", "volume");
            case DLNA: return Arrays.asList("media", "photo", "doc", "volume");
            // Videos and sound by link: the play queue of a paired AirPlay 2 TV, else AirPlay 1's /play. Photos as a
            // JPEG's bytes (PUT /photo) on a paired TV that says it shows them (feature 1); without it a photo is
            // mirrored as a still (AirPlayStills) where the TV mirrors and the phone has a still encoder.
            case AIRPLAY: return homekit() && bit(features, F_PHOTO) || AirPlayStills.possible(this, features)
                    ? Arrays.asList("media", "photo", "doc") : Collections.singletonList("media");
            // Miracast: files made into the screen stream on the phone (ScreenPlay): pictures as stills, a video or a
            // sound decoded here and encoded again; ranked after every other way for files (Ways)
            case MICE:
            case MIRACAST: {
                if (!ScreenSinks.takes(this)) return Collections.emptyList();
                List<String> out = new java.util.ArrayList<>();
                if (ScreenPlay.media != null) out.add("media");
                if (ScreenStills.possible()) {
                    out.add("photo");
                    out.add("doc");
                }
                return out;
            }
            default: return Collections.emptyList();
        }
    }

    /** The picture types the TV is known to show as they are; others go as a JPEG made on the phone (ImageTypes). */
    List<String> imageTypes() {
        if (CAST.equals(way)) return Arrays.asList(ImageTypes.ALWAYS);
        // AirPlay's /photo takes a JPEG alone; a still on the screen stream is made from a JPEG
        return AIRPLAY.equals(way) || MICE.equals(way) || MIRACAST.equals(way) ? Collections.singletonList("image/jpeg") : Arrays.asList("image/jpeg", "image/png");
    }

    /** The way as the TVs list and "Other ways…" show it. */
    Ways.Way asWay() {
        return new Ways.Way(way, id, can());
    }

    Luch.Receiver receiver() {
        return new Luch.Receiver(id, name, model, address, port, "", 0);
    }

    // ---- AirPlay's feature bits (luch-linux airplay/mod.rs) ----

    static final int F_VIDEO = 0, F_PHOTO = 1, F_SCREEN = 7, F_FAIRPLAY = 14, F_THIRD_PARTY = 26, F_VIDEO_V2 = 49,
            F_THIRD_PARTY_TV = 51;
    private static final int[] HOMEKIT = {38, 43, 46, 48};

    /** Status flags (TXT {@code flags}, /info's {@code statusFlags}), as OwnTone's airplay_status_flags. */
    static final long SF_PIN = 1 << 3, SF_PASSWORD = 1 << 7, SF_ONE_TIME_PAIRING = 1 << 9, SF_BUSY = 1 << 17;

    /** A TV of another maker than Apple (a TV's AirPlay SDK): it pairs with {@code X-Apple-HKP: 3} only. */
    static boolean thirdParty(long f) {
        return bit(f, F_THIRD_PARTY) || bit(f, F_THIRD_PARTY_TV);
    }

    /** How many digits its code likely has, for the field's hint (AirPlayCodes.hint). */
    Integer codeHint() {
        return AirPlayCodes.hint(model, manufacturer, thirdParty(features));
    }

    /** "0x4A7FCFD5,0x38174FDE": the low word, then the high one. */
    static long features(String s) {
        String[] parts = s.split(",");
        return word(parts[0]) | (parts.length > 1 ? word(parts[1]) << 32 : 0);
    }

    private static long word(String w) {
        String t = w.trim().toLowerCase(Locale.ROOT);
        if (t.startsWith("0x")) t = t.substring(2);
        try {
            return Long.parseLong(t, 16) & 0xFFFFFFFFL;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static boolean bit(long f, int b) {
        return (f >>> b & 1) == 1;
    }

    /** It pairs the HomeKit way (AirPlay 2): a paired, sealed connection first (AirPlayPlay). */
    boolean homekit() {
        for (int b : HOMEKIT) if (bit(features, b)) return true;
        return false;
    }

    // ---- links ----

    /** {@code url} against {@code base}: absolute as it is, "/path" on base's host, "path" next to base's path. */
    static String resolve(String base, String url) {
        if (url.startsWith("http://") || url.startsWith("https://")) return url;
        int scheme = base.indexOf("://");
        int slash = scheme < 0 ? -1 : base.indexOf('/', scheme + 3);
        String origin = slash < 0 ? base : base.substring(0, slash);
        if (url.startsWith("/")) return origin + url;
        String path = slash < 0 ? "/" : base.substring(slash);
        return origin + path.substring(0, path.lastIndexOf('/') + 1) + url;
    }

    /** The host of an http link, IPv6 without its brackets; null when there is none. */
    static String host(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) return null;
        String rest = url.substring(scheme + 3);
        int slash = rest.indexOf('/');
        String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            return close < 0 ? null : hostPort.substring(1, close);
        }
        int colon = hostPort.lastIndexOf(':');
        String h = colon < 0 ? hostPort : hostPort.substring(0, colon);
        return h.isEmpty() ? null : h;
    }

    static int port(String url) {
        int scheme = url.indexOf("://");
        String rest = scheme < 0 ? url : url.substring(scheme + 3);
        int slash = rest.indexOf('/');
        String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        int colon = hostPort.lastIndexOf(':');
        if (colon < 0 || hostPort.lastIndexOf(']') > colon) return url.startsWith("https") ? 443 : 80;
        try {
            return Integer.parseInt(hostPort.substring(colon + 1));
        } catch (NumberFormatException e) {
            return 80;
        }
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof OtherTv)) return false;
        OtherTv t = (OtherTv) o;
        return id.equals(t.id) && name.equals(t.name) && address.equals(t.address) && port == t.port
                && java.util.Objects.equals(avTransport, t.avTransport) && features == t.features
                && statusFlags == t.statusFlags;
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }
}
