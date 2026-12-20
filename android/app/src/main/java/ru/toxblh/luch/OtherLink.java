// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A show on a TV without Luch, spoken to in Luch's messages: {@code media} and {@code photo} become a Cast LOAD, a
 * DLNA SetAVTransportURI and Play, or AirPlay's play queue, {@code /play} or {@code PUT /photo}; {@code media_cmd}, {@code photo_index} and {@code stop}
 * their commands; and what the TV tells (or is polled for) comes back as {@code media_state}, {@code volume} and
 * {@code stop}, as a receiver would send them. So CastService, the gallery and the notification need nothing of their
 * own for these TVs, as luchd's sessions tell every way's state as Luch's media_state. Plain Java.
 */
final class OtherLink implements TvLink {
    /** One way's player. Its calls come from the show's threads; each way keeps itself consistent. */
    interface Player {
        /** Connects (a Cast app launched, an AirPlay connection opened); the TV's volume when it tells it, else null. */
        JSONObject connect() throws IOException;

        /** The same, with the person at hand for what the TV asks first (an AirPlay TV's code); null: nobody. */
        default JSONObject connect(Link.Ui ui) throws IOException {
            return connect();
        }

        /** Shows {@code item}; returns once the TV took it. */
        void show(Item item) throws IOException;

        /** "play", "pause", or "seek" to {@code pos} s. */
        void command(String what, double pos) throws IOException;

        /** What the TV is doing now: news within {@code ms} (Cast), or asked after waiting up to {@code ms}. */
        Seen poll(long ms) throws IOException;

        /** Whether a photo's bytes go from the phone itself (AirPlay's PUT /photo): then no TV fetches its link. */
        default boolean sendsPhotoBytes() {
            return false;
        }

        /**
         * After {@link #show} threw: whether the TV may have the item all the same (a link it took and does not play,
         * an answer that never came while it loads), so what it shows is this phone's to stop. False: refused outright.
         */
        default boolean mayHaveTaken() {
            return false;
        }

        /** Stops what it shows (the TV back to its home); the connection stays until {@link #close}. */
        void stop() throws IOException;

        /**
         * Sets the TV's volume: {@code level} 0..100 and/or {@code muted} (null: left as it is); returns the volume
         * after it as Luch's {level, muted} when the TV tells it, else null. A way without volume control throws.
         */
        default JSONObject setVolume(Integer level, Boolean muted) throws IOException {
            throw new IOException("no volume control on this TV");
        }

        /** Plays at {@code rate}; a way that takes no speed (DLNA, AirPlay here) throws. */
        default void rate(double rate) throws IOException {
            throw new IOException("no speed on this way");
        }

        /**
         * Turns on the {@code kind} ("audio", "sub") track {@code id} of those it listed (Seen.tracks), the others of
         * that kind off; {@code id} null: subtitles off. A way that lists no tracks throws.
         */
        default void track(String kind, String id) throws IOException {
            throw new IOException("no tracks on this way");
        }

        void close();
    }

    /** One thing to show: a link the TV fetches, its type and title; a photo or a video (or a sound). */
    static final class Item {
        final String url, mime, title;
        final boolean photo, paused;
        /**
         * A playlist of fMP4 pieces the phone converts (PROTOCOL.md 4b): told so to Cast (hlsSegmentFormat), named to
         * DLNA without byte seeks.
         */
        boolean playlist;
        /** A photo the phone made to fit (PhotoFit): a baseline JPEG within 3840x2160, named JPEG_LRG to DLNA. */
        boolean fitted;

        Item(String url, String mime, String title, boolean photo, boolean paused) {
            this.url = url;
            this.mime = mime == null ? "" : mime;
            this.title = title == null ? "" : title;
            this.photo = photo;
            this.paused = paused;
        }
    }

