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
 * DLNA SetAVTransportURI and Play, or AirPlay 1's {@code /play}; {@code media_cmd}, {@code photo_index} and {@code stop}
 * their commands; and what the TV tells (or is polled for) comes back as {@code media_state}, {@code volume} and
 * {@code stop}, as a receiver would send them. So CastService, the gallery and the notification need nothing of their
 * own for these TVs, as luchd's sessions tell every way's state as Luch's media_state. Plain Java.
 */
final class OtherLink implements TvLink {
    /** One way's player. Its calls come from the show's threads; each way keeps itself consistent. */
    interface Player {
        /** Connects (a Cast app launched, an AirPlay connection opened); the TV's volume when it tells it, else null. */
        JSONObject connect() throws IOException;

        /** Shows {@code item}; returns once the TV took it. */
        void show(Item item) throws IOException;

        /** "play", "pause", or "seek" to {@code pos} s. */
        void command(String what, double pos) throws IOException;

        /** What the TV is doing now: news within {@code ms} (Cast), or asked after waiting up to {@code ms}. */
        Seen poll(long ms) throws IOException;

        /** Stops what it shows (the TV back to its home); the connection stays until {@link #close}. */
        void stop() throws IOException;

        void close();
    }

    /** One thing to show: a link the TV fetches, its type and title; a photo or a video (or a sound). */
    static final class Item {
        final String url, mime, title;
        final boolean photo, paused;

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
    /** When the TV last answered (ms on {@link #now}). */
    private volatile long alive = now();
    private String lastState = "";
    private double lastPos = -2;
    private long lastToldAt;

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
            default: throw new IOException("no way to " + tv.way);
        }
    }

    /** The address this phone has towards {@code peer} (no packet is sent: a UDP socket only picks its route). */
    static InetAddress route(InetAddress peer) throws IOException {
        if (peer.isLoopbackAddress()) return peer;
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(new InetSocketAddress(peer, 9));
            InetAddress a = s.getLocalAddress();
            if (a == null || a.isAnyLocalAddress()) throw new SocketException("no route to " + peer.getHostAddress());
            return a;
        }
    }

    // ---- TvLink ----

    /** Connects and answers as a receiver's welcome: what this way does (modes), the pictures the TV shows as they are. */
    @Override
    public JSONObject hello(JSONObject hello, String receiverId, Link.Pins pins, Link.Ui ui) throws IOException, JSONException {
        JSONObject volume = player.connect();
        JSONArray modes = new JSONArray();
        for (String c : tv.can()) if (!"volume".equals(c)) modes.put(c);
        JSONObject w = new JSONObject().put("t", "welcome").put("id", tv.id).put("name", tv.name).put("model", tv.model)
                .put("way", tv.way).put("modes", modes).put("image_types", new JSONArray(tv.imageTypes()));
        if (volume != null) {
            w.put("volume", volume);
            inbox.add(new JSONObject(volume.toString()).put("t", "volume"));
        }
        return w;
    }

    @Override
    public JSONObject request(JSONObject msg, String ok, Link.Ui ui) throws IOException, JSONException {
        showMessage(msg);
        return new JSONObject().put("t", ok);
    }

    @Override
    public void send(JSONObject m) throws IOException {
        if (closed) throw new EOFException("the show has ended");
        try {
            switch (m.optString("t")) {
                case "media":
                case "photo":
                    // the gallery's next thing on this show: said ready as a receiver says it
                    showMessage(m);
                    inbox.add(new JSONObject().put("t", "photo".equals(m.optString("t")) ? "photo_ready" : "media_ready"));
                    break;
                case "photo_index":
                    showPhoto(m.optInt("index"));
                    break;
                case "media_cmd":
                    mediaCommand(m);
                    break;
                case "stop":
                    stopped = true;
                    player.stop();
                    break;
                case "photo_view":
                case "doc_page":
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
            }
            showPhoto(Math.max(0, Math.min(items.length() - 1, msg.optInt("index"))));
        } else if ("media".equals(t)) {
            JSONArray src = msg.optJSONArray("src");
            JSONObject s = src == null ? null : src.optJSONObject(0);
            if (s == null) throw new Link.Failure("bad_request", "no link");
            synchronized (this) {
                photos = null;
                media = true;
                lastState = "";
                lastPos = -2;
            }
            player.show(new Item(s.optString("url"), s.optString("mime"), msg.optString("title"), false,
                    msg.optBoolean("paused")));
            if (msg.optBoolean("paused")) player.command("pause", 0);
            tellState(seenAfterShow(msg.optBoolean("paused")), true);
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
        player.show(new Item(it.optString("url"), it.optString("mime"), it.optString("name"), true, false));
        photoIndex = i;
        inbox.add(new JSONObject().put("t", "photo_index").put("index", i));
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
            case "skip":
                player.command("seek", Math.max(0, Math.max(0, lastPos) + m.optDouble("by", 0)));
                break;
            default:
                // rates, tracks: none of these ways takes them from here
                break;
        }
    }

    // ---- what the TV does ----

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
                    inbox.add(v);
                }
                if (s.state == null) continue;
                switch (s.state) {
                    case "replaced":
                        end("replaced_by_other");
                        return;
                    case "idle":
                        end("receiver");
                        return;
                    case "error":
                        inbox.add(new JSONObject().put("t", "error").put("code", "failed")
                                .put("for", media ? "media" : "photo").put("detail", s.detail == null ? "" : s.detail));
                        end("error");
                        return;
                    default:
                        break;
                }
                if (!media) continue;   // a picture's play state says nothing (many TVs stop once it is shown)
                tellState(s, false);
                if ("ended".equals(s.state)) {
                    end("ended");
                    return;
                }
            } catch (JSONException e) {
                // cannot happen
            }
        }
    }

    /** A media_state on a change of state or a jump, and every 5 s while it plays (the gallery's clock follows it). */
    private void tellState(Seen s, boolean force) throws JSONException {
        String state = s.state;
        long now = now();
        boolean jump = s.pos >= 0 && lastPos >= 0 && Math.abs(s.pos - lastPos) > 2.5;
        if (!force && state.equals(lastState) && !jump && now - lastToldAt < 5000) return;
        lastState = state;
        lastPos = s.pos;
        lastToldAt = now;
        JSONObject m = new JSONObject().put("t", "media_state").put("state", state).put("rate", 1);
        if (s.pos >= 0) m.put("pos", s.pos);
        if (s.dur > 0) m.put("dur", s.dur);
        inbox.add(m);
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
