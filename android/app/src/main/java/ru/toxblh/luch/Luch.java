// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/** This receiver's identity and what it currently sees: senders connected to it and senders announced nearby. */
final class Luch {
    static final String TYPE_RECEIVER = "_luch._tcp";
    static final String TYPE_SENDER = "_luchsrc._tcp";
    static final int PORT = 47800;
    /** The plain port's protocol (PROTOCOL.md): what the TXT "v" says and what older senders speak. */
    static final int VERSION = 0;
    /** The TLS port's: pairing, pinned certificates and sealed media (PROTOCOL.md, section 3a). */
    static final int VERSION_TLS = 1;

    /** A sender, connected or only announced. */
    static final class Peer {
        final String id;
        final String name;
        final String address;
        /** Its ask port from the TXT "ask" (PROTOCOL.md 4n): where this TV may ask for its screen; 0 for none. */
        final int askPort;
        /**
         * Whether that port takes a request for the screen: the TXT "asks" lists what it takes ("report" alone on a
         * sender that only joins reports, 6d); without it, everything (4n, 6d).
         */
        final boolean screen;

        Peer(String id, String name, String address) {
            this(id, name, address, 0);
        }

        Peer(String id, String name, String address, int askPort) {
            this(id, name, address, askPort, true);
        }

        Peer(String id, String name, String address, int askPort, boolean screen) {
            this.id = id;
            this.name = name;
            this.address = address;
            this.askPort = askPort;
            this.screen = screen;
        }