    /**
     * What a poll saw. {@code state}: "loading", "playing", "paused", "ended" (played to its end), "idle" (stopped on
     * the TV), "replaced" (something else plays there now), "error" ({@code detail} says why), or null (the TV said
     * nothing about it). {@code pos} and {@code dur} in s, -1 and 0 when unknown; {@code level} 0..100 and
     * {@code muted} when the TV told its volume, else null.
     */
    static final class Seen {
        String state, detail;
        double pos = -1, dur;
        Double level;
        Boolean muted;
        /** The speed (1 when the TV does not say), and its tracks and the ones on in Luch's form; null: none told. */
        double rate = 1;
        JSONObject tracks, sel;
        /** The TV's own word for its state (DLNA's CurrentTransportState), for the log; null where it says none. */
        String raw;
    }

    /**
     * What a show of pictures is watched with (CastService gives one): what the TV fetched of a link, a line for the
     * log, a problem for the reports (GlitchTip). Neither line nor problem names a file, a link or an address.
     */
    interface Diag {
        /** What the TV fetched of {@code url}; null when the link is not this phone's. */
        ShareServer.Fetched fetched(String url);

        /** Counts {@code url}'s fetches from now: the picture goes up (again). */
        default void restart(String url) {
        }

        void say(String line);

        /** {@code what}: photo_not_fetched, photo_cut_short, photo_not_shown, photo_error. */
        void problem(String what, String detail);
    }

    private volatile Diag diag;
    /** How long after a picture's Play it must have been fetched and shown. */
    private volatile long photoCheckMs = 10_000;
    /** The picture up now, for the check: its link, number, when it was put up; its last state said. */
    private volatile String photoUrl;
    private volatile int photoNo, photoCount;
    private volatile long photoAt;
    private volatile boolean photoChecked;
    private String photoRaw;

    /** Watches pictures with {@code d}, checking each {@code checkMs} after its Play. */
    void diag(Diag d, long checkMs) {
        diag = d;
        photoCheckMs = checkMs;
    }

    /** How often a show's state is asked of a TV that is polled. */
    static final long POLL_MS = 1000;
    /** Polls failing one after another this many times: the TV is gone. */
    static final int GONE_AFTER = 3;

    final OtherTv tv;
    private final Player player;
    private final BlockingQueue<JSONObject> inbox = new LinkedBlockingQueue<>();
    private final InetAddress local, peer;
    private volatile boolean closed, stopped;
    private volatile Thread watcher;
    /** What is up: a photo list (and which), or a video; set by the show's thread, read by the watcher. */
    private volatile JSONArray photos;
    private volatile int photoIndex;
    private volatile boolean media;
    /**
     * A presentation (a {@code doc} with its {@code pages}): its pages are the pictures, turned by {@code doc_page} and
     * told back as {@code doc_page}; {@code blank} shows {@link #blankPage} (a black picture made on the phone).
     */
    private volatile boolean doc, blanked;
    private volatile JSONObject blankPage;
    /** When the TV last answered (ms on {@link #now}). */
    private volatile long alive = now();
    private String lastState = "";
    private double lastPos = -2;
    /** When lastPos was told (ms on {@link #now}): while playing, the TV is that much further on. */
    private long lastPosAt;
    private long lastToldAt;
    /** The last state told was assumed (after Play), not the TV's: its first own state is told whatever it is. */
    private boolean lastAssumed;
    /** Where a video moved here from another TV goes on (PROTOCOL.md 4p), s; sought once the TV says it plays. */
    private volatile double pendingStart;
    /** The speed it goes on at (4p), set once the TV says it plays; 1: none to set. */
    private volatile double pendingRate = 1;
    /** The tracks and the ones on as last told: a change is told at once. */
    private String lastTracks = "";
    /**
     * Counts shows sent to the TV: odd while one is on its way. A poll that overlapped a show may describe the thing
     * before it (the old link, its STOPPED during the switch): its state is not news and is dropped.
     */
    private volatile int shows;

    OtherLink(OtherTv tv, Player player) throws IOException {
        this.tv = tv;
        this.player = player;
        peer = InetAddress.getByName(tv.address);
        local = route(peer);
    }

