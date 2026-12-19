// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Google Cast (CASTV2) without Google Play Services, so it works on any phone: TLS to port 8009, each message a 4-byte
 * big-endian length and a protobuf CastMessage carrying JSON in a namespace. The phone opens a virtual connection to
 * the platform ({@code receiver-0}), keeps it alive (PING, PONG), launches the Default Media Receiver (CC1AD845),
 * connects to its {@code transportId} and drives it over {@code media} (LOAD, PLAY, PAUSE, SEEK, MEDIA_STATUS). As
 * luch-linux's tv/castv2.rs.
 *
 * <p>The TV's certificate is not checked against Google's device CA (that needs the deviceauth challenge): a fake
 * Chromecast on one's own network would only get links made for it. Plain Java.
 */
final class CastV2 implements Closeable {
    static final String NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection";
    static final String NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    static final String NS_RECEIVER = "urn:x-cast:com.google.cast.receiver";
    static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";
    static final String PLATFORM = "receiver-0";
    static final String DEFAULT_MEDIA_RECEIVER = "CC1AD845";
    static final String SENDER = "sender-luch";
    static final int MAX_MESSAGE = 64 * 1024;
    static final long PING_EVERY_MS = 5000, DEAD_AFTER_MS = 15_000;

    /** One message: who from, to whom, in which namespace, and its JSON. */
    static final class Message {
        final String source, destination, namespace, payload;

        Message(String source, String destination, String namespace, String payload) {
            this.source = source;
            this.destination = destination;
            this.namespace = namespace;
            this.payload = payload;
        }

        /** The requestId its JSON carries, 0 when none. */
        int requestId() {
            int at = payload.indexOf("\"requestId\"");
            return at < 0 ? 0 : body().optInt("requestId", 0);
        }

        JSONObject body() {
            try {
                return new JSONObject(payload);
            } catch (JSONException e) {
                return new JSONObject();
            }
        }

        /** cast_channel.proto's CastMessage: version 0, the ids, the namespace, a UTF-8 payload. */
        byte[] encode() {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            varint(o, 1 << 3);
            varint(o, 0);
            string(o, 2, source);
            string(o, 3, destination);
            string(o, 4, namespace);
            varint(o, 5 << 3);
            varint(o, 0);
            string(o, 6, payload);
            return o.toByteArray();
        }

        static Message decode(byte[] b) throws IOException {
            String[] s = new String[7];
            int i = 0;
            while (i < b.length) {
                long[] key = varint(b, i);
                i = (int) key[1];
                int field = (int) (key[0] >>> 3), wire = (int) (key[0] & 7);
                if (wire == 0) {
                    i = (int) varint(b, i)[1];
                } else if (wire == 2) {
                    long[] len = varint(b, i);
                    int start = (int) len[1];
                    // a length past the message (or past an int) is a broken or hostile device, not a crash
                    if (len[0] < 0 || len[0] > b.length - start) throw new IOException("bad CastMessage");
                    int end = start + (int) len[0];
                    if (field < s.length) s[field] = new String(b, start, end - start, StandardCharsets.UTF_8);
                    i = end;
                } else if (wire == 5) {
                    i += 4;
                } else if (wire == 1) {
                    i += 8;
                } else {
                    throw new IOException("bad CastMessage");
                }
            }
            return new Message(nz(s[2]), nz(s[3]), nz(s[4]), s[6] == null ? "{}" : s[6]);
        }

        private static String nz(String s) {
            return s == null ? "" : s;
        }

        private static void varint(ByteArrayOutputStream o, long v) {
            while ((v & ~0x7FL) != 0) {
                o.write((int) (v & 0x7F) | 0x80);
                v >>>= 7;
            }
            o.write((int) v);
        }

        /** The varint at {@code at}: {value, where it ends}. */
        private static long[] varint(byte[] b, int at) throws IOException {
            long v = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (at >= b.length) throw new IOException("bad CastMessage");
                int x = b[at++] & 0xFF;
                v |= (long) (x & 0x7F) << shift;
                if ((x & 0x80) == 0) return new long[]{v, at};
            }
            throw new IOException("bad CastMessage");
        }