        /** The TXT "asks": absent or listing "screen", the screen can be asked for. */
        static boolean asksScreen(String asks) {
            if (asks == null || asks.trim().isEmpty()) return true;
            for (String a : asks.split(",")) if (a.trim().equals("screen")) return true;
            return false;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Peer)) return false;
            Peer p = (Peer) o;
            return askPort == p.askPort && screen == p.screen && java.util.Objects.equals(id, p.id) && java.util.Objects.equals(name, p.name)
                    && java.util.Objects.equals(address, p.address);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(id, name, address, askPort, screen);
        }
    }

    /** A receiver announced nearby: where this device can show its screen. */
    static final class Receiver {
        final String id;
        final String name;
        final String model;
        /** The first of {@link #addresses}: where it is said to be, what a show's links and logs name. */
        final String address;
        /**
         * Every address of it worth trying, in the order tried (Address.order, PROTOCOL.md 2): the connect races them
         * (Link.race), so one that refuses never drops the receiver. Never empty: {@link #address} alone at least.
         */
        final java.util.List<String> addresses;
        final int port;
        final String codecs;
        /** Its TLS port from the TXT record ("tls", PROTOCOL.md 1a), 0 when it said none. */
        final int tlsPort;

        Receiver(String id, String name, String model, String address, int port, String codecs) {
            this(id, name, model, address, port, codecs, 0);
        }

        Receiver(String id, String name, String model, String address, int port, String codecs, int tlsPort) {
            this(id, name, model, java.util.Collections.singletonList(address), port, codecs, tlsPort);
        }

        /** {@code addresses} in the order tried, not empty. */
        Receiver(String id, String name, String model, java.util.List<String> addresses, int port, String codecs,
                 int tlsPort) {
            this.id = id;
            this.name = name;
            this.model = model;
            this.address = addresses.get(0);
            this.addresses = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(addresses));
            this.port = port;
            this.codecs = codecs;
            this.tlsPort = tlsPort;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Receiver)) return false;
            Receiver r = (Receiver) o;
            return port == r.port && tlsPort == r.tlsPort && java.util.Objects.equals(id, r.id)
                    && java.util.Objects.equals(name, r.name) && java.util.Objects.equals(model, r.model)
                    && addresses.equals(r.addresses) && java.util.Objects.equals(codecs, r.codecs);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(id, name, model, addresses, port, codecs, tlsPort);
        }
    }

    interface Listener {
        void changed();
    }

    private static final Map<String, Peer> CONNECTED = new LinkedHashMap<>();
    private static final Map<String, Peer> NEARBY = new LinkedHashMap<>();
    private static final Map<String, Receiver> RECEIVERS = new LinkedHashMap<>();
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    static volatile String status = "";

    private Luch() {
    }

    static synchronized String id(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("luch", Context.MODE_PRIVATE);
        String id = prefs.getString("id", null);
        if (id == null) {
            id = newId(android.provider.Settings.Secure.getString(context.getContentResolver(),
                    android.provider.Settings.Secure.ANDROID_ID), context.getPackageName());
            prefs.edit().putString("id", id).apply();
        }
        return id;
    }

    /**
     * The id of a new install. Made from ANDROID_ID, which outlives reinstalling (one per signing key since Android 8,
     * one per device before, hence the package name in it): a reinstalled receiver is the same one to its senders,
     * not another entry in their lists. Random when there is no ANDROID_ID.
     */
    static String newId(String androidId, String pkg) {
        if (androidId == null || androidId.isEmpty()) return UUID.randomUUID().toString();
        return UUID.nameUUIDFromBytes(("luch:" + pkg + ":" + androidId).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
    }

    /** Whether the receiver is switched on (the quick settings tile and the status screen turn it off and on). */
    static boolean enabled(Context context) {
        return context.getSharedPreferences("luch", Context.MODE_PRIVATE).getBoolean("enabled", true);
    }

    static void setEnabled(Context context, boolean on) {
        context.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply();
        if (on) {
            LuchService.start(context);
        } else {
            context.stopService(new android.content.Intent(context, LuchService.class));
        }
        notifyListeners();
    }

    /** Whether Luch was quit (QuitReceiver) and not brought back since: an update then leaves it so (BootReceiver). */
    static boolean quit(Context context) {
        return context.getSharedPreferences("luch", Context.MODE_PRIVATE).getBoolean("quit", false);
    }

    static void setQuit(Context context, boolean quit) {
        context.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putBoolean("quit", quit).apply();
    }

    /** Whether a sender's offer to show its screen is put in a notification to tap (on by default). */
    static boolean offerNotification(Context context) {
        return context.getSharedPreferences("luch", Context.MODE_PRIVATE).getBoolean("offer_notification", true);
    }

    static void setOfferNotification(Context context, boolean on) {
        context.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putBoolean("offer_notification", on).apply();
    }

    /** The name people gave the TV in its settings, else the model. */
    static String name(Context context) {
        String own = customName(context);
        String name = own.isEmpty() ? systemName(context) : own;
        // A -PluchDev build next to a release on the same TV: the two must not look alike to a sender.
        return context.getPackageName().endsWith(".dev") ? name + " (dev)" : name;
    }

    /** What the person typed in the app, empty when nothing. */
    static String customName(Context context) {
        return context.getSharedPreferences("luch", Context.MODE_PRIVATE).getString("custom_name", "").trim();
    }

    /** Saves the name and makes the receiver announce itself under it. */
    static void setCustomName(Context context, String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.length() > 30) clean = clean.substring(0, 30);
        context.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putString("custom_name", clean).apply();
        if (enabled(context)) {
            context.stopService(new android.content.Intent(context, LuchService.class));
            LuchService.start(context);
        }
    }

    static String systemName(Context context) {
        String name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
        return name == null || name.trim().isEmpty() ? Build.MODEL : name.trim();
    }

    static String model() {
        return Build.MANUFACTURER + " " + Build.MODEL;
    }

    /** Hardware video decoders worth offering, as MIME types. */
    static List<String> decoders() {
        return DECODERS.get();
    }

    /** Read from the codec list once: it does not change while the app runs, and every welcome says it. */
    private static final Once<List<String>> DECODERS = new Once<>(() -> {
        List<String> out = new ArrayList<>();
        for (String mime : new String[]{"video/avc", "video/hevc", "video/av01", "video/x-vnd.on2.vp9"}) {
            if (hardwareDecoder(mime) != null) out.add(mime);
        }
        return java.util.Collections.unmodifiableList(out);
    });

    /**
     * What a file or a stream may be in for the media player (PROTOCOL.md 4b): {@link #decoders} and Dolby Vision
     * where a hardware decoder plays it. Not for mirroring, whose decoders stay the welcome's list.
     */
    static List<String> mediaDecoders() {
        return withDolbyVision(decoders(), hardwareDecoder(MediaLink.DOLBY_VISION) != null);
    }

    /** {@code decoders} with Dolby Vision when {@code dv}: a new list, as decoders() is read once and shared. */
    static List<String> withDolbyVision(List<String> decoders, boolean dv) {
        List<String> out = new ArrayList<>(decoders);
        if (dv) out.add(MediaLink.DOLBY_VISION);
        return out;
    }

    /** Largest frame the AVC decoder takes, "WxH". */
    static String maxSize() {
        return MAX_SIZE.get();
    }

    private static final Once<String> MAX_SIZE = new Once<>(Luch::readMaxSize);

    private static String readMaxSize() {
        MediaCodecInfo info = hardwareDecoder("video/avc");
        if (info == null) return "1920x1080";
        MediaCodecInfo.VideoCapabilities v = info.getCapabilitiesForType("video/avc").getVideoCapabilities();
        return v.getSupportedWidths().getUpper() + "x" + v.getSupportedHeights().getUpper();
    }

    private static MediaCodecInfo hardwareDecoder(String mime) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder()) continue;
            if (Build.VERSION.SDK_INT >= 29 && !info.isHardwareAccelerated()) continue;
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mime)) return info;
            }
        }
        return null;
    }

    // The lists below tell the listeners only of a change: mDNS repeats its announcements, and every redraw of the
    // status screen takes the remote's focus from where it was.

    static synchronized void connected(Peer peer) {
        if (!peer.equals(CONNECTED.put(peer.id, peer))) notifyListeners();
    }

    static synchronized void disconnected(String id) {
        if (CONNECTED.remove(id) != null) notifyListeners();
    }

    /** Keyed by the mDNS service name, the only thing a "service lost" event carries. */
    static synchronized void nearby(String serviceName, Peer peer) {
        if (!peer.equals(NEARBY.put(serviceName, peer))) notifyListeners();
    }

    static synchronized void gone(String serviceName) {
        if (NEARBY.remove(serviceName) != null) notifyListeners();
    }

    /** The key of a receiver found by the sweep (PROTOCOL.md 1b, {@link LanSweep}): this, then its id. */
    static final String SWEPT = "sweep:";

    /** Keyed by the mDNS service name. A receiver the sweep listed before is now listed by its announcement only. */
    static synchronized void receiver(String serviceName, Receiver r) {
        RECHECK.seen(serviceName);
        boolean was = !serviceName.startsWith(SWEPT) && RECEIVERS.remove(SWEPT + r.id) != null;
        if (!r.equals(RECEIVERS.put(serviceName, r)) || was) notifyListeners();
    }

    /** A receiver the sweep found: listed under its id, unless an announcement lists it already. */
    static synchronized void receiverSwept(Receiver r) {
        for (Map.Entry<String, Receiver> e : RECEIVERS.entrySet()) {
            if (!e.getKey().startsWith(SWEPT) && e.getValue().id.equals(r.id)) {
                RECHECK.seen(e.getKey());   // it answered: still there, whatever its announcement does
                return;
            }
        }
        receiver(SWEPT + r.id, r);
    }

    // ---- a refresh of the list (the pull on the TVs page, luch-parity spec/refresh.json) ----

    /** By source: "sweep" for the sweep's keys, "luch" for the announced ones (Refresh's sources of the same names). */
    private static final Recheck RECHECK = new Recheck(k -> k.startsWith(SWEPT) ? "sweep" : "luch");

    /** A refresh begins: each receiver listed now leaves at its end unless heard from again. */
    static synchronized void recheckBegin() {
        RECHECK.begin(RECEIVERS.keySet());
    }

    /** An announcement heard again (its mDNS service found once more), before it is resolved. */
    static void seenReceiver(String serviceName) {
        RECHECK.seen(serviceName);
    }

    /** The refresh is over: what its sources that finished whole ("luch", "sweep") did not hear leaves. */
    static synchronized void recheckEnd(java.util.Collection<String> finished) {
        for (String k : RECHECK.end(finished)) receiverGone(k);
    }

    /** The ids of the receivers only the sweep found. */
    static synchronized java.util.Set<String> sweptIds() {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String k : RECEIVERS.keySet()) if (k.startsWith(SWEPT)) out.add(k.substring(SWEPT.length()));
        return out;
    }

    /** Every receiver only the sweep found leaves the list (nothing says when one of them goes). */
    static synchronized void forgetSwept() {
        boolean any = false;
        for (java.util.Iterator<String> k = RECEIVERS.keySet().iterator(); k.hasNext(); ) {
            if (k.next().startsWith(SWEPT)) {   // no removeIf: Android 5 and 6 lack it
                k.remove();
                any = true;
            }
        }
        if (any) notifyListeners();
    }

    static synchronized void receiverGone(String serviceName) {
        if (RECEIVERS.remove(serviceName) != null) notifyListeners();
    }

    static synchronized List<Receiver> receivers() {
        return Collections.unmodifiableList(new ArrayList<>(RECEIVERS.values()));
    }

    static synchronized List<Peer> connected() {
        return Collections.unmodifiableList(new ArrayList<>(CONNECTED.values()));
    }

    static synchronized List<Peer> nearby() {
        return Collections.unmodifiableList(new ArrayList<>(NEARBY.values()));
    }

    static void setStatus(String s) {
        status = s;
        notifyListeners();
    }

    static void addListener(Listener l) {
        LISTENERS.add(l);
    }

    static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    static void notifyListeners() {
        for (Listener l : LISTENERS) l.changed();
    }
}