    /** A link to {@code tv} over its own way. */
    static OtherLink open(OtherTv tv) throws IOException {
        switch (tv.way) {
            case OtherTv.CAST: return new OtherLink(tv, new CastV2.Player(tv));
            case OtherTv.DLNA: return new OtherLink(tv, new Dlna.Player(tv));
            case OtherTv.AIRPLAY: return new OtherLink(tv, new AirPlayPlay(tv));
            // Miracast: the files made into the screen stream on the phone
            case OtherTv.MICE:
            case OtherTv.MIRACAST: return new OtherLink(tv, new ScreenPlay(tv));
            default: throw new IOException("no way to " + tv.way);
        }
    }

    /** The address this phone has towards {@code peer} (no packet is sent: a UDP socket only picks its route). */
    static InetAddress route(InetAddress peer) throws IOException {
        if (peer.isLoopbackAddress()) return peer;
        try (DatagramSocket s = new DatagramSocket()) {
            OtherTvs.Lan l = OtherTvs.lan;
            if (l instanceof OtherTvs.DatagramLan) ((OtherTvs.DatagramLan) l).bind(s, peer);   // the Wi‑Fi's own address
            s.connect(new InetSocketAddress(peer, 9));
            InetAddress a = s.getLocalAddress();
            if (a == null || a.isAnyLocalAddress()) throw new SocketException("no route to " + peer.getHostAddress());
            return a;
        }
    }

    /** The TV's volume as last heard (welcome, polls), 0..100, or -1; for a {@code step}. */
    private volatile int knownLevel = -1;

    /**
     * A {@code volume} as a receiver takes it (PROTOCOL.md 4e): {@code level}, {@code step} ±1 (5 points from the
     * last level heard) or {@code muted}; answered with the volume after it, or {@code no_volume} as a receiver
     * that cannot set it.
     */
    private void volumeAsked(JSONObject m) throws JSONException {
        Integer level = null;
        if (m.has("level")) level = Math.max(0, Math.min(100, (int) Math.round(m.optDouble("level", 0))));
        else if (m.has("step") && knownLevel >= 0) level = Math.max(0, Math.min(100, knownLevel + 5 * Integer.signum(m.optInt("step"))));
        Boolean muted = m.has("muted") ? m.optBoolean("muted") : null;
        if (level == null && muted == null) return;
        try {
            JSONObject after = player.setVolume(level, muted);
            if (after == null) {
                after = new JSONObject();
                if (level != null) after.put("level", level);
                if (muted != null) after.put("muted", muted);
            }
            heardVolume(after);
            inbox.add(new JSONObject(after.toString()).put("t", "volume"));
        } catch (IOException no) {
            inbox.add(new JSONObject().put("t", "error").put("code", "no_volume").put("for", "volume"));
        }
    }

    private void heardVolume(JSONObject v) {
        double l = v.optDouble("level", Double.NaN);
        if (!Double.isNaN(l)) knownLevel = (int) Math.round(l);
    }

    // ---- TvLink ----

    /** Connects and answers as a receiver's welcome: what this way does (modes), the pictures the TV shows as they are. */
    @Override
    public JSONObject hello(JSONObject hello, String receiverId, Link.Pins pins, Link.Ui ui) throws IOException, JSONException {
        JSONObject volume = player.connect(ui);
        JSONArray modes = new JSONArray();
        for (String c : tv.can()) if (!"volume".equals(c) && !"mirror".equals(c)) modes.put(c);   // the screen: ScreenCapture
        JSONObject w = new JSONObject().put("t", "welcome").put("id", tv.id).put("name", tv.name).put("model", tv.model)
                .put("way", tv.way).put("modes", modes).put("image_types", new JSONArray(tv.imageTypes()));
        if (volume != null) {
            heardVolume(volume);
            w.put("volume", volume);
            inbox.add(new JSONObject(volume.toString()).put("t", "volume"));
        }
        return w;
    }