        private static void string(ByteArrayOutputStream o, int field, String s) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            varint(o, (long) field << 3 | 2);
            varint(o, b.length);
            o.write(b, 0, b.length);
        }
    }

    static void write(OutputStream out, Message m) throws IOException {
        byte[] b = m.encode();
        byte[] frame = new byte[4 + b.length];
        frame[0] = (byte) (b.length >>> 24);
        frame[1] = (byte) (b.length >>> 16);
        frame[2] = (byte) (b.length >>> 8);
        frame[3] = (byte) b.length;
        System.arraycopy(b, 0, frame, 4, b.length);
        out.write(frame);
        out.flush();
    }

    /** The next message; EOFException at the end of the connection. */
    static Message read(InputStream in) throws IOException {
        DataInputStream d = new DataInputStream(in);
        int n = d.readInt();
        if (n < 0 || n > MAX_MESSAGE) throw new IOException("a Cast message of " + n + " bytes");
        byte[] b = new byte[n];
        d.readFully(b);
        return Message.decode(b);
    }

    // ---- the channel ----

    private final Socket socket;
    private final OutputStream out;
    private final BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
    /** Requests waiting for their answers (by requestId): the reader hands each its own, so a poll never takes it. */
    private final java.util.Map<Integer, BlockingQueue<Message>> pending = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Message GONE = new Message("", "", "", "{}");
    private volatile IOException gone;
    private int nextId;
    private volatile long lastIn = now();

    private CastV2(Socket socket) throws IOException {
        this.socket = socket;
        out = socket.getOutputStream();
        InputStream in = socket.getInputStream();
        Thread reader = new Thread(() -> {
            try {
                while (true) {
                    Message m = read(in);
                    lastIn = now();
                    if (NS_HEARTBEAT.equals(m.namespace)) {
                        if ("PING".equals(m.body().optString("type"))) send(m.source, NS_HEARTBEAT, "{\"type\":\"PONG\"}");
                        continue;
                    }
                    BlockingQueue<Message> waiting = m.requestId() > 0 ? pending.remove(m.requestId()) : null;
                    if (waiting != null) waiting.add(m);
                    else inbox.add(m);
                }
            } catch (IOException | RuntimeException e) {
                // a message this reader cannot take ends the link, never the app
                IOException io = e instanceof IOException ? (IOException) e : new IOException("bad Cast message", e);
                gone = io;
                inbox.add(io);
                for (BlockingQueue<Message> q : pending.values()) q.add(GONE);
            }
        }, "luch-cast-read");
        reader.setDaemon(true);
        reader.start();
    }

    /** TLS to a Cast device, its certificate taken as it is (see the class). */
    static CastV2 open(String host, int port, int timeoutMs) throws IOException {
        Socket tcp = new Socket();
        try {
            OtherTvs.bind(tcp, host);
            tcp.connect(new InetSocketAddress(host, port), timeoutMs);
            tcp.setTcpNoDelay(true);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, new TrustManager[]{ANY}, null);
            SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(tcp, host, port, true);
            s.setSoTimeout(timeoutMs);
            s.startHandshake();
            s.setSoTimeout(0);
            return new CastV2(s);
        } catch (GeneralSecurityException e) {
            tcp.close();
            throw new IOException(e);
        } catch (IOException e) {
            tcp.close();
            throw e;
        }
    }

    /** Takes the device's own certificate, see the class (the handshake is still signed by its key). */
    @SuppressWarnings({"CustomX509TrustManager", "TrustAllX509TrustManager"})
    private static final X509TrustManager ANY = new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    synchronized void send(String to, String ns, String json) throws IOException {
        write(out, new Message(SENDER, to, ns, json));
    }

    void send(String to, String ns, JSONObject body) throws IOException {
        send(to, ns, body.toString());
    }

    /** Sends {@code body} with a new requestId; returns it. */
    int request(String to, String ns, JSONObject body) throws IOException {
        int id;
        synchronized (this) {
            id = ++nextId;
        }
        try {
            body.put("requestId", id);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        send(to, ns, body);
        return id;
    }

    /** The next message within {@code ms}, or null; IOException once the connection is gone. */
    Message next(long ms) throws IOException {
        Object o;
        try {
            o = inbox.poll(Math.max(0, ms), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EOFException("interrupted");
        }
        if (o instanceof IOException) {
            inbox.add(o);   // it stays gone for whoever reads next
            throw (IOException) o;
        }
        return (Message) o;
    }

    /** Sends {@code body} as a request and waits up to {@code ms} for its answer; others go on to {@link #next}. */
    JSONObject ask(String to, String ns, JSONObject body, long ms) throws IOException {
        BlockingQueue<Message> answer = new LinkedBlockingQueue<>();
        int id;
        synchronized (this) {
            id = ++nextId;
        }
        pending.put(id, answer);
        try {
            body.put("requestId", id);
            if (gone != null) throw gone;
            send(to, ns, body);
            Message m = answer.poll(ms, TimeUnit.MILLISECONDS);
            if (m == null) throw new SocketTimeoutException("the Cast device did not answer");
            if (m == GONE) throw new EOFException("the Cast device closed the connection");
            return m.body();
        } catch (JSONException e) {
            throw new IOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EOFException("interrupted");
        } finally {
            pending.remove(id);
        }
    }

    long quietMs() {
        return now() - lastIn;
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closed already
        }
    }

    private static long now() {
        return System.nanoTime() / 1_000_000;
    }

    // ---- asking and playing ----

    /** The TV's RECEIVER_STATUS {@code status} (its volume, what runs), asked on a connection of its own. */
    static JSONObject status(OtherTv tv, int ms) throws IOException {
        long until = now() + ms;
        try (CastV2 c = open(tv.address, tv.port, ms)) {
            c.send(PLATFORM, NS_CONNECTION, "{\"type\":\"CONNECT\"}");
            JSONObject a = c.ask(PLATFORM, NS_RECEIVER, obj("type", "GET_STATUS"), Math.max(1, until - now()));
            JSONObject s = a.optJSONObject("status");
            if (s == null) throw new IOException("no status");
            try {
                c.send(PLATFORM, NS_CONNECTION, "{\"type\":\"CLOSE\"}");
            } catch (IOException ignored) {
                // closing anyway
            }
            return s;
        }
    }

    /** The volume of a RECEIVER_STATUS {@code status} as Luch's (level 0..100, muted), null when it has none. */
    static JSONObject volume(JSONObject status) {
        JSONObject v = status == null ? null : status.optJSONObject("volume");
        if (v == null) return null;
        try {
            JSONObject out = new JSONObject();
            Object level = v.opt("level");
            if (level instanceof Number) out.put("level", ((Number) level).doubleValue() * 100);
            Object muted = v.opt("muted");
            if (muted instanceof Boolean) out.put("muted", muted);
            return out.length() == 0 ? null : out;
        } catch (JSONException e) {
            return null;
        }
    }

    /** The LOAD of {@code item} in app session {@code session}. */
    static JSONObject load(OtherLink.Item item, String session) {
        try {
            String mime = item.mime.isEmpty() ? (item.photo ? "image/jpeg" : "video/mp4") : item.mime;
            JSONObject media = new JSONObject().put("contentId", item.url).put("contentUrl", item.url)
                    .put("contentType", mime).put("streamType", item.photo ? "NONE" : "BUFFERED")
                    .put("metadata", new JSONObject().put("metadataType", item.photo ? 4 : 0).put("title", item.title));
            // a converted playlist's pieces are fMP4, which the Default Media Receiver reads only when told (4b)
            if (item.playlist) media.put("hlsSegmentFormat", "fmp4").put("hlsVideoSegmentFormat", "fmp4");
            return new JSONObject().put("type", "LOAD").put("sessionId", session).put("media", media)
                    .put("autoplay", !item.paused).put("currentTime", 0);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A JSON object of keys and values, in pairs. */
    static JSONObject obj(Object... kv) {
        try {
            JSONObject o = new JSONObject();
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {sessionId, transportId} of app {@code app} in a RECEIVER_STATUS, or null. */
    static String[] app(JSONObject receiverStatus, String app) {
        JSONObject s = receiverStatus.optJSONObject("status");
        JSONArray apps = s == null ? null : s.optJSONArray("applications");
        for (int i = 0; apps != null && i < apps.length(); i++) {
            JSONObject a = apps.optJSONObject(i);
            if (a != null && app.equals(a.optString("appId")) && a.has("sessionId") && a.has("transportId")) {
                return new String[]{a.optString("sessionId"), a.optString("transportId")};
            }
        }
        return null;
    }

    /** An app launched on a TV and connected to (luchd's castv2 {@code Launched}). */
    static final class Launched {
        final CastV2 ch;
        final String session, transport;
        final JSONObject volume;

        Launched(CastV2 ch, String session, String transport, JSONObject volume) {
            this.ch = ch;
            this.session = session;
            this.transport = transport;
            this.volume = volume;
        }

        /** Closes the app on the TV (it goes back to its home screen) and the connection. */
        void closeApp() {
            try {
                ch.ask(PLATFORM, NS_RECEIVER, obj("type", "STOP", "sessionId", session), 3000);
            } catch (IOException ignored) {
                // it stops anyway, or is gone
            }
            try {
                ch.send(transport, NS_CONNECTION, "{\"type\":\"CLOSE\"}");
                ch.send(PLATFORM, NS_CONNECTION, "{\"type\":\"CLOSE\"}");
            } catch (IOException ignored) {
                // gone already
            }
            ch.close();
        }
    }

    /** A LAUNCH_ERROR's reason that some TVs give while the app is still coming up. */
    static final String INIT_TIMEOUT = "CAST_INIT_TIMEOUT";

    /**
     * Opens a channel to {@code host}, launches {@code app} ({@code extra}: the rest of the LAUNCH request) and
     * connects to it, as luchd's castv2 {@code launch}: a status without the app is not yet the answer, and a TV
     * that says CAST_INIT_TIMEOUT (a TCL's Cast on Android 9) is asked again until the 20 s are over.
     */
    static Launched launch(String host, int port, String app, JSONObject extra) throws IOException {
        CastV2 ch = open(host, port, 5000);
        try {
            ch.send(PLATFORM, NS_CONNECTION, "{\"type\":\"CONNECT\"}");
            JSONObject ask = obj("type", "LAUNCH", "appId", app);
            if (extra != null) {
                for (java.util.Iterator<String> k = extra.keys(); k.hasNext(); ) {
                    String key = k.next();
                    ask.put(key, extra.get(key));
                }
            }
            int id = ch.request(PLATFORM, NS_RECEIVER, ask);
            long until = now() + 20_000;
            String late = null;
            while (true) {
                long left = until - now();
                if (left <= 0) {
                    throw new IOException(late != null ? "the Cast device could not start " + app + ": " + late
                            : "the Cast device did not start " + app);
                }
                Message m = ch.next(left);
                if (m == null) continue;
                JSONObject b = m.body();
                String type = b.optString("type");
                if ("LAUNCH_ERROR".equals(type) && b.optInt("requestId") == id) {
                    String reason = b.optString("reason", "?");
                    if (!INIT_TIMEOUT.equals(reason)) {
                        throw new IOException("the Cast device could not start " + app + ": " + reason);
                    }
                    late = reason;
                    ch.request(PLATFORM, NS_RECEIVER, obj("type", "GET_STATUS"));
                } else if ("RECEIVER_STATUS".equals(type)) {
                    String[] a = app(b, app);
                    if (a != null) {
                        ch.send(a[1], NS_CONNECTION, "{\"type\":\"CONNECT\"}");
                        return new Launched(ch, a[0], a[1], b.optJSONObject("status") == null ? null
                                : b.optJSONObject("status").optJSONObject("volume"));
                    }
                }
            }
        } catch (IOException e) {
            ch.close();
            throw e;
        } catch (JSONException e) {
            ch.close();
            throw new IOException(e);
        }
    }

    /** The Default Media Receiver on a Cast TV, as OtherLink drives it. */
    static final class Player implements OtherLink.Player {
        private final OtherTv tv;
        private CastV2 ch;
        private String session, transport;
        private volatile int mediaSession = -1;
        private long lastPing;
        /** What the last MEDIA_STATUS said, kept between polls. */
        private String state;
        private double pos = -1, dur;
        /** When {@link #pos} was told: a Cast device tells it on changes only, so it is carried on while playing. */
        private long posAt;
        private boolean played;
        /** Whether a picture is up: its media ends or is interrupted at once on many devices, and stays shown. */
        private boolean picture;
        /** While a LOAD of ours is on its way: the old media's IDLE (INTERRUPTED) it brings is ours, not news. */
        private boolean loading;
        /** How long a LOAD may go unanswered; less in tests. */
        long loadMs = 30_000;
        /** The last LOAD went unanswered: the device may still be loading it. */
        private volatile boolean unanswered;
        /** The speed, the media's tracks as the device lists them, and the ones on (activeTrackIds). */
        private double rate = 1;
        private JSONArray mediaTracks;
        private java.util.List<Long> active = new java.util.ArrayList<>();

        Player(OtherTv tv) {
            this.tv = tv;
        }

        @Override
        public JSONObject connect() throws IOException {
            ch = open(tv.address, tv.port, 5000);
            ch.send(PLATFORM, NS_CONNECTION, "{\"type\":\"CONNECT\"}");
            int id = ch.request(PLATFORM, NS_RECEIVER, obj("type", "LAUNCH", "appId", DEFAULT_MEDIA_RECEIVER));
            long until = now() + 20_000;
            // the app may take a few seconds to come up: a status without it is not yet the answer
            while (true) {
                long left = until - now();
                if (left <= 0) throw new IOException("the Cast device did not start its player");
                Message m = ch.next(left);
                if (m == null) continue;
                JSONObject b = m.body();
                String type = b.optString("type");
                if ("LAUNCH_ERROR".equals(type) && b.optInt("requestId") == id) {
                    throw new IOException("the Cast device could not start its player: " + b.optString("reason", "?"));
                }
                if ("RECEIVER_STATUS".equals(type)) {
                    String[] a = app(b, DEFAULT_MEDIA_RECEIVER);
                    if (a != null) {
                        session = a[0];
                        transport = a[1];
                        ch.send(transport, NS_CONNECTION, "{\"type\":\"CONNECT\"}");
                        lastPing = now();
                        return volume(b.optJSONObject("status"));
                    }
                }
            }
        }

        @Override
        public void show(OtherLink.Item item) throws IOException {
            synchronized (this) {
                loading = true;
            }
            JSONObject a;
            unanswered = false;
            try {
                a = ch.ask(transport, NS_MEDIA, load(item, session), loadMs);
            } catch (java.net.SocketTimeoutException late) {
                unanswered = true;
                throw late;
            } finally {
                synchronized (this) {
                    loading = false;
                }
            }
            String type = a.optString("type");
            if (!"MEDIA_STATUS".equals(type)) {
                throw new Link.Failure("failed", "the Cast device could not play it: " + a.optString("reason", type));
            }
            synchronized (this) {
                state = null;
                pos = -1;
                dur = 0;
                played = false;
                picture = item.photo;
                rate = 1;
                mediaTracks = null;
                active = new java.util.ArrayList<>();
                mediaSession = -1;   // the answer names the new media's session
                status(a);
            }
        }

        @Override
        public boolean mayHaveTaken() {
            return unanswered;
        }

        @Override
        public void command(String what, double p) throws IOException {
            int ms = mediaSession;
            if (ms < 0) return;
            JSONObject c = obj("type", "seek".equals(what) ? "SEEK" : "play".equals(what) ? "PLAY" : "PAUSE",
                    "mediaSessionId", ms);
            if ("seek".equals(what)) c = obj("type", "SEEK", "mediaSessionId", ms, "currentTime", p);
            ch.request(transport, NS_MEDIA, c);
        }

        @Override
        public OtherLink.Seen poll(long waitMs) throws IOException {
            if (now() - lastPing >= PING_EVERY_MS) {
                ch.send(PLATFORM, NS_HEARTBEAT, "{\"type\":\"PING\"}");
                lastPing = now();
            }
            if (ch.quietMs() > DEAD_AFTER_MS) throw new IOException("the Cast device went quiet");
            OtherLink.Seen s = new OtherLink.Seen();
            Message m = ch.next(waitMs);
            synchronized (this) {
                if (m != null) {
                    JSONObject b = m.body();
                    switch (b.optString("type")) {
                        case "MEDIA_STATUS":
                            status(b);
                            break;
                        case "RECEIVER_STATUS": {
                            JSONObject v = volume(b.optJSONObject("status"));
                            if (v != null) {
                                if (v.has("level")) s.level = v.optDouble("level");
                                if (v.has("muted")) s.muted = v.optBoolean("muted");
                            }
                            // our player gone, or launched anew by another sender (a session of its own)
                            String[] a = app(b, DEFAULT_MEDIA_RECEIVER);
                            if (a == null || !a[0].equals(session)) state = "replaced";
                            break;
                        }
                        case "CLOSE":
                            if (transport.equals(m.source)) state = "replaced";
                            break;
                        default:
                            break;
                    }
                }
                s.state = state;
                s.pos = pos;
                if (pos >= 0 && "playing".equals(state)) {
                    s.pos = pos + (now() - posAt) / 1000.0;
                    if (dur > 0) s.pos = Math.min(s.pos, dur);
                }
                s.dur = dur;
                s.rate = rate;
                if (mediaTracks != null) {
                    s.tracks = luchTracks();
                    s.sel = luchSel();
                }
                if (s.state != null && s.state.startsWith("error:")) {
                    s.detail = s.state.substring(6);
                    s.state = "error";
                }
            }
            return s;
        }

        @Override
        public void rate(double r) throws IOException {
            int ms = mediaSession;
            if (ms < 0) throw new IOException("nothing plays");
            ch.request(transport, NS_MEDIA, obj("type", "SET_PLAYBACK_RATE", "mediaSessionId", ms, "playbackRate", r));
        }

        /**
         * EDIT_TRACKS_INFO: the track {@code id} (a trackId of the media's) on, the other tracks of its kind off,
         * the rest (the picture's) as they are.
         */
        @Override
        public void track(String kind, String id) throws IOException {
            int ms = mediaSession;
            java.util.List<Long> on;
            synchronized (this) {
                if (ms < 0 || mediaTracks == null) throw new IOException("no tracks listed");
                String type = "audio".equals(kind) ? "AUDIO" : "TEXT";
                on = new java.util.ArrayList<>();
                for (Long t : active) if (!type.equals(typeOf(t))) on.add(t);
                if (id != null) {
                    long want;
                    try {
                        want = Long.parseLong(id);
                    } catch (NumberFormatException e) {
                        throw new IOException("no such track: " + id);
                    }
                    if (!type.equals(typeOf(want))) throw new IOException("no such track: " + id);
                    on.add(want);
                }
                java.util.Collections.sort(on);
            }
            JSONArray ids = new JSONArray();
            for (Long t : on) ids.put(t);
            ch.request(transport, NS_MEDIA, obj("type", "EDIT_TRACKS_INFO", "mediaSessionId", ms, "activeTrackIds", ids));
            // the next edit (the subtitles after the sound) starts from this one, not from a status still to come
            synchronized (this) {
                active = on;
            }
        }

        /** A track's type ("AUDIO", "TEXT", "VIDEO") by its id, null when not listed. Held: this. */
        private String typeOf(long id) {
            for (int i = 0; mediaTracks != null && i < mediaTracks.length(); i++) {
                JSONObject t = mediaTracks.optJSONObject(i);
                if (t != null && t.optLong("trackId", -1) == id) return t.optString("type");
            }
            return null;
        }

        /** The media's sound tracks and subtitles in Luch's form (ids: the trackIds). Held: this. */
        private JSONObject luchTracks() {
            JSONArray audio = new JSONArray(), sub = new JSONArray();
            for (int i = 0; i < mediaTracks.length(); i++) {
                JSONObject t = mediaTracks.optJSONObject(i);
                if (t == null) continue;
                String type = t.optString("type");
                if (!"AUDIO".equals(type) && !"TEXT".equals(type)) continue;
                JSONObject o = obj("id", String.valueOf(t.optLong("trackId")));
                try {
                    if (!t.optString("language").isEmpty()) o.put("lang", t.optString("language"));
                    if (!t.optString("name").isEmpty()) o.put("label", t.optString("name"));
                } catch (JSONException e) {
                    throw new IllegalStateException(e);
                }
                ("AUDIO".equals(type) ? audio : sub).put(o);
            }
            return obj("audio", audio, "sub", sub);
        }

        /** The tracks on, in Luch's form: {"audio": id or null, "sub": id or null}. Held: this. */
        private JSONObject luchSel() {
            Object audio = JSONObject.NULL, sub = JSONObject.NULL;
            for (Long t : active) {
                String type = typeOf(t);
                if ("AUDIO".equals(type) && audio == JSONObject.NULL) audio = String.valueOf(t);
                if ("TEXT".equals(type) && sub == JSONObject.NULL) sub = String.valueOf(t);
            }
            return obj("audio", audio, "sub", sub);
        }

        /** Reads a MEDIA_STATUS into the state: Cast's player states as Luch's. Held: this. */
        private void status(JSONObject b) {
            JSONArray list = b.optJSONArray("status");
            JSONObject st = null;
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject x = list.optJSONObject(i);
                // a status of an older media (the one our last LOAD replaced) is not about what shows now
                if (x != null && (mediaSession < 0 || !x.has("mediaSessionId") || x.optInt("mediaSessionId") == mediaSession)) {
                    st = x;
                    break;
                }
            }
            if (st == null) {
                // no media at all any more (stopped from the TV's remote or another sender) once ours played
                if (list != null && list.length() == 0 && played && !loading) state = "idle";
                return;
            }
            if (loading && "IDLE".equals(st.optString("playerState"))) return;
            if (st.has("mediaSessionId")) mediaSession = st.optInt("mediaSessionId");
            if (st.has("currentTime")) {
                pos = st.optDouble("currentTime", pos);
                posAt = now();
            }
            JSONObject media = st.optJSONObject("media");
            if (media != null && media.optDouble("duration", 0) > 0) dur = media.optDouble("duration");
            if (media != null && media.optJSONArray("tracks") != null) mediaTracks = media.optJSONArray("tracks");
            if (st.has("playbackRate")) rate = st.optDouble("playbackRate", rate);
            JSONArray on = st.optJSONArray("activeTrackIds");
            if (on != null) {
                active = new java.util.ArrayList<>();
                for (int i = 0; i < on.length(); i++) active.add(on.optLong(i));
            }
            switch (st.optString("playerState")) {
                case "PLAYING":
                    played = true;
                    state = "playing";
                    break;
                case "PAUSED":
                    played = true;
                    state = "paused";
                    break;
                case "BUFFERING":
                case "LOADING":
                    state = "loading";
                    break;
                case "IDLE":
                    // a picture is "finished" or "interrupted" once shown on many devices, yet stays up
                    if (picture && !"ERROR".equals(st.optString("idleReason"))) break;
                    switch (st.optString("idleReason")) {
                        case "FINISHED": state = "ended"; break;
                        case "ERROR": state = "error:the Cast device could not play it"; break;
                        case "INTERRUPTED": state = "replaced"; break;
                        case "CANCELLED": state = "idle"; break;
                        default: if (played) state = "idle"; break;
                    }
                    break;
                default:
                    break;
            }
        }

        /** RECEIVER's SET_VOLUME (level 0..1, or muted: one per message, as the senders' SDK sends it). */
        @Override
        public JSONObject setVolume(Integer level, Boolean muted) throws IOException {
            CastV2 c = ch;
            if (c == null) throw new IOException("not connected");
            JSONObject status = null;
            try {
                if (level != null) {
                    status = c.ask(PLATFORM, NS_RECEIVER, obj("type", "SET_VOLUME",
                            "volume", obj("level", level / 100.0)), 3000);
                }
                if (muted != null) {
                    status = c.ask(PLATFORM, NS_RECEIVER, obj("type", "SET_VOLUME", "volume", obj("muted", muted)), 3000);
                }
            } catch (RuntimeException e) {
                throw new IOException(e);
            }
            return status == null ? null : volume(status.optJSONObject("status"));
        }

        @Override
        public void stop() throws IOException {
            if (ch == null || session == null) return;
            try {
                ch.ask(PLATFORM, NS_RECEIVER, obj("type", "STOP", "sessionId", session), 3000);
            } catch (IOException ignored) {
                // it stops anyway, or is gone
            }
        }

        @Override
        public void close() {
            CastV2 c = ch;
            if (c == null) return;
            try {
                if (transport != null) c.send(transport, NS_CONNECTION, "{\"type\":\"CLOSE\"}");
                c.send(PLATFORM, NS_CONNECTION, "{\"type\":\"CLOSE\"}");
            } catch (IOException ignored) {
                // gone already
            }
            c.close();
        }
    }
}