    @Override
    public JSONObject request(JSONObject msg, String ok, Link.Ui ui) throws IOException, JSONException {
        showMessage(msg);
        JSONObject r = new JSONObject().put("t", ok);
        JSONArray pages = msg.optJSONArray("pages");
        if ("doc".equals(msg.optString("t")) && pages != null) r.put("pages", pages.length());
        return r;
    }

    @Override
    public void send(JSONObject m) throws IOException {
        if (closed) throw new EOFException("the show has ended");
        try {
            switch (m.optString("t")) {
                case "media":
                case "photo": {
                    // the gallery's next thing on this show: said ready, or refused, as a receiver says it
                    String what = m.optString("t");
                    try {
                        showMessage(m);
                    } catch (IOException refused) {
                        if (closed) throw refused;
                        String code = refused instanceof Link.Failure ? ((Link.Failure) refused).code : "failed";
                        inbox.add(new JSONObject().put("t", "error").put("code", code).put("for", what)
                                .put("detail", String.valueOf(refused.getMessage())));
                        break;
                    }
                    inbox.add(new JSONObject().put("t", "photo".equals(what) ? "photo_ready" : "media_ready"));
                    break;
                }
                case "photo_index":
                case "doc_page": {
                    if ("doc_page".equals(m.optString("t")) && !doc) {
                        // nothing like it on these TVs: as an older receiver, "unknown", so the phone stops asking
                        inbox.add(new JSONObject().put("t", "error").put("code", "unknown").put("for", "doc_page"));
                        break;
                    }
                    int was = photoIndex;
                    boolean wasBlank = blanked;
                    try {
                        showPhoto(m.optInt(doc ? "page" : "index"));
                        if (wasBlank) {
                            blanked = false;
                            inbox.add(new JSONObject().put("t", "blank").put("on", false));
                        }
                    } catch (IOException refused) {
                        if (closed) throw refused;
                        // the picture before stays up: the phone is told which, as a receiver tells its index
                        inbox.add(doc ? new JSONObject().put("t", "doc_page").put("page", was)
                                : new JSONObject().put("t", "photo_index").put("index", was));
                    }
                    break;
                }
                case "blank":
                    blank(m.optBoolean("on", !blanked));
                    break;
                case "media_cmd":
                    mediaCommand(m);
                    break;
                case "stop":
                    stopped = true;
                    player.stop();
                    break;
                case "volume":
                    volumeAsked(m);
                    break;
                case "photo_view":
                    // nothing like it on these TVs: as an older receiver, "unknown", so the phone stops asking
                    inbox.add(new JSONObject().put("t", "error").put("code", "unknown").put("for", m.optString("t")));
                    break;
                default:
                    break;
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /**
     * The next message; SocketTimeoutException only when the TV gave no sign of life for {@code ms} (a photo up for
     * a minute says nothing, but each poll it answers is a sign), EOFException once the show is over.
     */
    @Override
    public JSONObject next(long ms) throws IOException {
        while (true) {
            JSONObject m;
            try {
                m = inbox.poll(Math.min(ms, POLL_MS), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new EOFException("interrupted");
            }
            if (m != null) return m;
            if (closed) throw new EOFException("the show has ended");
            if (now() - alive >= ms) throw new SocketTimeoutException("no news");
        }
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    @Override
    public InetAddress localAddress() {
        return local;
    }

    @Override
    public InetAddress peerAddress() {
        return peer;
    }

    @Override
    public void close() {
        closed = true;
        Thread w = watcher;
        if (w != null) w.interrupt();
        player.close();
    }

    // ---- showing ----

    private void showMessage(JSONObject msg) throws IOException, JSONException {
        String t = msg.optString("t");
        if ("photo".equals(t)) {
            if (!tv.can().contains("photo")) throw new Link.Failure("unsupported", tv.way + " shows no photos here");
            JSONArray items = msg.optJSONArray("items");
            if (items == null || items.length() == 0) throw new Link.Failure("bad_request", "no photos");
            synchronized (this) {
                photos = items;
                media = false;
                doc = false;
            }
            showPhoto(Math.max(0, Math.min(items.length() - 1, msg.optInt("index"))));
        } else if ("doc".equals(t) && msg.optJSONArray("pages") != null) {
            // a presentation as pictures (luchd's album/deck): each page a JPEG made on the phone, shown as a photo
            if (!tv.can().contains("doc")) throw new Link.Failure("unsupported", tv.way + " shows no documents here");
            JSONArray pages = msg.optJSONArray("pages");
            if (pages.length() == 0) throw new Link.Failure("bad_request", "no pages");
            synchronized (this) {
                photos = pages;
                media = false;
                doc = true;
                blanked = false;
                blankPage = msg.optJSONObject("blank");
            }
            showPhoto(Math.max(0, Math.min(pages.length() - 1, msg.optInt("page"))));
        } else if ("media".equals(t)) {
            JSONArray src = msg.optJSONArray("src");
            JSONObject s = src == null ? null : src.optJSONObject(0);
            if (s == null) throw new Link.Failure("bad_request", "no link");
            synchronized (this) {
                photos = null;
                media = true;
                doc = false;
                lastState = "";
                double start = msg.optDouble("start", 0);
                pendingStart = start > 0 && !Double.isNaN(start) ? start : 0;
                double rate = msg.optDouble("rate", 1);
                pendingRate = rate > 0 && !Double.isNaN(rate) ? rate : 1;
                lastPos = -2;
            }
            shows++;
            boolean shown = false;
            Item item = new Item(s.optString("url"), s.optString("mime"), msg.optString("title"), false,
                    msg.optBoolean("paused"));
            item.playlist = s.optBoolean("converted");
            // the file as it is, for a DLNA TV that refuses the converted playlist (4b): once
            JSONObject asIs = msg.optJSONObject("as_is");
            try {
                try {
                    player.show(item);
                } catch (IOException refused) {
                    // a SOAP error, not a TV that did not answer
                    if (asIs == null || !OtherTv.DLNA.equals(tv.way) || closed
                            || refused instanceof java.net.SocketTimeoutException) throw refused;
                    if (player.mayHaveTaken()) {
                        try {
                            player.stop();
                        } catch (IOException gone) {
                            // gone too
                        }
                    }
                    player.show(new Item(asIs.optString("url"), asIs.optString("mime"), msg.optString("title"), false,
                            msg.optBoolean("paused")));
                }
                shown = true;
                if (msg.optBoolean("paused")) player.command("pause", 0);
            } catch (IOException e) {
                // a video the TV took half (set, loading, not paused as asked) is this phone's: stopped, not left
                // playing with no show to it (4p); one it refused outright is left as the TV has it
                if (shown || player.mayHaveTaken()) {
                    try {
                        player.stop();
                    } catch (IOException gone) {
                        // gone too
                    }
                }
                throw e;
            } finally {
                shows++;
            }
            tellAssumed(seenAfterShow(msg.optBoolean("paused")));
        } else {
            throw new Link.Failure("unsupported", "a TV without Luch shows no " + t);
        }
        watch();
    }

    /** Until the TV says, a video it took is playing (or paused, when asked so): AirPlay's TVs often never say. */
    private static Seen seenAfterShow(boolean paused) {
        Seen s = new Seen();
        s.state = paused ? "paused" : "playing";
        return s;
    }

    private void showPhoto(int i) throws IOException, JSONException {
        JSONArray items = photos;
        if (items == null || i < 0 || i >= items.length()) return;
        JSONObject it = items.getJSONObject(i);
        Item item = new Item(it.optString("url"), it.optString("mime"), it.optString("name"), true, false);
        item.fitted = it.optBoolean("fitted");
        shows++;
        long t0 = now();
        Diag d = diag;
        if (d != null) d.restart(item.url);
        try {
            player.show(item);
        } catch (IOException e) {
            // a SOAP fault says its UPnP error; anything else may name the TV's address: its kind only
            String why = e.getMessage() != null && e.getMessage().contains("UPnP error") ? e.getMessage()
                    : e.getClass().getSimpleName();
            say("photo " + (i + 1) + "/" + items.length() + " on " + tv.way + ": refused, " + why);
            throw e;
        } finally {
            shows++;
        }
        say("photo " + (i + 1) + "/" + items.length() + " on " + tv.way + " (" + tv.model + "): "
                + (item.fitted ? "a JPEG made to fit" : ImageTypes.normal(item.mime)) + ", taken in " + (now() - t0) + " ms");
        synchronized (this) {
            // a TV the phone gives the bytes to fetches nothing: no fetch to check (a false photo_not_fetched else)
            photoUrl = player.sendsPhotoBytes() ? null : item.url;
            photoNo = i + 1;
            photoCount = items.length();
            photoAt = now();
            photoChecked = false;
            photoRaw = null;
        }
        photoIndex = i;
        inbox.add(doc ? new JSONObject().put("t", "doc_page").put("page", i)
                : new JSONObject().put("t", "photo_index").put("index", i));
    }

    /**
     * A presentation's screen black ({@code on}) with the black picture the phone made, or its page back; told as a
     * receiver tells it ({@code blank}). Without a black picture (or not a presentation) it is refused as unknown.
     */
    private void blank(boolean on) throws IOException, JSONException {
        JSONObject b = blankPage;
        if (!doc || b == null) {
            inbox.add(new JSONObject().put("t", "error").put("code", "unknown").put("for", "blank"));
            return;
        }
        if (on == blanked) {
            inbox.add(new JSONObject().put("t", "blank").put("on", on));
            return;
        }
        if (on) {
            Item item = new Item(b.optString("url"), "image/jpeg", b.optString("name", "blank.jpg"), true, false);
            item.fitted = true;
            shows++;
            try {
                player.show(item);
            } finally {
                shows++;
            }
            synchronized (this) {
                photoUrl = player.sendsPhotoBytes() ? null : item.url;
                photoAt = now();
                photoChecked = false;
            }
        } else {
            JSONArray items = photos;
            int i = photoIndex;
            if (items == null) return;
            JSONObject it = items.getJSONObject(i);
            Item item = new Item(it.optString("url"), it.optString("mime"), it.optString("name"), true, false);
            item.fitted = it.optBoolean("fitted");
            shows++;
            try {
                player.show(item);
            } finally {
                shows++;
            }
        }
        blanked = on;
        inbox.add(new JSONObject().put("t", "blank").put("on", on));
    }

    private void mediaCommand(JSONObject m) throws IOException {
        if (!media) return;
        switch (m.optString("do")) {
            case "play":
                player.command("play", 0);
                break;
            case "pause":
                player.command("pause", 0);
                break;
            case "toggle":
                player.command("paused".equals(lastState) ? "play" : "pause", 0);
                break;
            case "seek":
                player.command("seek", Math.max(0, m.optDouble("pos", 0)));
                break;
            case "skip": {
                double at = position();
                // where it is unknown (a TV that tells nothing), a skip from 0:00 would be a jump: none
                if (at >= 0) player.command("seek", Math.max(0, at + m.optDouble("by", 0)));
                break;
            }
            case "rate":
                try {
                    player.rate(m.optDouble("rate", 1));
                } catch (IOException noSpeed) {
                    // DLNA and AirPlay here: their own speed
                }
                break;
            case "audio":
            case "sub":
                try {
                    player.track(m.optString("do"), m.isNull("id") ? null : m.optString("id"));
                } catch (IOException noTracks) {
                    // DLNA and AirPlay keep their own tracks (4p)
                }
                break;
            default:
                break;
        }
    }

    // ---- what the TV does ----

    private void say(String line) {
        Diag d = diag;
        if (d != null) d.say(line);
    }

    /**
     * A picture's state as the TV says it, logged when it changes; {@link #photoCheckMs} after its Play, whether the TV
     * fetched it all and left TRANSITIONING (a black screen otherwise, which the person sees and nothing else would
     * say): one line, and a problem for the reports when it did not.
     */
    private void checkPhoto(String raw) {
        Diag d = diag;
        if (d == null) return;
        String url;
        int no, count;
        synchronized (this) {
            url = photoUrl;
            if (url == null) return;
            no = photoNo;
            count = photoCount;
            if (raw != null && !raw.equals(photoRaw)) {
                photoRaw = raw;
                d.say("photo " + no + "/" + count + " on " + tv.way + ": the TV says " + raw);
            }
            if (photoChecked || now() - photoAt < photoCheckMs) return;
            photoChecked = true;
        }
        ShareServer.Fetched f = d.fetched(url);
        String where = "photo " + no + "/" + count + " on " + tv.way + " (" + tv.model + ")";
        String state = raw == null ? "no state" : "state " + raw;
        long s = photoCheckMs / 1000;
        if (f == null) {
            d.say(where + ": " + state + " after " + s + " s");
        } else if (f.gets == 0) {
            String heads = f.heads > 0 ? " (" + f.heads + " HEAD only)" : "";
            d.say(where + ": not fetched in " + s + " s" + heads + ", " + state);
            d.problem("photo_not_fetched", "the TV took the picture's link and did not fetch it in " + s + " s" + heads
                    + "; " + state + "; " + tv.way + " " + tv.model);
        } else if (!f.whole()) {
            String got = "covered " + f.covered + " of " + f.length + " bytes in " + f.gets + " GET(s)"
                    + (f.status == 0 ? ", none to its end yet" : "");
            d.say(where + ": " + got + ", " + state);
            d.problem("photo_cut_short", "the TV " + got + "; " + state + "; " + tv.way + " " + tv.model);
        } else if ("TRANSITIONING".equals(raw) || "NO_MEDIA_PRESENT".equals(raw)) {
            d.say(where + ": fetched " + f.bytes + " bytes, still " + raw + " after " + s + " s");
            d.problem("photo_not_shown", "the TV fetched the picture (" + f.bytes + " bytes) and stayed " + raw
                    + " for " + s + " s; " + tv.way + " " + tv.model);
        } else {
            d.say(where + ": fetched " + f.bytes + " bytes in " + f.requests + " request(s), " + state);
        }
    }

    private synchronized void watch() {
        if (watcher != null) return;
        watcher = new Thread(this::watchLoop, "luch-other-tv");
        watcher.setDaemon(true);
        watcher.start();
    }

    private void watchLoop() {
        int failures = 0;
        while (!closed && !stopped) {
            Seen s;
            int before = shows;
            try {
                s = player.poll(POLL_MS);
                failures = 0;
                alive = now();
            } catch (IOException e) {
                if (closed || stopped) return;
                if (++failures < GONE_AFTER) {
                    pause(POLL_MS);
                    continue;
                }
                end("gone");
                return;
            }
            if (closed || stopped) return;
            try {
                if (s.level != null || s.muted != null) {
                    JSONObject v = new JSONObject().put("t", "volume");
                    if (s.level != null) v.put("level", s.level);
                    if (s.muted != null) v.put("muted", s.muted);
                    heardVolume(v);
                    inbox.add(v);
                }
                if (!media && (before & 1) == 0 && shows == before) checkPhoto(s.raw);   // logged, checked once
                if (s.state == null) continue;
                if ((before & 1) == 1 || shows != before) continue;   // it overlapped a show: about what was before
                switch (s.state) {
                    case "replaced":
                        end("replaced_by_other");
                        return;
                    case "idle":
                        end("receiver");
                        return;
                    case "error":
                        if (!media) {
                            Diag d = diag;
                            if (d != null) d.problem("photo_error", "the TV said ERROR for the picture; " + tv.way + " " + tv.model);
                        }
                        inbox.add(new JSONObject().put("t", "error").put("code", "failed")
                                .put("for", media ? "media" : "photo").put("detail", s.detail == null ? "" : s.detail));
                        end("error");
                        return;
                    default:
                        break;
                }
                if (!media) continue;   // a picture's play state says nothing (many TVs stop once it is shown)
                tellState(s, false);
                if ("playing".equals(s.state) || "paused".equals(s.state)) goOnWhereItWas();
                if ("ended".equals(s.state)) {
                    end("ended");
                    return;
                }
            } catch (JSONException e) {
                // cannot happen
            }
        }
    }

    /**
     * A video moved here (4p) goes on where it was: once the TV says it plays (a seek while it starts the link is
     * refused, DLNA's 701), asked again for a few seconds while it answers 701. A seek that fails leaves it playing
     * from the start: the move is not undone for it.
     */
    private void goOnWhereItWas() {
        double r = pendingRate;
        pendingRate = 1;
        if (r != 1) {
            try {
                player.rate(r);
            } catch (IOException noSpeed) {
                // DLNA and AirPlay play at 1 (Handover asks them 1); a Cast device that refuses plays at 1 too
            }
        }
        double at = pendingStart;
        if (at <= 0) return;
        pendingStart = 0;
        long until = now() + 5000;
        while (!closed && !stopped) {
            try {
                player.command("seek", at);
                return;
            } catch (IOException e) {
                if (now() > until || e.getMessage() == null || !e.getMessage().contains("UPnP error 701")) {
                    return;   // plays from the start: the person sees it, the show goes on
                }
            }
            pause(300);
        }
    }

    /** Where the video is now as last told, carried on while it plays; -1 when the TV never said. */
    private synchronized double position() {
        if (lastPos < 0) return -1;
        return "playing".equals(lastState) ? lastPos + (now() - lastPosAt) / 1000.0 : lastPos;
    }

    /** A media_state on a change of state or a jump, and every 5 s while it plays (the gallery's clock follows it). */
    private synchronized void tellState(Seen s, boolean force) throws JSONException {
        tell(s, force, false);
    }

    private synchronized void tell(Seen s, boolean force, boolean assumed) throws JSONException {
        String state = s.state;
        long now = now();
        double expected = position();
        boolean jump = s.pos >= 0 && expected >= 0 && Math.abs(s.pos - expected) > 2.5;
        String tracks = s.tracks == null ? "" : s.tracks + " " + s.sel;
        if (!force && !lastAssumed && state.equals(lastState) && !jump && now - lastToldAt < 5000
                && tracks.equals(lastTracks)) {
            return;
        }
        lastTracks = tracks;
        lastAssumed = false;
        lastState = state;
        lastPos = s.pos;
        lastPosAt = now;
        lastToldAt = now;
        JSONObject m = new JSONObject().put("t", "media_state").put("state", state).put("rate", s.rate);
        if (s.tracks != null) m.put("tracks", s.tracks).put("sel", s.sel);
        if (s.pos >= 0) m.put("pos", s.pos);
        if (s.dur > 0) m.put("dur", s.dur);
        if (assumed) m.put("assumed", true);
        inbox.add(m);
    }

    /**
     * The state right after Play, before the TV said any (AirPlay's TVs often never do): told with {@code assumed},
     * so a move does not take it for the TV playing (4p).
     */
    private synchronized void tellAssumed(Seen s) throws JSONException {
        tell(s, true, true);
        lastAssumed = true;
    }

    /** The show is over on the TV's side: told as a receiver's stop, then next() says the link is gone. */
    private void end(String reason) {
        try {
            inbox.add(new JSONObject().put("t", "stop").put("reason", reason).put("by", "receiver"));
        } catch (JSONException ignored) {
            // cannot happen
        }
        closed = true;
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
